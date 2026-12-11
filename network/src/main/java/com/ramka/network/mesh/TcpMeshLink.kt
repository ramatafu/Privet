package com.ramka.network.mesh

import com.ramka.network.local.LanAddressPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** Состояние TCP-соединения с нодой для интерфейса. */
enum class TcpState { DISCONNECTED, CONNECTING, CONNECTED }

/** Почему TCP-соединение не удалось или оборвалось; [message] показывается на экране. */
enum class TcpError(val message: String, val retryable: Boolean) {
    BAD_ADDRESS("Неверный адрес ноды: нужен IP вида 192.168.1.50", false),
    NOT_LOCAL("Адрес не из локальной сети: приложение соединяется только с локальными адресами", false),
    CONNECT_FAILED("Нода не отвечает: проверьте IP, что она включена и в той же Wi-Fi сети, и включён ли Wi-Fi в настройках ноды", true),
    CONNECTION_LOST("Связь с нодой потеряна, переподключиться не удалось", true)
}

/** Открывает сокет к ноде. Вынесено в интерфейс, чтобы приложение привязало сокет к Wi-Fi, а тесты подставили свой. */
fun interface TcpConnector {
    /** Блокирующий вызов; [IOException] — не удалось соединиться. */
    @Throws(IOException::class)
    fun open(host: String, port: Int, timeoutMs: Int): Socket
}

/** До [maxAttempts] попыток с паузой [delayMs] между ними (по умолчанию 3 попытки через 5 секунд). */
class TcpReconnectPolicy(val maxAttempts: Int = 3, val delayMs: Long = 5_000L) {
    init { require(maxAttempts >= 1) }

    /** Повторяет [attempt] до первого успеха; [giveUp] после неудачи может отменить повторы. `true` — удалось. */
    suspend fun run(
        onAttempt: (number: Int) -> Unit = {},
        giveUp: () -> Boolean = { false },
        attempt: suspend () -> Boolean
    ): Boolean {
        for (number in 1..maxAttempts) {
            onAttempt(number)
            if (attempt()) return true
            if (giveUp() || number == maxAttempts) return false
            delay(delayMs)
        }
        return false
    }
}

/**
 * [MeshLink] поверх TCP-сервера Meshtastic (стационарная нода в домашней Wi-Fi, порт [DEFAULT_PORT]).
 *
 * Тот же `ToRadio`/`FromRadio`, что и по BLE, но в потоковом обрамлении [StreamFraming]. После соединения `connected = true`, и
 * [MeshtasticClient] сам начинает рукопожатие `want_config_id` (и шлёт «телефон жив»). Чтение идёт в отдельной корутине на
 * [Dispatchers.IO]; запись — по одному сообщению под мьютексом.
 *
 * Неожиданный разрыв (нода выключена, пропал Wi-Fi, закрытый сокет) → переподключение по [policy] (3 попытки через 5 с); если не вышло —
 * [TcpError.CONNECTION_LOST]. Адрес должен быть литералом локального IP ([LanAddressPolicy]); DNS не используется.
 *
 * Пароль: TCP-интерфейс Meshtastic 2.7 пароля не проверяет, поэтому [connect] принимает его только для будущего прокси/туннеля —
 * в нашем протоколе он нигде не передаётся и не сохраняется; факт его указания попадает в журнал (без самого значения).
 */
class TcpMeshLink(
    private val scope: CoroutineScope,
    private val connector: TcpConnector = TcpConnector { host, port, timeoutMs ->
        Socket().also { s ->
            try { s.connect(InetSocketAddress(host, port), timeoutMs) } catch (e: IOException) { s.close(); throw e }
        }
    },
    private val policy: TcpReconnectPolicy = TcpReconnectPolicy(),
    private val connectTimeoutMs: Int = 8_000
) : MeshLink {

    private val _state = MutableStateFlow(TcpState.DISCONNECTED)
    val state: StateFlow<TcpState> = _state.asStateFlow()

    private val _error = MutableStateFlow<TcpError?>(null)
    val error: StateFlow<TcpError?> = _error.asStateFlow()

    /** Адрес ноды, к которой подключаемся (`host:port`); имя в mesh приходит позже через handshake клиента. */
    private val _target = MutableStateFlow<String?>(null)
    val target: StateFlow<String?> = _target.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** Ход подключения для журнала «Радио (dev)»: адреса, размеры, причины разрыва — без содержимого сообщений. */
    val events: SharedFlow<String> = _events

    private fun note(text: String) { _events.tryEmit("tcp: $text") }

    private val _connected = MutableStateFlow(false)
    override val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val rx = Channel<ByteArray>(Channel.UNLIMITED)
    override val fromRadio: Flow<ByteArray> = flow { emitAll(rx.receiveAsFlow()) }

    @Volatile private var supervisor: Job? = null
    @Volatile private var session: Session? = null
    @Volatile private var wanted: String? = null

    /** Подключиться к ноде [host]:[port]; повторные попытки и переподключение — внутри. [password] см. описание класса. */
    fun connect(host: String, port: Int = DEFAULT_PORT, password: String? = null) {
        supervisor?.cancel()
        session?.close()
        // Клиент начинает рукопожатие по смене false → true. StateFlow склеивает быстрые смены, поэтому при переходе на другую ноду
        // даём «false» продержаться [SETTLE_MS], иначе клиент мог бы не заметить разрыв и не повторить рукопожатие.
        val wasUp = _connected.value
        _connected.value = false
        _error.value = null
        val h = host.trim()
        val key = "$h:$port"
        if (port !in 1..65535 || !LanAddressPolicy.isLiteralIp(h)) { fail(key, TcpError.BAD_ADDRESS); return }
        if (!LanAddressPolicy.allows(h)) { fail(key, TcpError.NOT_LOCAL); return }
        wanted = key
        _target.value = key
        if (!password.isNullOrEmpty()) note("пароль указан, но Meshtastic по TCP пароль не проверяет — не передаётся")
        supervisor = scope.launch { if (wasUp) delay(SETTLE_MS); supervise(h, port, key) }
    }

    private fun fail(key: String, error: TcpError) {
        wanted = null
        _target.value = key
        _error.value = error
        _connected.value = false
        _state.value = TcpState.DISCONNECTED
        note("отказ: ${error.name}")
    }

    /** Отключение по просьбе пользователя: без переподключения. */
    fun disconnectUser() {
        wanted = null
        supervisor?.cancel(); supervisor = null
        session?.close(); session = null
        _connected.value = false
        _state.value = TcpState.DISCONNECTED
        note("отключено пользователем")
    }

    /** Клиент просит разорвать (нода не ответила на рукопожатие): рвём сокет, супервизор переподключится по политике. */
    override suspend fun disconnect() { session?.close() }

    override suspend fun write(toRadio: ByteArray): Boolean {
        val s = session ?: return false
        if (!_connected.value) return false
        return s.write(toRadio)
    }

    // --- супервизор: подключение и переподключение ---

    private suspend fun supervise(host: String, port: Int, key: String) {
        var lostEarlier = false
        while (wanted == key) {
            _state.value = TcpState.CONNECTING
            var opened: Session? = null
            val ok = policy.run(
                onAttempt = { n -> note("подключение к $key, попытка $n из ${policy.maxAttempts}") }
            ) {
                // Блокирующий connect не прерывается отменой: если нас отменили (выбрали другую ноду), сокет, открывшийся позже, закрываем.
                val holder = java.util.concurrent.atomic.AtomicReference<Socket?>(null)
                try {
                    withContext(Dispatchers.IO) { holder.set(connector.open(host, port, connectTimeoutMs)) }
                    opened = Session(holder.get()!!)
                    true
                } catch (e: IOException) {
                    note("не вышло: ${e.javaClass.simpleName}: ${e.message}")
                    false
                } catch (e: kotlinx.coroutines.CancellationException) {
                    runCatching { holder.get()?.close() }
                    throw e
                }
            }
            val s = opened
            if (!ok || s == null) {
                // Сначала состояние, потом ошибка: когда наблюдатель видит ошибку, состояние уже DISCONNECTED (иначе мелькает «подключение» с ошибкой).
                val reason = if (lostEarlier) TcpError.CONNECTION_LOST else TcpError.CONNECT_FAILED
                _state.value = TcpState.DISCONNECTED
                _error.value = reason
                note("не удалось подключиться: $reason")
                return
            }
            if (wanted != key) { s.close(); return }
            session = s
            _error.value = null
            while (rx.tryReceive().isSuccess) { /* хвост прошлого сеанса */ }
            _state.value = TcpState.CONNECTED
            _connected.value = true
            note("подключено к $key")
            s.startReading()
            s.awaitClosed()
            _connected.value = false
            session = null
            if (wanted != key) return
            note("связь потеряна — переподключаюсь через ${policy.delayMs / 1000.0} с")
            lostEarlier = true
            // Пауза до первой попытки: нода, вероятно, перезагружается, а главное — клиент должен успеть увидеть connected = false
            // (мгновенный возврат в true склеился бы в StateFlow, и рукопожатие на новом соединении не началось бы).
            delay(policy.delayMs)
        }
    }

    // --- один TCP-сеанс ---

    private inner class Session(private val socket: Socket) {
        private val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
        private val writeLock = Mutex()
        private val out = socket.getOutputStream()

        init { runCatching { socket.keepAlive = true; socket.tcpNoDelay = true } }

        suspend fun awaitClosed() = closed.await()

        fun startReading() {
            scope.launch(Dispatchers.IO) {
                try {
                    val input = socket.getInputStream().buffered()
                    while (true) {
                        val frame = StreamFraming.readFrame(input) { n -> note("пропущено $n байт между кадрами (журнал ноды)") } ?: break
                        rx.trySend(frame)
                    }
                    note("нода закрыла соединение")
                } catch (e: IOException) {
                    if (!closed.isCompleted) note("ошибка чтения: ${e.javaClass.simpleName}")
                } finally {
                    close()
                }
            }
        }

        suspend fun write(bytes: ByteArray): Boolean {
            if (bytes.size > StreamFraming.MAX_PAYLOAD) { note("ToRadio ${bytes.size} Б больше ${StreamFraming.MAX_PAYLOAD} — не отправлено"); return false }
            val frame = StreamFraming.encode(bytes)
            return writeLock.withLock {
                try {
                    withContext(Dispatchers.IO) { out.write(frame); out.flush() }
                    true
                } catch (e: IOException) {
                    note("ошибка записи: ${e.javaClass.simpleName}")
                    close()
                    false
                }
            }
        }

        fun close() {
            runCatching { socket.close() }
            closed.complete(Unit)
        }
    }

    companion object {
        /** Порт TCP-сервера Meshtastic. */
        const val DEFAULT_PORT = 4403

        private const val SETTLE_MS = 300L
    }
}
