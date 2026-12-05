package com.ramka.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import com.ramka.network.mesh.MeshLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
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
import kotlinx.coroutines.withTimeoutOrNull

/** Состояние BLE-соединения для интерфейса. */
enum class BleState { DISCONNECTED, CONNECTING, CONNECTED }

/**
 * [MeshLink] поверх BLE GATT Meshtastic (этап L5).
 *
 * Последовательность подключения: сопряжение (bond) системой — PIN вводится в системном окне (обычному приложению ввод PIN недоступен) →
 * `connectGatt` → MTU 512 → обнаружение сервисов → подписка на FromNum. Дальше `connected = true`, и [com.ramka.network.mesh.MeshtasticClient]
 * сам начинает рукопожатие `want_config_id`. Чтение: по уведомлению FromNum (и после каждой записи) FromRadio читается до пустого ответа.
 * Запись: одно сообщение `ToRadio` = одна запись (не дробится). Любая операция GATT выполняется строго по очереди.
 *
 * Неожиданный разрыв → переподключение по [policy] (3 попытки через 5 с); если не вышло — ошибка [BleError.CONNECTION_LOST].
 */
class BleMeshLink(
    context: Context,
    private val scope: CoroutineScope,
    private val policy: ReconnectPolicy = ReconnectPolicy()
) : MeshLink {

    private val app = context.applicationContext

    private val _state = MutableStateFlow(BleState.DISCONNECTED)
    val state: StateFlow<BleState> = _state.asStateFlow()

    private val _error = MutableStateFlow<BleError?>(null)
    val error: StateFlow<BleError?> = _error.asStateFlow()

    /** Имя ноды, к которой подключаемся (BLE-имя из поиска). Имя в mesh приходит позже через handshake клиента. */
    private val _deviceName = MutableStateFlow<String?>(null)
    val deviceName: StateFlow<String?> = _deviceName.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** Ход подключения для журнала (без содержимого сообщений). */
    val events: SharedFlow<String> = _events

    private fun note(text: String) { _events.tryEmit("ble: $text") }

    private val _connected = MutableStateFlow(false)
    override val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val rx = Channel<ByteArray>(Channel.UNLIMITED)
    override val fromRadio: Flow<ByteArray> = flow { emitAll(rx.receiveAsFlow()) }

    @Volatile private var supervisor: Job? = null
    @Volatile private var session: GattSession? = null
    @Volatile private var wantedAddress: String? = null

    /** Подключиться к ноде [address] (из [BleScanner]); сопряжение и переподключение — внутри. */
    fun connect(address: String, name: String? = null) {
        supervisor?.cancel()
        session?.close()
        wantedAddress = address
        _deviceName.value = name
        _error.value = null
        supervisor = scope.launch { supervise(address) }
    }

    /** Отключение по просьбе пользователя: без переподключения. */
    fun disconnectUser() {
        wantedAddress = null
        supervisor?.cancel(); supervisor = null
        session?.close(); session = null
        _connected.value = false
        _state.value = BleState.DISCONNECTED
        note("отключено пользователем")
    }

    /** Клиент просит разорвать (нода не ответила на рукопожатие): рвём GATT, супервизор переподключится по политике. */
    override suspend fun disconnect() { session?.close() }

    override suspend fun write(toRadio: ByteArray): Boolean {
        val s = session ?: return false
        if (!_connected.value) return false
        val ok = s.write(toRadio)
        if (ok) s.requestDrain() // ответ ноды на запись читаем сразу, не дожидаясь уведомления
        return ok
    }

    // --- супервизор: подключение и переподключение ---

    private suspend fun supervise(address: String) {
        var lostEarlier = false
        while (wantedAddress == address) {
            _state.value = BleState.CONNECTING
            var failure: BleError? = null
            var opened: GattSession? = null
            val ok = policy.run(
                onAttempt = { n -> note("подключение, попытка $n из ${policy.maxAttempts}") },
                giveUp = { failure?.needsUserAction == true }
            ) {
                val s = GattSession(address)
                val result = s.open()
                if (result == null) { opened = s; true } else { failure = result; s.close(); false }
            }
            val s = opened
            if (!ok || s == null) {
                _error.value = if (lostEarlier && failure?.needsUserAction != true) BleError.CONNECTION_LOST else (failure ?: BleError.CONNECT_FAILED)
                _state.value = BleState.DISCONNECTED
                note("не удалось подключиться: ${_error.value}")
                return
            }
            session = s
            lostEarlier = false
            _error.value = null
            while (rx.tryReceive().isSuccess) { /* хвост прошлого сеанса */ }
            _state.value = BleState.CONNECTED
            _connected.value = true
            note("подключено")
            s.awaitClosed()
            _connected.value = false
            session = null
            if (wantedAddress != address) return
            note("связь потеряна — переподключаюсь")
            lostEarlier = true
        }
    }

    // --- один GATT-сеанс ---

    private inner class GattSession(private val address: String) {
        private var gatt: BluetoothGatt? = null
        private var toRadioChar: BluetoothGattCharacteristic? = null
        private var fromRadioChar: BluetoothGattCharacteristic? = null
        private val opLock = Mutex()
        @Volatile private var pending: CompletableDeferred<Int>? = null
        @Volatile private var readPending: CompletableDeferred<ByteArray?>? = null
        private val connectedSignal = CompletableDeferred<Int>()
        private val closedSignal = CompletableDeferred<Unit>()
        private val drainTrigger = Channel<Unit>(Channel.CONFLATED)
        @Volatile private var lastGattStatus = 0

        suspend fun awaitClosed() = closedSignal.await()

        fun requestDrain() { drainTrigger.trySend(Unit) }

        /** Возвращает `null` при успехе или причину неудачи. */
        @SuppressLint("MissingPermission")
        suspend fun open(): BleError? {
            if (!BlePermissions.hasAll(app)) return BleError.PERMISSION
            val adapter = BlePermissions.adapter(app) ?: return BleError.UNSUPPORTED
            if (!adapter.isEnabled) return BleError.BLUETOOTH_OFF
            val device = try { adapter.getRemoteDevice(address) } catch (e: IllegalArgumentException) { return BleError.CONNECT_FAILED }
            try {
                if (device.bondState != BluetoothDevice.BOND_BONDED) {
                    note("нужно сопряжение: введите PIN с экрана ноды в системном окне")
                    if (!bond(device)) return BleError.PAIRING_FAILED
                }
                val g = device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE)
                gatt = g
                val status = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connectedSignal.await() } ?: return BleError.CONNECT_FAILED
                if (status != 0) return mapStatus(lastGattStatus)
                note("GATT подключён, запрашиваю MTU ${MeshtasticBle.MTU}")
                op { g.requestMtu(MeshtasticBle.MTU) } // результат не критичен: нода соберёт и длинную запись
                val disc = op { g.discoverServices() }
                if (disc != 0) return mapStatus(if (disc > 0) disc else lastGattStatus)
                val service = g.getService(MeshtasticBle.SERVICE) ?: return BleError.NOT_MESHTASTIC
                toRadioChar = service.getCharacteristic(MeshtasticBle.TO_RADIO)
                fromRadioChar = service.getCharacteristic(MeshtasticBle.FROM_RADIO)
                val fromNum = service.getCharacteristic(MeshtasticBle.FROM_NUM)
                if (toRadioChar == null || fromRadioChar == null || fromNum == null) return BleError.NOT_MESHTASTIC
                val cccd = fromNum.getDescriptor(MeshtasticBle.CCCD) ?: return BleError.NOT_MESHTASTIC
                if (!g.setCharacteristicNotification(fromNum, true)) return BleError.CONNECT_FAILED
                val dw = op { writeDescriptor(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
                if (dw != 0) return mapStatus(if (dw > 0) dw else lastGattStatus)
                note("подписка на FromNum включена")
                scope.launch { for (t in drainTrigger) drain() }
                requestDrain()
                return null
            } catch (e: SecurityException) {
                return BleError.PERMISSION
            }
        }

        fun close() {
            try { gatt?.disconnect() } catch (e: Exception) { }
            try { gatt?.close() } catch (e: Exception) { }
            gatt = null
            drainTrigger.close()
            pending?.complete(-1)
            readPending?.complete(null)
            connectedSignal.complete(-1)
            closedSignal.complete(Unit)
        }

        suspend fun write(bytes: ByteArray): Boolean {
            val g = gatt ?: return false
            val ch = toRadioChar ?: return false
            return try { op { writeCharacteristic(g, ch, bytes) } == 0 } catch (e: SecurityException) { false }
        }

        private suspend fun drain() {
            while (true) {
                val bytes = read() ?: return
                if (bytes.isEmpty()) return
                rx.trySend(bytes)
            }
        }

        @SuppressLint("MissingPermission")
        private suspend fun read(): ByteArray? {
            val g = gatt ?: return null
            val ch = fromRadioChar ?: return null
            return opLock.withLock {
                val d = CompletableDeferred<ByteArray?>()
                readPending = d
                val started = try { g.readCharacteristic(ch) } catch (e: SecurityException) { false }
                val value = if (!started) null else withTimeoutOrNull(OP_TIMEOUT_MS) { d.await() }
                readPending = null
                value
            }
        }

        /** Одна операция GATT с ожиданием колбэка. Статус: 0 — успех, >0 — код GATT, -1 — не запущена/разрыв, -2 — таймаут. */
        @SuppressLint("MissingPermission")
        private suspend fun op(start: () -> Boolean): Int = opLock.withLock {
            val d = CompletableDeferred<Int>()
            pending = d
            val started = try { start() } catch (e: SecurityException) { false }
            val status = if (!started) -1 else withTimeoutOrNull(OP_TIMEOUT_MS) { d.await() } ?: -2
            pending = null
            status
        }

        @SuppressLint("MissingPermission")
        private fun writeCharacteristic(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray): Boolean =
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(ch, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
            } else {
                @Suppress("DEPRECATION")
                run {
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ch.value = value
                    g.writeCharacteristic(ch)
                }
            }

        @SuppressLint("MissingPermission")
        private fun writeDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean =
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(d, value) == 0
            } else {
                @Suppress("DEPRECATION")
                run {
                    d.value = value
                    g.writeDescriptor(d)
                }
            }

        /** Системное сопряжение: `createBond()` → окно PIN → [BluetoothDevice.BOND_BONDED] или отказ (неверный PIN / отмена). */
        @SuppressLint("MissingPermission")
        private suspend fun bond(device: BluetoothDevice): Boolean {
            val result = CompletableDeferred<Boolean>()
            val receiver = object : BroadcastReceiver() {
                private var wasBonding = false
                override fun onReceive(c: Context, intent: Intent) {
                    val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    if (dev?.address != device.address) return
                    when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                        BluetoothDevice.BOND_BONDING -> wasBonding = true
                        BluetoothDevice.BOND_BONDED -> result.complete(true)
                        BluetoothDevice.BOND_NONE -> if (wasBonding) result.complete(false)
                    }
                }
            }
            ContextCompat.registerReceiver(app, receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
            try {
                if (!device.createBond()) return false
                return withTimeoutOrNull(BOND_TIMEOUT_MS) { result.await() } ?: false
            } finally {
                try { app.unregisterReceiver(receiver) } catch (e: IllegalArgumentException) { }
            }
        }

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                lastGattStatus = status
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    connectedSignal.complete(0)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    note("GATT: разрыв (status=$status)")
                    connectedSignal.complete(if (status == 0) -1 else status)
                    close()
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { pending?.complete(status) }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { pending?.complete(status) }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { lastGattStatus = status; pending?.complete(status) }
            override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) { lastGattStatus = status; pending?.complete(status) }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                readPending?.complete(if (status == BluetoothGatt.GATT_SUCCESS) ch.value ?: ByteArray(0) else null)
            }

            override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                readPending?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                if (ch.uuid == MeshtasticBle.FROM_NUM) requestDrain()
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
                if (ch.uuid == MeshtasticBle.FROM_NUM) requestDrain()
            }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val OP_TIMEOUT_MS = 10_000L
        const val BOND_TIMEOUT_MS = 90_000L // человек вводит PIN в системном окне

        /** Статусы 5 (недостаточно прав) и 15 (нужно шифрование) — нода требует сопряжения/верный PIN. */
        fun mapStatus(status: Int): BleError = when (status) {
            5, 15 -> BleError.PAIRING_FAILED // если PIN верный, а ошибка осталась — удалите старое сопряжение с нодой в настройках Bluetooth
            else -> BleError.CONNECT_FAILED
        }
    }
}
