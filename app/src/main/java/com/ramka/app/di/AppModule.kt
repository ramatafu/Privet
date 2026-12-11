package com.ramka.app.di

import android.content.Context
import android.util.Log
import com.ramka.app.network.AndroidLocalNetworkDetector
import com.ramka.app.network.LocalNetworkDetector
import com.ramka.app.connection.NetworkKindMonitor
import com.ramka.crypto.keys.KeyManager
import com.ramka.crypto.lora.LoraKeyRepository
import com.ramka.network.mesh.MeshLink
import com.ramka.network.mesh.MeshtasticClient
import com.ramka.data.repository.LoraContactDirectoryImpl
import com.ramka.data.repository.MeshtasticTransportRepository
import com.ramka.domain.lora.LoraContactDirectory
import com.ramka.domain.lora.RadioTransport
import com.ramka.crypto.securestorage.SecureKeyStore
import com.ramka.data.incoming.IncomingMessageProcessor
import com.ramka.data.repository.CompositeTransportRepository
import com.ramka.data.repository.ContactRepositoryImpl
import com.ramka.data.repository.LanTransportRepository
import com.ramka.data.repository.MessageRepositoryImpl
import com.ramka.data.repository.OutboxRepositoryImpl
import com.ramka.domain.model.NetworkAddress
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.repository.IncomingFileStore
import com.ramka.domain.repository.MessageRepository
import com.ramka.domain.repository.OutboxRepository
import com.ramka.domain.repository.TransportRepository
import com.ramka.domain.usecase.AttemptDeliveryUseCase
import com.ramka.domain.usecase.AutoResendFailedFilesUseCase
import com.ramka.domain.usecase.DelayedAckSender
import com.ramka.domain.usecase.FileTransferManager
import com.ramka.domain.usecase.HandleIncomingFileUseCase
import com.ramka.domain.usecase.OfflineFileSignal
import com.ramka.domain.usecase.ProcessOutboxUseCase
import com.ramka.domain.usecase.SendFileUseCase
import com.ramka.domain.usecase.SendMessageUseCase
import com.ramka.domain.usecase.SendReadAckUseCase
import com.ramka.domain.util.ActiveChannelTracker
import com.ramka.domain.util.ChannelSelector
import com.ramka.domain.util.FileTransferTracker
import com.ramka.domain.util.Jitter
import com.ramka.domain.util.OfflineSignalTracker
import com.ramka.network.local.LanDiscoveryService
import com.ramka.network.local.SecureLanChannel
import com.ramka.storage.db.RamkaDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import java.security.SecureRandom
import javax.inject.Singleton

private const val LAN_PORT = com.ramka.network.local.LanDefaults.PORT
private const val DB_PASSPHRASE_KEY = "db_passphrase"

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideSecureKeyStore(@dagger.hilt.android.qualifiers.ApplicationContext ctx: Context) =
        SecureKeyStore(ctx)

    @Provides
    @Singleton
    fun provideKeyManager(secureKeyStore: SecureKeyStore) = KeyManager(secureKeyStore)

    @Provides
    @Singleton
    fun provideDatabase(
        @dagger.hilt.android.qualifiers.ApplicationContext ctx: Context,
        secureKeyStore: SecureKeyStore
    ): RamkaDatabase {
        var passphrase = secureKeyStore.getBytes(DB_PASSPHRASE_KEY)
        if (passphrase == null) {
            passphrase = ByteArray(32).also { SecureRandom().nextBytes(it) }
            secureKeyStore.putBytes(DB_PASSPHRASE_KEY, passphrase)
        }
        return RamkaDatabase.build(ctx, passphrase)
    }

    @Provides
    fun provideContactDao(db: RamkaDatabase) = db.contactDao()

    @Provides
    fun provideMessageDao(db: RamkaDatabase) = db.messageDao()

    @Provides
    fun provideOutboxDao(db: RamkaDatabase) = db.outboxDao()

    @Provides
    @Singleton
    fun provideGroupDao(db: RamkaDatabase) = db.groupDao()

    @Provides
    @Singleton
    fun provideGroupRepository(dao: com.ramka.storage.db.GroupDao): com.ramka.domain.repository.GroupRepository =
        com.ramka.data.repository.GroupRepositoryImpl(dao)

    /** Ключи групп и ожидающие приглашения — в `SecureKeyStore` (Keystore), не в БД. */
    @Provides
    @Singleton
    fun provideGroupKeyStore(secureKeyStore: SecureKeyStore): com.ramka.domain.group.GroupKeyStore =
        com.ramka.crypto.group.SecureGroupKeyStore(secureKeyStore)

    /**
     * Групповая логика (L8). Пакеты уходят тем же [AttemptDeliveryUseCase], что и личные сообщения (LAN → LoRa), политика повторов по контакту
     * — та же (LoRa: 3 × 5 с, затем FAILED). Уведомления — фиксированный текст, без названия группы и содержимого.
     */
    @Provides
    @Singleton
    fun provideGroupService(
        @dagger.hilt.android.qualifiers.ApplicationContext ctx: Context,
        groups: com.ramka.domain.repository.GroupRepository,
        contacts: ContactRepository,
        keys: com.ramka.domain.group.GroupKeyStore,
        attemptDelivery: AttemptDeliveryUseCase,
        policy: com.ramka.domain.model.OutboxPolicyResolver,
        meshtastic: com.ramka.data.repository.MeshtasticTransportRepository,
        directBle: com.ramka.network.ble.DirectBleLink,
        activeChat: com.ramka.domain.util.ActiveChatTracker
    ) = com.ramka.domain.group.GroupService(
        groups, contacts, keys, com.ramka.crypto.group.XChaChaGroupCipher(),
        send = { contactId, payload -> attemptDelivery(contactId, payload) },
        policy = policy,
        failure = { meshtastic.lastFailure },
        // Как у личных чатов: пока чат группы открыт — ни уведомления, ни непрочитанных; иначе +1 к бейджу в списке и уведомление.
        onIncomingText = { m ->
            if (!activeChat.isOpen(com.ramka.domain.group.GroupChatKey.of(m.groupId))) {
                groups.incrementUnread(m.groupId)
                com.ramka.app.notifications.RamkaNotifications.showNewMessageNotification(ctx)
            }
        },
        onInviteReceived = { com.ramka.app.notifications.RamkaNotifications.showNewMessageNotification(ctx) },
        // Пока прямой BLE включён: помощь пересылкой (дальность) и повтор без подтверждения (соединение могло закрыться, не прочитав пакет)
        assistRelay = { directBle.enabled.value },
        ackTimeoutMs = { if (directBle.enabled.value) 15_000L else 0L }
    )

    /** Периодическая «заправка» очереди доставки по участникам группы (пока процесс жив). */
    @Provides
    @Singleton
    fun provideGroupDeliveryPump(service: com.ramka.domain.group.GroupService) = com.ramka.app.outbox.GroupDeliveryPump(service)

    @Provides
    @Singleton
    fun provideContactRepository(dao: com.ramka.storage.db.ContactDao): ContactRepository =
        ContactRepositoryImpl(dao)

    @Provides
    @Singleton
    fun provideMessageRepository(dao: com.ramka.storage.db.MessageDao): MessageRepository =
        MessageRepositoryImpl(dao)

    @Provides
    @Singleton
    fun provideOutboxRepository(dao: com.ramka.storage.db.OutboxDao): OutboxRepository =
        OutboxRepositoryImpl(dao)

    @Provides
    @Singleton
    fun provideActiveChatTracker() = com.ramka.domain.util.ActiveChatTracker()

    @Provides
    @Singleton
    fun provideAppScope(): CoroutineScope = CoroutineScope(
        SupervisorJob() + CoroutineExceptionHandler { _, e ->
            Log.e("ramka", "Необработанное исключение в appScope", e)
        }
    )

    @Provides
    @Singleton
    fun provideLanDiscoveryService(@dagger.hilt.android.qualifiers.ApplicationContext ctx: Context) =
        LanDiscoveryService(ctx)

    @Provides
    @Singleton
    fun provideLanSocketBinder(@dagger.hilt.android.qualifiers.ApplicationContext ctx: Context) =
        com.ramka.app.network.LanSocketBinder(ctx)

    @Provides
    @Singleton
    fun provideSecureLanChannel(
        keyManager: KeyManager,
        contactRepository: ContactRepository,
        lanBinder: com.ramka.app.network.LanSocketBinder
    ): SecureLanChannel = SecureLanChannel(keyManager, LAN_PORT, socketBinder = lanBinder::bind) { remoteStaticX25519 ->
        contactRepository.observeContacts().first()
            .firstOrNull { it.publicKey.contentEquals(remoteStaticX25519) }
            ?.signingPublicKey
    }

    @Provides
    @Singleton
    fun provideLanTransportRepository(
        secureLanChannel: SecureLanChannel,
        appScope: CoroutineScope
    ): LanTransportRepository = LanTransportRepository(secureLanChannel, appScope)

    /** Какой канал реально использован для каждого контакта в последний раз (индикация в чате). */
    @Provides
    @Singleton
    fun provideActiveChannelTracker() = ActiveChannelTracker()

    // ---- LoRa / Meshtastic ----

    /** Секреты LoRa-пар: в `SecureKeyStore` (мастер-ключ в Android Keystore), не в Room. */
    @Provides
    @Singleton
    fun provideLoraKeyRepository(secureKeyStore: SecureKeyStore) = LoraKeyRepository(secureKeyStore)

    /** Связь с нодой на уровне ToRadio/FromRadio. Пока BLE нет (этап L5), соединения нет; заменяется на BLE-реализацию одной строкой. */
    @Provides
    @Singleton
    fun provideSimMeshLink(
        appScope: CoroutineScope,
        keys: LoraKeyRepository,
        directory: LoraContactDirectory
    ): com.ramka.network.mesh.SimMeshLink = com.ramka.network.mesh.SimMeshLink(appScope).also { sim ->
        // dev: симулятор играет вторую сторону любой LoRa-пары (ключи берёт из хранилища), поэтому эхо не зависит от перезапусков
        sim.pairingResolver = { nodeId ->
            directory.contacts().firstOrNull { it.nodeId == nodeId }?.let { keys.counterpartCipherFor(it.localId) }
        }
    }

    @Provides
    @Singleton
    fun provideBleMeshLink(@dagger.hilt.android.qualifiers.ApplicationContext ctx: Context, appScope: CoroutineScope) =
        com.ramka.app.ble.BleMeshLink(ctx, appScope)

    @Provides
    @Singleton
    fun provideBleScanner(@dagger.hilt.android.qualifiers.ApplicationContext ctx: Context, appScope: CoroutineScope) =
        com.ramka.app.ble.BleScanner(ctx, appScope)

    /**
     * Нода по Wi-Fi (TCP 4403). Сокеты привязываются к локальной сети ([com.ramka.app.network.LanSocketBinder], как у LAN-канала),
     * адрес проверяется на «только локальный» внутри самого [com.ramka.network.mesh.TcpMeshLink].
     */
    @Provides
    @Singleton
    fun provideTcpMeshLink(appScope: CoroutineScope, binder: com.ramka.app.network.LanSocketBinder) =
        com.ramka.network.mesh.TcpMeshLink(appScope, connector = { host, port, timeoutMs ->
            val socket = java.net.Socket()
            try {
                binder.bind(socket)
                socket.connect(java.net.InetSocketAddress(host, port), timeoutMs)
                socket
            } catch (e: java.io.IOException) {
                socket.close()
                throw e
            }
        })

    /** Поиск ноды Meshtastic в Wi-Fi по mDNS (`_meshtastic._tcp`) для экрана «Подключить ноду (Wi-Fi)». */
    @Provides
    @Singleton
    fun provideMeshtasticMdnsDiscovery(@dagger.hilt.android.qualifiers.ApplicationContext ctx: Context, appScope: CoroutineScope) =
        com.ramka.app.mesh.MeshtasticMdnsDiscovery(ctx, appScope)

    @Provides
    @Singleton
    fun provideSwitchableMeshLink(
        appScope: CoroutineScope,
        sim: com.ramka.network.mesh.SimMeshLink,
        ble: com.ramka.app.ble.BleMeshLink,
        tcp: com.ramka.network.mesh.TcpMeshLink
    ) = com.ramka.app.mesh.SwitchableMeshLink(appScope, sim, ble, tcp)

    /** Источник связи с нодой. Режим по умолчанию — LAN (радио не подключено); LAN / SimMeshLink / BleMeshLink / TcpMeshLink переключаются в [com.ramka.app.mesh.SwitchableMeshLink]. */
    @Provides
    @Singleton
    fun provideMeshLink(switchable: com.ramka.app.mesh.SwitchableMeshLink): MeshLink = switchable

    /** Клиент Meshtastic: рукопожатие, отправка, приём. Запускается сразу и следит за [MeshLink.connected]. */
    @Provides
    @Singleton
    fun provideMeshtasticClient(link: MeshLink, appScope: CoroutineScope): MeshtasticClient =
        MeshtasticClient(link, appScope).also { it.start() }

    @Provides
    @Singleton
    fun provideRadioTransport(client: MeshtasticClient): RadioTransport = client

    @Provides
    @Singleton
    fun provideLoraContactDirectory(contactRepository: ContactRepository): LoraContactDirectory =
        LoraContactDirectoryImpl(contactRepository)

    @Provides
    @Singleton
    fun provideMeshtasticTransport(
        radio: RadioTransport,
        keys: LoraKeyRepository,
        directory: LoraContactDirectory
    ) = MeshtasticTransportRepository(radio, keys, directory)

    /** Журнал радио для dev-экрана; собирает события с первых секунд работы приложения (создаётся в [com.ramka.app.RamkaApp]). */
    @Provides
    @Singleton
    fun provideRadioLog(
        appScope: CoroutineScope,
        link: com.ramka.app.mesh.SwitchableMeshLink,
        client: MeshtasticClient,
        transport: MeshtasticTransportRepository,
        lan: SecureLanChannel,
        lanDiscovery: com.ramka.network.local.LanDiscoveryService,
        lanBinder: com.ramka.app.network.LanSocketBinder,
        lanVisibility: com.ramka.app.discovery.LanVisibilityController
    ) = com.ramka.app.lora.RadioLog(
        appScope, link, client, transport, lan, lanDiscovery, lanBinder, lanVisibility, enabled = com.ramka.app.BuildConfig.DEBUG
    )

    @Provides
    @Singleton
    fun provideLoraPairingService(
        keys: LoraKeyRepository,
        directory: LoraContactDirectory,
        transport: MeshtasticTransportRepository,
        radio: RadioTransport,
        sim: com.ramka.network.mesh.SimMeshLink
    ) = com.ramka.app.lora.LoraPairingService(keys, directory, transport, radio, sim)

    /** Прогноз канала для чата: локальная сеть, затем LoRa. Отправкой не управляет. */
    @Provides
    @Singleton
    fun provideChannelSelector(localNetwork: LocalNetworkDetector, lora: MeshtasticTransportRepository): ChannelSelector = ChannelSelector(
        isLocalNetworkAvailable = { contact -> contact.lastKnownAddress is NetworkAddress.Lan && localNetwork.isOnLocalNetwork() },
        isLoraAvailable = { contact -> lora.isAvailableFor(contact) }
    )

    @Provides
    @Singleton
    fun provideLocalNetworkDetector(
        @dagger.hilt.android.qualifiers.ApplicationContext ctx: Context
    ): LocalNetworkDetector = AndroidLocalNetworkDetector(ctx)

    /** Единственный TransportRepository для остального приложения (Outbox, ACK, приём). */
    @Provides
    @Singleton
    fun provideTransportRepository(
        lan: LanTransportRepository,
        lora: MeshtasticTransportRepository,
        activeChannels: ActiveChannelTracker,
        ble: com.ramka.network.ble.BleDirectTransportRepository
    ): TransportRepository = CompositeTransportRepository(lan = lan, lora = lora, ble = ble, onChannelUsed = activeChannels::report)

    // ---------- прямой BLE телефон ↔ телефон (L9) ----------

    @Provides
    @Singleton
    fun provideDirectBleRadio(@dagger.hilt.android.qualifiers.ApplicationContext ctx: Context): com.ramka.network.ble.BleRadio =
        com.ramka.app.ble.direct.AndroidBleRadio(ctx)

    /**
     * Прямой BLE. Контакты для узнавания по тегу и проверки входящих — все с ключами Noise (QR-контакты); «Избранное» и LoRa-пары (ключ — производный
     * идентификатор пары) исключены. Появление контакта рядом или соединение с ним — повод повторить очередь исходящих (личных и групповых): так же,
     * как при появлении LAN-собеседника. `Lazy` разрывает цикл Hilt (очередь → транспорт → этот канал → очередь).
     */
    @Provides
    @Singleton
    fun provideDirectBleLink(
        appScope: CoroutineScope,
        radio: com.ramka.network.ble.BleRadio,
        keyManager: KeyManager,
        contactRepository: ContactRepository,
        resender: dagger.Lazy<com.ramka.app.outbox.ConnectionRestoredResender>,
        groups: dagger.Lazy<com.ramka.domain.group.GroupService>
    ): com.ramka.network.ble.DirectBleLink {
        val reachable: (ByteArray) -> Unit = { staticKey ->
            resender.get().onConnectionAvailable()
            appScope.launch {
                contactRepository.observeContacts().first().firstOrNull { it.publicKey.contentEquals(staticKey) }
                    ?.let { groups.get().onContactReachable(it.localId) }
            }
        }
        return com.ramka.network.ble.DirectBleLink(
            appScope, radio, keyManager,
            contacts = {
                contactRepository.observeContacts().first()
                    .filter { !it.isSelf && it.publicKey.size == 32 && it.signingPublicKey.size == 32 }
                    .map { com.ramka.network.ble.BleContactKeys(it.publicKey, it.signingPublicKey, it.alias) }
            },
            onPeerConnected = reachable, onContactSeen = reachable,
            autoScanIntervalMs = 60_000L, autoScanDurationMs = 6_000L
        )
    }

    @Provides
    @Singleton
    fun provideBleDirectTransport(link: com.ramka.network.ble.DirectBleLink) = com.ramka.network.ble.BleDirectTransportRepository(link)

    @Provides
    @Singleton
    fun provideDirectBleController(appScope: CoroutineScope, mode: com.ramka.app.mesh.SwitchableMeshLink, link: com.ramka.network.ble.DirectBleLink) =
        com.ramka.app.ble.direct.DirectBleController(appScope, mode, link)

    @Provides
    @Singleton
    fun provideIncomingFileStore(store: com.ramka.app.files.AndroidIncomingFileStore): IncomingFileStore = store

    @Provides
    @Singleton
    fun provideHandleIncomingFileUseCase(
        messageRepository: MessageRepository,
        contactRepository: ContactRepository,
        store: IncomingFileStore,
        tracker: FileTransferTracker,
        activeChat: com.ramka.domain.util.ActiveChatTracker
    ) = HandleIncomingFileUseCase(messageRepository, contactRepository, store, tracker) { activeChat.isOpen(it) }

    @Provides
    @Singleton
    fun provideIncomingMessageProcessor(
        @dagger.hilt.android.qualifiers.ApplicationContext ctx: Context,
        contactRepository: ContactRepository,
        messageRepository: MessageRepository,
        transportRepository: TransportRepository,
        activeChat: com.ramka.domain.util.ActiveChatTracker,
        jitter: Jitter,
        handleIncomingFile: HandleIncomingFileUseCase,
        incomingFileStore: com.ramka.app.files.AndroidIncomingFileStore,
        groupService: com.ramka.domain.group.GroupService
    ): IncomingMessageProcessor = IncomingMessageProcessor(
        contactRepository, messageRepository, transportRepository, activeChat, jitter,
        handleIncomingFile = handleIncomingFile,
        groupService = groupService,
        // Собеседник удалил файловое сообщение у всех — стираем и сам принятый файл.
        onMessageRemoved = { removed ->
            val body = removed.body
            if (body is com.ramka.domain.model.MessageBody.File) {
                com.ramka.app.files.AndroidIncomingFileStore.transferIdFrom(body.uri)
                    ?.let { incomingFileStore.deleteStoredFile(it) }
            }
        },
        // Именованный аргумент: завершающая лямбда привязалась бы к последнему параметру (groupService), а не к этому.
        onIncomingTextSaved = { saved ->
            val body = saved.body
            if (body is com.ramka.domain.model.MessageBody.Text && body.text == OfflineFileSignal.TEXT) {
                // Собеседник не смог передать нам файл: показываем понятное уведомление вместо общего.
                com.ramka.app.notifications.RamkaNotifications.showFileSignalNotification(ctx)
            } else {
                com.ramka.app.notifications.RamkaNotifications.showNewMessageNotification(ctx)
            }
        }
    )

    @Provides
    fun provideAttemptDeliveryUseCase(
        contactRepository: ContactRepository,
        transportRepository: TransportRepository
    ): AttemptDeliveryUseCase = AttemptDeliveryUseCase(contactRepository, transportRepository)

    /** LoRa-контакт (есть nodeId, нет LAN-адреса): ограниченные повторы 3 × 5 с, затем FAILED; остальные — прежний backoff. */
    @Provides
    @Singleton
    fun provideOutboxPolicyResolver(contactRepository: ContactRepository): com.ramka.domain.model.OutboxPolicyResolver =
        com.ramka.domain.model.OutboxPolicyResolver { contactId ->
            val contact = contactRepository.getContact(contactId)
            if (contact != null && contact.nodeId != null && contact.lastKnownAddress == null) com.ramka.domain.model.OutboxPolicy.Limited()
            else com.ramka.domain.model.OutboxPolicy.Backoff
        }

    @Provides
    @Singleton
    fun provideRetryMessageUseCase(messageRepository: MessageRepository, outboxRepository: OutboxRepository) =
        com.ramka.domain.usecase.RetryMessageUseCase(messageRepository, outboxRepository)

    // Singleton: у ProcessOutboxUseCase есть состояние (inFlight), общее для приложения, sweep-воркера и триггеров.
    @Provides
    @Singleton
    fun provideProcessOutboxUseCase(
        outboxRepository: OutboxRepository,
        messageRepository: MessageRepository,
        attemptDelivery: AttemptDeliveryUseCase,
        jitter: Jitter,
        policyResolver: com.ramka.domain.model.OutboxPolicyResolver,
        loraTransport: MeshtasticTransportRepository
    ): ProcessOutboxUseCase = ProcessOutboxUseCase(
        outboxRepository, messageRepository, attemptDelivery, jitter, policyResolver
    ) { loraTransport.lastFailure }

    @Provides
    @Singleton
    fun provideLoraOutboxPump(
        outboxRepository: OutboxRepository,
        processOutbox: ProcessOutboxUseCase,
        policyResolver: com.ramka.domain.model.OutboxPolicyResolver
    ) = com.ramka.app.outbox.LoraOutboxPump(
        outbox = outboxRepository,
        process = processOutbox,
        // Именованный параметр: trailing-лямбда иначе привязалась бы к последнему параметру (`now`).
        isLimited = { contactId -> policyResolver.policyFor(contactId) is com.ramka.domain.model.OutboxPolicy.Limited }
    )

    /** Живой прогресс передач файлов (этап 6.4): один на всё приложение — его читают и отправитель, и UI. */
    @Provides
    @Singleton
    fun provideFileTransferTracker() = FileTransferTracker()

    @Provides
    @Singleton
    fun provideSendFileUseCase(
        messageRepository: MessageRepository,
        tracker: FileTransferTracker,
        attemptDelivery: AttemptDeliveryUseCase,
        offlineSignal: OfflineFileSignal,
        appScope: CoroutineScope
    ): SendFileUseCase = SendFileUseCase(
        messageRepository,
        tracker,
        { contactId, payload -> attemptDelivery(contactId, payload) },
        // Сигнал уходит в appScope: передача файла завершается сразу, «Повторить» не ждёт сеть.
        onConnectionFailed = { contactId, messageId ->
            appScope.launch { offlineSignal(contactId, messageId) }
        }
    )

    /** Один трекер на процесс: защита от спама сигналом «вам пытаются отправить файл» (в памяти). */
    @Provides
    @Singleton
    fun provideOfflineSignalTracker() = OfflineSignalTracker()

    /** Сигнал идёт обычным текстовым путём (saveOutgoing + Outbox + доставка), не файловым транспортом. */
    @Provides
    @Singleton
    fun provideOfflineFileSignal(
        contactRepository: ContactRepository,
        messageRepository: MessageRepository,
        outboxRepository: OutboxRepository,
        attemptDelivery: AttemptDeliveryUseCase,
        tracker: OfflineSignalTracker
    ): OfflineFileSignal {
        val sendMessage = SendMessageUseCase(contactRepository, messageRepository, outboxRepository, attemptDelivery)
        return OfflineFileSignal(tracker) { contactId, text -> sendMessage(contactId, text) }
    }

    @Provides
    @Singleton
    fun provideFileTransferManager(
        appScope: CoroutineScope,
        sendFile: SendFileUseCase
    ) = FileTransferManager(appScope, sendFile)

    @Provides
    @Singleton
    fun provideAutoResendFailedFilesUseCase(
        messageRepository: MessageRepository,
        contactRepository: ContactRepository,
        fileTransferManager: FileTransferManager
    ) = AutoResendFailedFilesUseCase(messageRepository, contactRepository, fileTransferManager)

    /** Единый источник джиттера (этап 2.5): границы — в PrivacyTimingConfig, по умолчанию ВКЛ. */
    @Provides
    @Singleton
    fun provideJitter(): Jitter = Jitter()

    /** Singleton: один Mutex на все вызовы, чтобы повторный показ чата не дублировал READ-ACK. */
    @Provides
    @Singleton
    fun provideSendReadAckUseCase(
        messageRepository: MessageRepository,
        attemptDelivery: AttemptDeliveryUseCase,
        jitter: Jitter,
        appScope: CoroutineScope
    ): SendReadAckUseCase = SendReadAckUseCase(
        messageRepository,
        appScope,
        DelayedAckSender({ contactId, payload -> attemptDelivery(contactId, payload) }, jitter)::send
    )

    @Provides
    @Singleton
    fun provideAppPreferences(@dagger.hilt.android.qualifiers.ApplicationContext ctx: Context) =
        com.ramka.app.preferences.AppPreferences(ctx)

    @Provides
    @Singleton
    fun provideLanVisibilityController(
        prefs: com.ramka.app.preferences.AppPreferences
    ) = com.ramka.app.discovery.LanVisibilityController(prefs)

    @Provides
    @Singleton
    fun provideBackgroundDeliveryController(
        @dagger.hilt.android.qualifiers.ApplicationContext ctx: Context,
        prefs: com.ramka.app.preferences.AppPreferences
    ) = com.ramka.app.background.BackgroundDeliveryController(
        prefs,
        com.ramka.app.background.WorkManagerSweepScheduler(ctx),
        com.ramka.app.background.ForegroundPersistentService(ctx)
    )

    @Provides
    fun provideLanPort(): Int = LAN_PORT
}
