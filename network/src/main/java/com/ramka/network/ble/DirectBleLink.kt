package com.ramka.network.ble

import com.ramka.crypto.keys.KeyManager
import com.ramka.network.mesh.TcpReconnectPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/** Ключи контакта, нужные для BLE: [staticPublic] (Noise), [signingPublic] (подпись транскрипта), [alias] — имя для списка. */
class BleContactKeys(val staticPublic: ByteArray, val signingPublic: ByteArray, val alias: String)

/** Устройство рядом: [contact] — если по тегу в рекламе узнан один из ваших контактов, иначе `null` (имя «Privet-XXXX»). */
class NearbyDevice(val deviceId: String, val name: String, val contact: BleContactKeys?, val rssi: Int, val seenAt: Long)

/** Активное защищённое соединение с контактом. [weInitiated] — подключились мы (клиент) или к нам (сервер). */
class BlePeerInfo(val staticPublic: ByteArray, val deviceId: String, val weInitiated: Boolean)

/** Почему не удалось подключиться / что не так; [message] можно показывать на экране. */
enum class BleError(val message: String) {
    UNAVAILABLE("Bluetooth недоступен"),
    NOT_A_CONTACT("Это устройство не в ваших контактах. Добавьте человека по QR-коду — по Bluetooth контакты не создаются автоматически"),
    NOT_FOUND("Устройство не найдено рядом. Подойдите ближе и запустите поиск ещё раз"),
    CONNECT_FAILED("Не удалось подключиться. Проверьте, что у собеседника включён Bluetooth и Privet"),
    HANDSHAKE_FAILED("Рукопожатие не удалось: собеседник должен тоже добавить вас в контакты"),
    LOST("Связь потеряна, переподключиться не удалось")
}

/**
 * Прямое BLE-соединение телефон ↔ телефон без ноды Meshtastic, Wi-Fi и серверов (L9).
 *
 * Каждый телефон, пока канал включён ([start]), рекламирует GATT-сервис Privet (имя `Privet-XXXX`, тег для узнавания контактов — [BleTag])
 * и принимает подключения (роль сервера); подключаться к найденному устройству можно самому (роль клиента). Поверх соединения — Noise IK
 * ([SecureBleSession]); соединение остаётся открытым и несёт сообщения в обе стороны. Контакты создаются только через QR (по Bluetooth
 * автоматически — нет: любой рядом мог бы подсунуть себя в контакты), поэтому подключаются и принимаются только известные контакты.
 *
 * Ограничения: не больше [maxConnections] одновременных соединений (лишнее давится самым давним); если два телефона подключились друг к другу
 * одновременно, остаётся сессия, начатая тем, у кого меньше статический ключ. Потерянное соединение, которое мы открыли сами, переподключается
 * по [policy] (3 попытки × 5 с). Дальность ~10 м, скорость ~100–200 Б/с, только текст.
 */
class DirectBleLink(
    private val scope: CoroutineScope,
    private val radio: BleRadio,
    private val keyManager: KeyManager,
    /** Все контакты с ключами — для узнавания по тегу и проверки входящих. */
    private val contacts: suspend () -> List<BleContactKeys>,
    private val now: () -> Long = { System.currentTimeMillis() },
    /** Политика повторов подключения: 3 попытки с паузой 5 с (тот же класс, что у TCP-ссылки). */
    private val policy: TcpReconnectPolicy = TcpReconnectPolicy(),
    private val maxConnections: Int = 2,
    private val handshakeTimeoutMs: Long = 10_000L,
    private val sightingTtlMs: Long = 30_000L,
    /** Вызывается, когда установлено соединение с контактом (приложение запускает отправку накопленного в очереди). */
    private val onPeerConnected: (staticPublic: ByteArray) -> Unit = {},
    /** Контакт замечен рядом после перерыва (≥ [sightingTtlMs]) — повод повторить накопленное в очереди: [send] сам подключится. */
    private val onContactSeen: (staticPublic: ByteArray) -> Unit = {},
    /**
     * Фоновый поиск, пока канал включён: каждые [autoScanIntervalMs] мс сканировать [autoScanDurationMs] мс, чтобы очередь исходящих находила
     * контакты рядом без ручного «Найти устройства». 0 — отключено. Цена — ~10 % времени сканирования (1 из 10 с при 60/6 с).
     */
    private val autoScanIntervalMs: Long = 0L,
    private val autoScanDurationMs: Long = 6_000L
) {
    private val ownStatic: ByteArray by lazy { keyManager.getOrCreateIdentity().x25519Public }

    private val _enabled = MutableStateFlow(false)
    /** Канал включён: реклама идёт, подключения принимаются. */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _connecting = MutableStateFlow(false)
    val connecting: StateFlow<Boolean> = _connecting.asStateFlow()

    private val _nearby = MutableStateFlow<List<NearbyDevice>>(emptyList())
    val nearby: StateFlow<List<NearbyDevice>> = _nearby.asStateFlow()

    private val _peers = MutableStateFlow<List<BlePeerInfo>>(emptyList())
    val peers: StateFlow<List<BlePeerInfo>> = _peers.asStateFlow()

    private val _error = MutableStateFlow<BleError?>(null)
    val error: StateFlow<BleError?> = _error.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 64)
    /** Ход подключения для журнала «Радио (dev)»: без содержимого сообщений и без ключей. */
    val events: SharedFlow<String> = _events
    private fun note(text: String) { _events.tryEmit("ble-direct: $text") }

    /** Расшифрованные пакеты: (статический ключ отправителя, пакет `AppMessage`). */
    private val _incoming = MutableSharedFlow<Pair<ByteArray, ByteArray>>(extraBufferCapacity = 64)
    val incoming: SharedFlow<Pair<ByteArray, ByteArray>> = _incoming

    private class Live(val session: SecureBleSession, val remote: ByteArray, val deviceId: String, val weInitiated: Boolean, var lastActivity: Long)

    private val live = LinkedHashMap<String, Live>() // по hex статического ключа собеседника
    private val lock = Any()
    private val wanted = HashSet<String>()           // с кем нужно держать связь (подключали сами)
    private var advertiseJob: Job? = null
    private var acceptJob: Job? = null
    private var scanJob: Job? = null
    private var autoScanJob: Job? = null
    private val lastSeenAt = HashMap<String, Long>()

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    // ---------- включение ----------

    /** Включает рекламу и приём подключений. `false` — Bluetooth недоступен ([error] объясняет). */
    fun start(): Boolean {
        if (_enabled.value) return true
        radio.unavailableReason()?.let { note("недоступно: $it"); _error.value = BleError.UNAVAILABLE; return false }
        _error.value = null
        _enabled.value = true
        advertiseJob = scope.launch {
            while (true) {
                val tag = BleTag.compute(ownStatic, BleTag.bucket(now()))
                if (!radio.startAdvertising(tag, BleTag.displayName(tag))) note("реклама не запустилась")
                else note("реклама ${BleTag.displayName(tag)}")
                val toNext = BleTag.BUCKET_MS - (now() % BleTag.BUCKET_MS)
                delay(toNext.coerceAtLeast(1_000L))
            }
        }
        acceptJob = radio.incomingConnections.onEach { pipe -> scope.launch { acceptIncoming(pipe) } }.launchIn(scope)
        if (autoScanIntervalMs > 0) autoScanJob = scope.launch {
            while (true) {
                delay(autoScanIntervalMs)
                if (!_scanning.value) startScan(autoScanDurationMs, reset = false)
            }
        }
        note("включено")
        return true
    }

    /** Выключает канал: реклама, сканирование и все соединения останавливаются. */
    fun stop() {
        advertiseJob?.cancel(); advertiseJob = null
        acceptJob?.cancel(); acceptJob = null
        autoScanJob?.cancel(); autoScanJob = null
        stopScan()
        synchronized(lock) { wanted.clear() }
        radio.stopAdvertising()
        closeAll()
        _enabled.value = false
        _connecting.value = false
        note("выключено")
    }

    // ---------- сканирование ----------

    /** Ищет устройства Privet рядом [durationMs] мс; результаты — в [nearby]. */
    fun startScan(durationMs: Long = 15_000L, reset: Boolean = true) {
        if (_scanning.value) return
        radio.unavailableReason()?.let { _error.value = BleError.UNAVAILABLE; note("недоступно: $it"); return }
        if (reset) { _error.value = null; _nearby.value = emptyList() }
        _scanning.value = true
        note("поиск устройств рядом")
        val job = scope.launch {
            radio.scan().onEach { s -> onSighting(s) }.launchIn(this)
            delay(durationMs)
            stopScan()
        }
        scanJob = job
    }

    fun stopScan() {
        scanJob?.cancel(); scanJob = null
        if (_scanning.value) note("поиск остановлен")
        _scanning.value = false
    }

    private suspend fun onSighting(s: BleSighting) {
        val t = now()
        val known = contacts().firstOrNull { BleTag.matches(s.tag, it.staticPublic, t) }
        val device = NearbyDevice(s.deviceId, known?.alias ?: BleTag.displayName(s.tag), known, s.rssi, t)
        _nearby.value = (_nearby.value.filterNot { it.deviceId == s.deviceId } + device)
            .filter { t - it.seenAt <= sightingTtlMs }.sortedByDescending { it.rssi }
        if (known != null) {
            val k = hex(known.staticPublic)
            val prev = synchronized(lock) { lastSeenAt.put(k, t) }
            if (prev == null || t - prev >= sightingTtlMs) onContactSeen(known.staticPublic)
        }
    }

    // ---------- подключение ----------

    /** Подключается к устройству из [nearby] (тап в списке). Только контакты; `true` — соединение установлено. */
    suspend fun connect(deviceId: String): Boolean {
        val d = _nearby.value.firstOrNull { it.deviceId == deviceId } ?: run { _error.value = BleError.NOT_FOUND; return false }
        val c = d.contact ?: run { _error.value = BleError.NOT_A_CONTACT; note("не контакт — отказ"); return false }
        synchronized(lock) { wanted += hex(c.staticPublic) }
        return connectTo(deviceId, c)
    }

    private suspend fun connectTo(deviceId: String, c: BleContactKeys): Boolean {
        _connecting.value = true
        _error.value = null
        var failure = BleError.CONNECT_FAILED
        val ok = try {
            policy.run(
                onAttempt = { n -> note("подключение, попытка $n из ${policy.maxAttempts}") },
                giveUp = { synchronized(lock) { hex(c.staticPublic) !in wanted } }
            ) {
                val pipe = radio.connect(deviceId)
                if (pipe == null) { failure = BleError.CONNECT_FAILED; false }
                else {
                    val session = SecureBleSession(pipe, scope, keyManager) { note(it) }
                    val good = session.handshakeAsInitiator(ownStatic, c.staticPublic, c.signingPublic, handshakeTimeoutMs)
                    if (good) (register(session, deviceId, weInitiated = true) || isConnected(c.staticPublic)) else { failure = BleError.HANDSHAKE_FAILED; false }
                }
            }
        } finally { _connecting.value = false }
        if (!ok) { _error.value = failure; note("не удалось подключиться: ${failure.name}") }
        return ok
    }

    private suspend fun acceptIncoming(pipe: BlePipe) {
        note("входящее подключение")
        val session = SecureBleSession(pipe, scope, keyManager) { note(it) }
        val all = contacts()
        val ok = session.handshakeAsResponder({ st -> all.firstOrNull { it.staticPublic.contentEquals(st) }?.signingPublic }, handshakeTimeoutMs)
        if (ok) register(session, pipe.remoteId, weInitiated = false)
    }

    /** Заносит сессию в таблицу: одна сессия на собеседника, не больше [maxConnections]. `false` — эту сессию закрыли как лишнюю. */
    private fun register(session: SecureBleSession, deviceId: String, weInitiated: Boolean): Boolean {
        val remote = session.remoteStatic ?: run { session.close(); return false }
        val key = hex(remote)
        val victims = ArrayList<SecureBleSession>()
        val keepNew: Boolean
        synchronized(lock) {
            val existing = live[key]
            if (existing != null) {
                // Двое подключились друг к другу одновременно: остаётся сессия, начатая тем, у кого меньше ключ (оба решают одинаково).
                val keepOld = compare(existing.session.initiatorStatic!!, session.initiatorStatic!!) <= 0 && existing.session.isOpen
                if (keepOld) { keepNew = false } else { victims += existing.session; live.remove(key); keepNew = true }
            } else keepNew = true
            if (keepNew) {
                while (live.size >= maxConnections) {
                    val lru = live.values.minByOrNull { it.lastActivity } ?: break
                    // Вытесненное по лимиту переподключать нельзя (иначе соединения вытесняют друг друга по кругу): снимаем и «нужность».
                    victims += lru.session; live.remove(hex(lru.remote)); wanted -= hex(lru.remote)
                    note("лимит $maxConnections соединений: закрыто самое давнее")
                }
                live[key] = Live(session, remote, deviceId, weInitiated, now())
            }
        }
        victims.forEach { it.close() }
        if (!keepNew) { session.close(); note("дубликат соединения закрыт"); return false }
        publishPeers()
        note("подключено ${if (weInitiated) "(мы клиент)" else "(мы сервер)"}")
        scope.launch {
            for (packet in session.data) {
                synchronized(lock) { live[key]?.lastActivity = now() }
                _incoming.emit(remote to packet)
            }
        }
        scope.launch {
            session.awaitClosed()
            val ours = synchronized(lock) { if (live[key]?.session === session) { live.remove(key); true } else false }
            if (ours) {
                publishPeers(); note("связь потеряна")
                if (weInitiated) reconnect(key, remote, deviceId)
            }
        }
        onPeerConnected(remote)
        return true
    }

    private fun compare(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) { val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF); if (d != 0) return d }
        return a.size - b.size
    }

    /** Разорванное соединение, открытое нами и нужное нам: до [TcpReconnectPolicy.maxAttempts] попыток с паузой. */
    private fun reconnect(key: String, remote: ByteArray, lastDeviceId: String) {
        if (!synchronized(lock) { key in wanted }) return
        scope.launch {
            delay(policy.delayMs) // дать собеседнику/радио прийти в себя; заодно клиенты увидят разрыв
            val c = contacts().firstOrNull { it.staticPublic.contentEquals(remote) } ?: return@launch
            if (synchronized(lock) { live.containsKey(key) }) return@launch
            // MAC на Android может смениться: берём свежее устройство с подходящим тегом, иначе прежний адрес
            val device = _nearby.value.firstOrNull { it.contact?.staticPublic?.contentEquals(remote) == true }?.deviceId ?: lastDeviceId
            if (!connectTo(device, c)) _error.value = BleError.LOST
        }
    }

    // ---------- отправка ----------

    /**
     * Отправляет пакет контакту с ключом [remoteStatic]: по открытому соединению; если его нет, а устройство контакта замечено рядом
     * (по тегу в рекламе) — сначала подключается. `false` — доставить сейчас нельзя (повторит очередь исходящих).
     */
    suspend fun send(remoteStatic: ByteArray, packet: ByteArray): Boolean {
        if (!_enabled.value) return false
        val key = hex(remoteStatic)
        val session = synchronized(lock) { live[key]?.session }
        if (session != null && session.isOpen) {
            val ok = session.send(packet)
            if (ok) synchronized(lock) { live[key]?.lastActivity = now() }
            return ok
        }
        val c = contacts().firstOrNull { it.staticPublic.contentEquals(remoteStatic) } ?: return false
        val t = now()
        val sighting = _nearby.value.firstOrNull { it.contact?.staticPublic?.contentEquals(remoteStatic) == true && t - it.seenAt <= sightingTtlMs } ?: return false
        synchronized(lock) { wanted += key }
        if (!connectTo(sighting.deviceId, c)) return false
        return synchronized(lock) { live[key]?.session }?.send(packet) ?: false
    }

    /** Есть ли сейчас открытое соединение с контактом [remoteStatic]. */
    fun isConnected(remoteStatic: ByteArray): Boolean = synchronized(lock) { live[hex(remoteStatic)]?.session?.isOpen == true }

    /** Отключиться от собеседника (или от всех при `null`) без переподключения. */
    fun disconnect(remoteStatic: ByteArray? = null) {
        val victims = synchronized(lock) {
            if (remoteStatic == null) { wanted.clear(); live.values.map { it.session }.also { live.clear() } }
            else { wanted -= hex(remoteStatic); listOfNotNull(live.remove(hex(remoteStatic))?.session) }
        }
        victims.forEach { it.close() }
        publishPeers()
    }

    private fun closeAll() = disconnect(null)

    private fun publishPeers() {
        _peers.value = synchronized(lock) { live.values.map { BlePeerInfo(it.remote, it.deviceId, it.weInitiated) } }
    }
}
