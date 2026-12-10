package com.ramka.app

import android.app.Application
import android.util.Log
import com.ramka.app.background.BackgroundDeliveryController
import com.ramka.app.discovery.LanPresenceCoordinator
import com.ramka.app.discovery.LanVisibilityController
import com.ramka.app.outbox.ConnectionRestoredResender
import com.ramka.app.panic.PanicWipe
import com.ramka.data.incoming.IncomingMessageProcessor
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.repository.IncomingFileStore
import com.ramka.domain.repository.MessageRepository
import com.ramka.domain.usecase.ProcessOutboxUseCase
import com.ramka.network.local.DiscoveredPeer
import com.ramka.network.local.LanDiscoveryService
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class RamkaApp : Application() {

    @Inject lateinit var lanDiscoveryService: LanDiscoveryService
    @Inject lateinit var incomingMessageProcessor: IncomingMessageProcessor
    /** Нужен только чтобы журнал радио начал собирать события сразу (debug); сам по себе ничего не делает. */
    @Inject lateinit var radioLog: com.ramka.app.lora.RadioLog
    @Inject lateinit var loraOutboxPump: com.ramka.app.outbox.LoraOutboxPump
    @Inject lateinit var processOutboxUseCase: ProcessOutboxUseCase
    @Inject lateinit var groupDeliveryPump: com.ramka.app.outbox.GroupDeliveryPump
    @Inject lateinit var directBleController: com.ramka.app.ble.direct.DirectBleController
    @Inject lateinit var appScope: CoroutineScope
    @Inject lateinit var backgroundDeliveryController: BackgroundDeliveryController
    @Inject lateinit var lanVisibilityController: LanVisibilityController
    @Inject lateinit var connectionRestoredResender: ConnectionRestoredResender
    @Inject lateinit var messageRepository: MessageRepository
    @Inject lateinit var contactRepository: ContactRepository
    @Inject lateinit var incomingFileStore: IncomingFileStore

    override fun onCreate() {
        try {
            if (PanicWipe.isPending(this)) {
                PanicWipe.wipeAll(this)
                PanicWipe.clearMarker(this)
            }
        } catch (_: Throwable) { }

        super.onCreate()

        com.ramka.app.notifications.RamkaNotifications.ensureChannel(this)


        appScope.launch {
            try {
                // «Избранное» создаётся один раз (идемпотентно); после «кнопки паники» БД пуста — появится заново, пустым.
                contactRepository.getOrCreateSelfContact()
            } catch (e: Exception) {
                Log.w("ramka", "Не удалось создать «Избранное»: ${e.javaClass.simpleName}")
            }
            try {
                messageRepository.failInterruptedFileTransfers()
                incomingFileStore.discardAll()
            } catch (e: Exception) {
                Log.w("ramka", "Не удалось пометить прерванные передачи: ${e.javaClass.simpleName}")
            }
            incomingMessageProcessor.start(appScope)
        }

        // mDNS обнаружение
        LanPresenceCoordinator(
            enabled = lanVisibilityController.enabled,
            register = { name -> lanDiscoveryService.registerService(port = com.ramka.network.local.LanDefaults.PORT, instanceName = name) },
            unregister = { lanDiscoveryService.unregisterService() },
            discoverPeers = { lanDiscoveryService.discoverPeers() },
            onPeerDiscovered = { peer ->
                Log.d("ramka", "LAN: Обнаружен пир! IP: ${peer.host}, Порт: ${peer.port}")
                
                // Сообщаем контроллеру, что пир найден (это зажжет зеленый логотип)
                lanVisibilityController.notifyPeerDiscovered(peer)

                // Появился канал: сразу повторяем неотправленное (очередь и файлы), не дожидаясь backoff
                connectionRestoredResender.onConnectionAvailable()
            }
        ).start(appScope)

        backgroundDeliveryController.applyScheduling()
        connectionRestoredResender.start(appScope)
        appScope.launch { processOutboxUseCase.processDue(System.currentTimeMillis()) }
        // LoRa: повторы по таймеру в секундах; записи, оставшиеся с прошлого запуска, подхватываются сразу.
        loraOutboxPump.start(appScope)
        groupDeliveryPump.start(appScope)
        directBleController.start()
    }
}