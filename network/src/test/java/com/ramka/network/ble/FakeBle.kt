package com.ramka.network.ble

import com.ramka.crypto.keys.KeyManager
import com.ramka.crypto.keys.InMemoryKeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Парный мок GATT: кадры одного конца попадают в приём другого, по порядку; обрыв закрывает оба. */
class FakePipe(override val remoteId: String, override val maxChunk: Int, private val log: (ByteArray) -> Unit) : BlePipe {
    private val rx = Channel<ByteArray>(Channel.UNLIMITED)
    lateinit var other: FakePipe
    @Volatile private var open = true
    override val incoming: Flow<ByteArray> get() = rx.receiveAsFlow()
    override val isOpen get() = open
    override suspend fun send(chunk: ByteArray): Boolean {
        if (!open || !other.open) return false
        check(chunk.size <= maxChunk) { "кадр ${chunk.size} Б больше MTU-лимита $maxChunk" }
        log(chunk)
        other.rx.trySend(chunk.copyOf())
        return true
    }
    /** Подсунуть собеседнику кадр, которого он не отправлял (подделка/повтор). */
    fun inject(chunk: ByteArray) { other.rx.trySend(chunk) }
    override fun close() { if (!open) return; open = false; rx.close(); if (other.open) other.close() }
}

/** «Эфир»: радио телефонов, кто кого видит и слышит. */
class FakeBleAir {
    val radios = HashMap<String, FakeBleRadio>()
    val blocked = HashSet<Pair<String, String>>() // «вне зоны»: пары, которые не видят друг друга
    fun inRange(a: String, b: String) = (a to b) !in blocked && (b to a) !in blocked

    /** Вышли из зоны: новые подключения невозможны, а уже открытое соединение между ними рвётся (как в жизни). */
    fun moveApart(a: String, b: String) {
        blocked += (a to b)
        // закрываем ВСЕ соединения пары, а не только последнее (при одновременном подключении живое может быть более ранним)
        pipes.filter { (c, s, _) -> (c == a && s == b) || (c == b && s == a) }.forEach { it.third.close() }
    }
    /** Все соединения, открытые когда-либо: (клиент, сервер, конец клиента). */
    val pipes = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, FakePipe>>()
    fun moveTogether(a: String, b: String) { blocked.remove(a to b); blocked.remove(b to a) }
    fun radio(id: String, chunk: Int = 200) = FakeBleRadio(this, id, chunk).also { radios[id] = it }
}

class FakeBleRadio(private val air: FakeBleAir, val id: String, private val chunk: Int) : BleRadio {
    @Volatile var bluetoothOn = true
    @Volatile var refuseConnections = false
    @Volatile var advertisedTag: ByteArray? = null
    @Volatile var advertisedName: String? = null
    val connectAttempts = AtomicInteger(0)
    val sentChunks = CopyOnWriteArrayList<ByteArray>()
    /** Открытые соединения, где мы клиент: deviceId собеседника → наш конец. */
    val clientPipes = HashMap<String, FakePipe>()
    private val serverQueue = Channel<BlePipe>(Channel.UNLIMITED)

    override fun unavailableReason(): String? = if (bluetoothOn) null else "Bluetooth выключен"
    override fun startAdvertising(tag: ByteArray, name: String): Boolean { advertisedTag = tag; advertisedName = name; return bluetoothOn }
    override fun stopAdvertising() { advertisedTag = null; advertisedName = null }
    override val incomingConnections: Flow<BlePipe> get() = serverQueue.receiveAsFlow()

    override fun scan(): Flow<BleSighting> = flow {
        while (true) {
            for ((otherId, r) in air.radios.toMap()) {
                val tag = r.advertisedTag ?: continue
                if (otherId != id && air.inRange(id, otherId)) emit(BleSighting(otherId, tag, rssi = -50))
            }
            delay(15)
        }
    }

    override suspend fun connect(deviceId: String): BlePipe? {
        connectAttempts.incrementAndGet()
        val target = air.radios[deviceId] ?: return null
        if (!bluetoothOn || refuseConnections || target.refuseConnections || target.advertisedTag == null || !air.inRange(id, deviceId)) return null
        val mine = FakePipe(deviceId, chunk) { sentChunks += it }
        val theirs = FakePipe(id, chunk) { target.sentChunks += it }
        mine.other = theirs; theirs.other = mine
        clientPipes[deviceId] = mine
        air.pipes += Triple(id, deviceId, mine)
        target.serverQueue.trySend(theirs)
        return mine
    }

    /** Оборвать все соединения этого телефона. */
    fun dropAll() { air.pipes.filter { it.first == id }.forEach { it.third.close() }; clientPipes.values.forEach { it.close() } }
}

/** Телефон для тестов: свой KeyManager, радио и [DirectBleLink]. Контакты задаются через [know]. */
class Phone(val name: String, air: FakeBleAir, scope: CoroutineScope, chunk: Int = 200, policy: com.ramka.network.mesh.TcpReconnectPolicy = com.ramka.network.mesh.TcpReconnectPolicy(3, 40),
            maxConnections: Int = 2, clock: () -> Long = { System.currentTimeMillis() }, sightingTtlMs: Long = 30_000L, autoScanMs: Long = 0L) {
    /** Хуки приложения (в тестах интеграции — «повторить очередь»). */
    @Volatile var peerCallback: (ByteArray) -> Unit = {}
    @Volatile var seenCallback: (ByteArray) -> Unit = {}
    val keys = KeyManager(InMemoryKeyValueStore())
    val identity = keys.getOrCreateIdentity()
    val radio = air.radio(name, chunk)
    val contacts = CopyOnWriteArrayList<BleContactKeys>()
    val connectedEvents = CopyOnWriteArrayList<String>()
    val received = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    val link = DirectBleLink(
        scope, radio, keys, { contacts.toList() }, now = clock, policy = policy, maxConnections = maxConnections, handshakeTimeoutMs = 3_000, sightingTtlMs = sightingTtlMs,
        onPeerConnected = { st -> connectedEvents += st.joinToString("") { "%02x".format(it) }; peerCallback(st) },
        onContactSeen = { st -> seenCallback(st) }, autoScanIntervalMs = autoScanMs, autoScanDurationMs = 150
    )
    val staticPublic get() = identity.x25519Public

    /** Считать [other] контактом (как после обмена QR). */
    fun know(other: Phone, alias: String = other.name) { contacts += BleContactKeys(other.identity.x25519Public, other.identity.ed25519Public, alias) }
}
