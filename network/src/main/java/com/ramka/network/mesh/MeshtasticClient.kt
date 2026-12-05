package com.ramka.network.mesh

import com.ramka.domain.lora.MeshNodeId
import com.ramka.domain.lora.RadioPacket
import com.ramka.domain.lora.RadioSendResult
import com.ramka.domain.lora.RadioState
import com.ramka.domain.lora.RadioTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Параметры клиента.
 *
 * @param portnum порт, по которому ходят кадры Privet. По умолчанию PRIVATE_APP (256): TEXT_MESSAGE_APP не подходит, прошивка может
 *   пережать его содержимое как текст (Unishox2) и штатные приложения показали бы шифртекст как «сообщение».
 * @param channelIndex индекс канала ноды (0 — основной)
 * @param wantAck просить подтверждение приёма нодой-получателем (повторные передачи делает прошивка)
 * @param hopLimit максимум ретрансляций
 * @param configTimeoutMs сколько ждать завершения выгрузки конфигурации; при превышении соединение разрывается
 * @param queueStatusTimeoutMs сколько ждать отчёта ноды об очереди передачи; нет отчёта — считаем пакет принятым
 * @param heartbeatIntervalMs период «телефон жив»; 0 — не слать
 */
class MeshtasticConfig(
    val portnum: Int = MeshPort.PRIVATE_APP,
    val channelIndex: Int = 0,
    val wantAck: Boolean = true,
    val hopLimit: Int = 3,
    val configTimeoutMs: Long = 30_000,
    val queueStatusTimeoutMs: Long = 2_000,
    val heartbeatIntervalMs: Long = 5 * 60_000L
)

/** Нода, о которой известно по выгрузке NodeDB или по пакету NODEINFO_APP. */
class MeshNode(val nodeId: String, val longName: String?, val shortName: String?, val lastHeardEpochSec: Long?)

/**
 * Клиент Meshtastic поверх [MeshLink]; для остального кода — [RadioTransport] (LORA_PROTOCOL.md §6).
 *
 * Жизненный цикл: когда [MeshLink.connected] становится `true`, клиент шлёт `want_config_id`, читает выгрузку (`my_info`, `node_info`, ...)
 * и после `config_complete_id` с тем же числом переходит в [RadioState.Ready]; при потере связи — в [RadioState.Disconnected].
 * Нет завершения выгрузки за [MeshtasticConfig.configTimeoutMs] — просит [MeshLink.disconnect].
 *
 * Приём: пакеты с `portnum` из конфигурации, адресованные ЭТОЙ ноде, отдаются в [incoming]; широковещательные и чужие отбрасываются.
 * Пакеты NODEINFO_APP обновляют [nodes]. Отправка: `Data { portnum, payload }` на заданный nodeId с `want_ack`.
 * [RadioSendResult.Accepted] — нода приняла пакет в очередь передачи (или не ответила об очереди за таймаут), а НЕ «получатель получил».
 */
class MeshtasticClient(
    private val link: MeshLink,
    private val scope: CoroutineScope,
    private val config: MeshtasticConfig = MeshtasticConfig(),
    private val random: () -> Int = { SecureRandom().nextInt() },
    private val log: (String) -> Unit = {}
) : RadioTransport {

    private val _state = MutableStateFlow<RadioState>(RadioState.Disconnected)
    override val state: StateFlow<RadioState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 128)

    /** Ход работы клиента (сессия, полученные FromRadio, причины отброшенных пакетов) — без содержимого сообщений; для журнала dev-экрана. */
    val events: SharedFlow<String> = _events

    private fun note(text: String) {
        _events.tryEmit(text)
        log(text)
    }

    private val inbox = Channel<RadioPacket>(capacity = INBOX_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val incoming: Flow<RadioPacket> = inbox.receiveAsFlow()

    private val _nodes = MutableStateFlow<Map<String, MeshNode>>(emptyMap())

    /** Известные ноды (идентификатор вида `!a1b2c3d4`). Переживает переподключения в пределах жизни клиента. */
    val nodes: StateFlow<Map<String, MeshNode>> = _nodes.asStateFlow()

    /** Ожидатели отчёта об очереди передачи по id пакета; `null` в результате — связь потеряна, пока ждали. */
    private val pendingQueue = ConcurrentHashMap<Int, CompletableDeferred<FromRadioMsg.QueueStatus?>>()

    @Volatile private var ownNodeNum: Int? = null
    private var job: Job? = null

    /** Запускает наблюдение за связью. Повторный вызов ничего не делает. */
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            link.connected.collectLatest { up ->
                if (up) runSession() else reset()
            }
        }
    }

    /** Останавливает клиента; ноду не отключает. */
    fun stop() {
        job?.cancel()
        job = null
        reset()
    }

    private fun reset() {
        ownNodeNum = null
        _state.value = RadioState.Disconnected
        pendingQueue.values.forEach { it.complete(null) }
        pendingQueue.clear()
    }

    private suspend fun runSession() {
        try {
            coroutineScope {
                _state.value = RadioState.Connecting
                note("Meshtastic: сессия начата")
                ownNodeNum = null
                val nonce = nonZeroRandom()
                val configDone = CompletableDeferred<Unit>()

                // Подписываемся ДО записи запроса: иначе первые сообщения выгрузки можно потерять.
                val reader = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        link.fromRadio.onEach { bytes ->
                            // Ошибка разбора одного сообщения не должна обрывать чтение: иначе сессия молча умирает.
                            try {
                                handle(bytes, nonce, configDone)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                note("Meshtastic: ошибка обработки FromRadio: ${e.javaClass.simpleName}")
                            }
                        }.collect()
                        note("Meshtastic: поток FromRadio закрыт")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        note("Meshtastic: чтение из ноды прервано: ${e.javaClass.simpleName}")
                    }
                }

                if (!link.write(MeshCodec.encodeWantConfig(nonce))) {
                    note("Meshtastic: не удалось отправить want_config_id")
                    link.disconnect()
                    reader.cancel()
                    return@coroutineScope
                }
                val completed = withTimeoutOrNull(config.configTimeoutMs) { configDone.await() } != null
                val own = ownNodeNum
                if (!completed || own == null) {
                    note("Meshtastic: нода не завершила выгрузку конфигурации за ${config.configTimeoutMs} мс")
                    link.disconnect()
                    reader.cancel()
                    return@coroutineScope
                }
                _state.value = RadioState.Ready(MeshNodeId.format(own))
                note("Meshtastic: нода готова ${MeshNodeId.format(own)}")
                if (config.heartbeatIntervalMs > 0) {
                    launch {
                        while (true) {
                            delay(config.heartbeatIntervalMs)
                            link.write(MeshCodec.encodeHeartbeat())
                        }
                    }
                }
                reader.join() // поток FromRadio закончился — связь закрыта
            }
        } finally {
            reset()
        }
    }

    private fun handle(bytes: ByteArray, nonce: Int, configDone: CompletableDeferred<Unit>) {
        when (val msg = MeshCodec.decodeFromRadio(bytes)) {
            null -> note("Meshtastic: повреждённое сообщение FromRadio отброшено")
            is FromRadioMsg.MyInfo -> ownNodeNum = msg.myNodeNum
            is FromRadioMsg.NodeInfo -> rememberNode(msg.num, msg.user, msg.lastHeardSec.takeIf { it > 0 })
            is FromRadioMsg.ConfigComplete -> if (msg.id == nonce) {
                if (ownNodeNum != null) configDone.complete(Unit) else note("Meshtastic: выгрузка завершена, но my_info не получен")
            }
            is FromRadioMsg.QueueStatus -> pendingQueue.remove(msg.meshPacketId)?.complete(msg)
            is FromRadioMsg.Packet -> handlePacket(msg.packet)
            FromRadioMsg.Rebooted -> note("Meshtastic: нода сообщила о перезагрузке")
            FromRadioMsg.Other -> Unit
        }
    }

    private fun handlePacket(p: MeshPacketIn) {
        val own = ownNodeNum ?: run { note("Meshtastic: пакет отброшен — my_info ещё не получен"); return }
        if (p.from == own) { note("Meshtastic: собственный пакет проигнорирован"); return }
        when (p.portnum) {
            config.portnum -> if (p.to == own) {
                inbox.trySend(RadioPacket(MeshNodeId.format(p.from), p.payload))
                note("Meshtastic: пакет от ${MeshNodeId.format(p.from)} (${p.payload.size} Б) передан транспорту")
            } else {
                note("Meshtastic: пакет адресован ${MeshNodeId.format(p.to)}, а не нам (${MeshNodeId.format(own)}) — отброшен")
            }
            MeshPort.NODEINFO_APP -> MeshCodec.decodeUser(p.payload)?.let { rememberNode(p.from, it, null) }
            else -> note("Meshtastic: пакет порта ${p.portnum} проигнорирован (ждём ${config.portnum})")
        }
    }

    private fun rememberNode(num: Int, user: MeshUser?, lastHeardSec: Long?) {
        val id = MeshNodeId.format(num)
        val old = _nodes.value[id]
        val node = MeshNode(
            nodeId = id,
            longName = user?.longName?.takeIf { it.isNotEmpty() } ?: old?.longName,
            shortName = user?.shortName?.takeIf { it.isNotEmpty() } ?: old?.shortName,
            lastHeardEpochSec = lastHeardSec ?: old?.lastHeardEpochSec
        )
        _nodes.value = _nodes.value + (id to node)
    }

    override suspend fun send(toNodeId: String, payload: ByteArray): RadioSendResult {
        if (_state.value !is RadioState.Ready) return RadioSendResult.NotConnected
        if (payload.size > MESH_DATA_PAYLOAD_LEN) return RadioSendResult.TooLarge
        val to = MeshNodeId.parse(toNodeId) ?: return RadioSendResult.Failed("некорректный nodeId")
        val id = nonZeroRandom()
        val bytes = MeshCodec.encodePacket(to, id, config.portnum, payload, config.wantAck, config.hopLimit, config.channelIndex)

        val queued = CompletableDeferred<FromRadioMsg.QueueStatus?>()
        pendingQueue[id] = queued
        try {
            if (!link.write(bytes)) return RadioSendResult.Failed("запись в ноду не удалась")
            val status = withTimeoutOrNull(config.queueStatusTimeoutMs) { queued.await() }
            return when {
                status == null && _state.value !is RadioState.Ready -> RadioSendResult.NotConnected // связь пропала, пока ждали
                status != null && status.res != 0 -> RadioSendResult.Failed("очередь ноды отклонила пакет (код ${status.res})")
                else -> RadioSendResult.Accepted // отчёт об очереди не пришёл за таймаут — считаем принятым
            }
        } finally {
            pendingQueue.remove(id)
        }
    }

    private fun nonZeroRandom(): Int {
        var v = random()
        while (v == 0) v = random()
        return v
    }

    private companion object {
        const val INBOX_CAPACITY = 128
    }
}
