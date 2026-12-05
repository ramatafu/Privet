package com.ramka.network.mesh

import com.ramka.crypto.lora.LoraCipher
import com.ramka.crypto.lora.LoraRole
import com.ramka.domain.lora.LoraDecoded
import com.ramka.domain.lora.LoraEnvelope
import com.ramka.domain.lora.MeshNodeId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Симулированная соседняя нода: попадает в выгрузку NodeDB и может «говорить» через [SimMeshLink.injectFrom]. */
class SimNode(val num: Int, val longName: String, val shortName: String) {
    val nodeId: String get() = MeshNodeId.format(num)
}

/**
 * Эмуляция ноды Meshtastic для разработки и тестов (этап L4.5): позволяет пройти весь цикл «рукопожатие → отправка → приём»
 * без железа и без BLE. На стороне [MeshtasticClient] она неотличима от настоящей связи ([MeshLink]).
 *
 * Поведение:
 *  - `want_config_id` → `my_info`, по одному `node_info` на каждую из [peers], `config_complete_id` с тем же числом;
 *  - `ToRadio.packet` на порт [echoPort] → `QueueStatus` (res = 0) и, если [echo] включено, эхо через [echoDelayMs]:
 *    тот же payload возвращается как пакет ОТ адресата (`from = to`). Так работает любой nodeId из QR, а не только узлы [peers];
 *    для широковещательного адреса эхо приходит от первого из [peers];
 *  - `disconnect` → связь падает (`connected = false`); `heartbeat` игнорируется.
 *
 * Если для адресата зарегистрирована пара ([registerPairing]), эхо — «настоящий собеседник»: кадр открывается ключом пары и запечатывается
 * обратно своей ролью, поэтому приложение расшифровывает его (кадры «чужой ролью» иначе не открываются: ключи направлений разные).
 * Без пары эхо — те же байты (годится для проверки транспорта, но приложение его не расшифрует).
 *
 * Связь изначально разорвана: [connect] поднимает её, [disconnectLink] роняет. Сервисные сообщения [injectFrom] — «нода X что-то сказала».
 * Никакой сети и никакого железа класс не использует.
 *
 * @param ownNodeNum номер «нашей» симулированной ноды
 */
class SimMeshLink(
    private val scope: CoroutineScope,
    val ownNodeNum: Int = DEFAULT_OWN_NODE,
    val peers: List<SimNode> = listOf(SimNode(DEFAULT_PEER_NODE, "Борис (sim)", "БОР")),
    @Volatile var echo: Boolean = true,
    @Volatile var echoDelayMs: Long = 300,
    private val echoPort: Int = MeshPort.PRIVATE_APP
) : MeshLink {

    /**
     * Откуда симулятор берёт ключ пары для адресата, если [registerPairing] для него не вызывали: по nodeId возвращает шифр СИМУЛЯТОРА
     * (обратная роль) или null. В приложении это ключи из SecureKeyStore, поэтому эхо работает и после перезапуска, и для любого
     * LoRa-контакта. Каждый вызов даёт новый шифр: симулятор обнуляет его после использования.
     */
    @Volatile var pairingResolver: suspend (nodeId: String) -> LoraCipher? = { null }

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** Что видит «нода»: принятые пакеты, отчёты очереди, эхо и причины, по которым эха нет. Для журнала dev-экрана. */
    val events: SharedFlow<String> = _events

    private fun event(text: String) { _events.tryEmit(text) }

    private val _connected = MutableStateFlow(false)
    override val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /** Один постоянный канал FromRadio: его не подменяют при переподключении, поэтому читатель и писатель не могут разойтись по разным каналам. */
    private val rx = Channel<ByteArray>(Channel.UNLIMITED)
    override val fromRadio: Flow<ByteArray> = flow { emitAll(rx.receiveAsFlow()) } // постоянный канал: читает активная сессия клиента

    val ownNodeId: String get() = MeshNodeId.format(ownNodeNum)

    /** Пары, известные симулированным нодам: nodeId (номер) → шифр с ролью СИМУЛЯТОРА. */
    private val pairings = ConcurrentHashMap<Int, LoraCipher>()

    /** Симулятор выступает собеседником на ноде [nodeId] с секретом [secret]; [simRole] — роль СИМУЛЯТОРА в паре (у приложения — обратная). */
    fun registerPairing(nodeId: String, secret: ByteArray, simRole: LoraRole) {
        val num = MeshNodeId.parse(nodeId) ?: return
        pairings.put(num, LoraCipher(secret, simRole))?.wipe()
    }

    /**
     * Симулированная нода (первая из [peers]) «сканирует» наш QR: запоминает пару в роли RESPONDER и шлёт «привет» с собственным nodeId и [name].
     * Приложение-инициатор получит кадр, создаст контакт и закрепит секрет (путь `acceptHelloFromPending`). Нужна установленная связь.
     */
    fun simScansInvite(secret: ByteArray, name: String) {
        val peer = peers.firstOrNull() ?: return
        registerPairing(peer.nodeId, secret, LoraRole.RESPONDER)
        val hello = LoraEnvelope().encodeHello(peer.nodeId, name)
        val cipher = pairings[peer.num] ?: return
        val sealed = synchronized(cipher) { cipher.seal(hello.type, hello.inner, 0) }
        injectFrom(peer.num, sealed)
    }

    /** Поднимает «соединение» (клиент сам начнёт рукопожатие). Остатки прошлого сеанса из канала выбрасываются. */
    fun connect() {
        while (rx.tryReceive().isSuccess) { /* сбрасываем хвост */ }
        _connected.value = true
    }

    /** Роняет связь, как разрыв BLE. */
    fun disconnectLink() {
        _connected.value = false
    }

    override suspend fun disconnect() = disconnectLink()

    /** Пакет PRIVATE_APP «из эфира» от ноды [fromNum] нашей ноде; для проверки приёма без отправки. */
    fun injectFrom(fromNum: Int, payload: ByteArray, port: Int = echoPort) {
        if (!_connected.value) { event("sim: связь разорвана — пакет от ${MeshNodeId.format(fromNum)} не отправлен"); return }
        val queued = rx.trySend(framePacket(fromNum, ownNodeNum, port, payload)).isSuccess
        event(
            if (queued) "sim: → пакет от ${MeshNodeId.format(fromNum)} нашей ноде, ${payload.size} Б (в очереди FromRadio)"
            else "sim: пакет от ${MeshNodeId.format(fromNum)} НЕ поставлен в очередь FromRadio"
        )
    }

    override suspend fun write(toRadio: ByteArray): Boolean {
        if (!_connected.value) { event("sim: запись при разорванной связи"); return false }
        try {
            handleToRadio(toRadio)
        } catch (e: ProtoException) {
            return false
        }
        return true
    }

    private suspend fun handleToRadio(bytes: ByteArray) {
        val r = ProtoReader(bytes)
        while (r.hasMore()) {
            val tag = r.readTag()
            val wire = tag and 7
            when (tag ushr 3) {
                1 -> if (wire == 2) handlePacket(r.readMessage()) else r.skip(wire)
                3 -> if (wire == 0) sendConfig(r.readVarint().toInt()) else r.skip(wire)
                4 -> { r.skip(wire); _connected.value = false }
                else -> r.skip(wire) // heartbeat (7) и прочее
            }
        }
    }

    private suspend fun handlePacket(r: ProtoReader) {
        var to = 0; var id = 0; var port = 0; var payload = ByteArray(0)
        while (r.hasMore()) {
            val tag = r.readTag()
            val wire = tag and 7
            when (tag ushr 3) {
                2 -> if (wire == 5) to = r.readFixed32() else r.skip(wire)
                4 -> if (wire == 2) {
                    val d = r.readMessage()
                    while (d.hasMore()) {
                        val dt = d.readTag()
                        val dw = dt and 7
                        when (dt ushr 3) {
                            1 -> if (dw == 0) port = d.readVarint().toInt() else d.skip(dw)
                            2 -> if (dw == 2) payload = d.readBytes() else d.skip(dw)
                            else -> d.skip(dw)
                        }
                    }
                } else r.skip(wire)
                6 -> if (wire == 5) id = r.readFixed32() else r.skip(wire)
                else -> r.skip(wire)
            }
        }
        // Нода приняла пакет в очередь передачи.
        val status = ProtoWriter().apply { varint(2, 16); varint(3, 16); varint(4, id.toLong() and 0xFFFFFFFFL) }.toByteArray()
        rx.trySend(ProtoWriter().apply { message(11, status) }.toByteArray())

        event("sim: ← пакет to=${MeshNodeId.format(to)} port=$port ${payload.size} Б")
        if (!echo) { event("sim: эхо выключено"); return }
        if (port != echoPort) { event("sim: порт $port не PRIVATE_APP — эхо не делаю"); return }

        // Адресат: узел, которому отправили пакет (для broadcast — первый из peers). Ключ пары ищем по нему.
        val addressed = if (to == MESH_BROADCAST_NUM) peers.firstOrNull()?.num ?: return else to
        val addressedId = MeshNodeId.format(addressed)
        // Эхо не может прийти «от нас»: клиент отбрасывает пакеты со своим from как собственные. Если пакет адресован нашей же ноде
        // (например, у контакта в БД nodeId нашей ноды), отвечает первый симулированный узел.
        val from = if (addressed == ownNodeNum) peers.firstOrNull()?.num ?: return else addressed
        val fromId = MeshNodeId.format(from)

        val explicit = pairings[addressed]
        val cipher = explicit ?: pairingResolver(addressedId)
        val outPayload = if (cipher != null) {
            val reply = try {
                synchronized(cipher) {
                    val opened = cipher.open(payload)
                    when {
                        opened == null -> null
                        // «Привет» — не сообщение: настоящий собеседник его принимает и не возвращает. Эхо «привета» (с нашим же
                        // nodeId внутри) перепривязало бы контакт к нашей ноде.
                        LoraEnvelope().decode(opened.type, opened.plaintext) is LoraDecoded.Hello -> HELLO_ACCEPTED
                        else -> cipher.seal(opened.type, opened.plaintext, opened.epoch)
                    }
                }
            } finally {
                if (cipher !== explicit) cipher.wipe()
            }
            if (reply == null) {
                event("sim: кадр для $addressedId не открылся ключом пары — эхо не отправляю")
                return
            }
            if (reply === HELLO_ACCEPTED) {
                event("sim: принят «привет» от приложения (на него эхо не нужно)")
                return
            }
            reply
        } else {
            event("sim: пары для $addressedId нет (контакт не найден по nodeId) — эхо без шифрования, приложение его не прочитает")
            payload
        }
        val frame = framePacket(from, ownNodeNum, port, outPayload)
        val channel = rx
        scope.launch {
            delay(echoDelayMs)
            channel.trySend(frame)
            event("sim: → эхо от $fromId, ${outPayload.size} Б")
        }
    }

    private fun sendConfig(nonce: Int) {
        rx.trySend(ProtoWriter().apply { message(3, ProtoWriter().apply { varint(1, ownNodeNum.toLong() and 0xFFFFFFFFL) }.toByteArray()) }.toByteArray())
        for (p in peers) {
            val user = ProtoWriter().apply {
                bytes(1, p.nodeId.toByteArray())
                bytes(2, p.longName.toByteArray())
                bytes(3, p.shortName.toByteArray())
            }.toByteArray()
            val node = ProtoWriter().apply {
                varint(1, p.num.toLong() and 0xFFFFFFFFL)
                message(2, user)
                fixed32(5, (System.currentTimeMillis() / 1000).toInt())
            }.toByteArray()
            rx.trySend(ProtoWriter().apply { message(4, node) }.toByteArray())
        }
        rx.trySend(ProtoWriter().apply { varint(7, nonce.toLong() and 0xFFFFFFFFL) }.toByteArray())
    }

    private fun framePacket(from: Int, to: Int, port: Int, payload: ByteArray): ByteArray {
        val data = ProtoWriter().apply { varint(1, port.toLong()); bytes(2, payload) }.toByteArray()
        val pkt = ProtoWriter().apply { fixed32(1, from); fixed32(2, to); message(4, data); fixed32(6, nextPacketId()) }.toByteArray()
        return ProtoWriter().apply { message(2, pkt) }.toByteArray()
    }

    private var packetCounter = 0x1000
    private fun nextPacketId(): Int = synchronized(this) { ++packetCounter }

    private val HELLO_ACCEPTED = ByteArray(0)

    companion object {
        const val DEFAULT_OWN_NODE: Int = 0x51D0A001
        const val DEFAULT_PEER_NODE: Int = 0x51D0B002
    }
}
