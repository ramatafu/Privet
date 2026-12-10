package com.ramka.app.ble.direct

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import com.ramka.network.ble.BlePipe
import com.ramka.network.ble.BleRadio
import com.ramka.network.ble.BleSighting
import com.ramka.network.ble.PrivetBle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Android-реализация [BleRadio]: GATT-сервер (приём записей в RX, уведомления в TX), реклама, сканирование и GATT-клиент.
 * Вся логика протокола — в `:network` (`DirectBleLink`, тестируется на моке); здесь только платформенный слой.
 *
 * Что в рекламе: UUID сервиса Privet (пакет рекламы) и 4-байтный тег в manufacturer data ответа на сканирование (company id 0xFFFF — «для тестов»,
 * зарезервирован BT SIG; выделенного идентификатора у проекта нет). Имя адаптера НЕ рекламируется (не раскрываем «Телефон Ивана»): «Privet-XXXX» каждый
 * сканер вычисляет из тега сам.
 *
 * Не проверено на устройствах: GATT у разных производителей ведёт себя по-разному (задержки MTU, кэш служб, лимиты записи).
 */
@SuppressLint("MissingPermission") // разрешения проверяет unavailableReason() до любого вызова; приложение запрашивает их заранее
class AndroidBleRadio(context: Context) : BleRadio {
    private val app = context.applicationContext
    private val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter get() = manager?.adapter

    private val serviceUuid = UUID.fromString(PrivetBle.SERVICE_UUID)
    private val rxUuid = UUID.fromString(PrivetBle.RX_UUID)
    private val txUuid = UUID.fromString(PrivetBle.TX_UUID)
    private val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    override fun unavailableReason(): String? {
        if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return "Это устройство не поддерживает Bluetooth LE"
        val a = adapter ?: return "Bluetooth недоступен"
        if (!a.isEnabled) return "Включите Bluetooth"
        if (!DirectBlePermissions.hasAll(app)) return "Нужны разрешения Bluetooth"
        return null
    }

    // ---------- сервер: реклама и входящие подключения ----------

    private val incomingQueue = Channel<BlePipe>(Channel.UNLIMITED)
    override val incomingConnections: Flow<BlePipe> = incomingQueue.receiveAsFlow()

    private var server: BluetoothGattServer? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null
    private val serverPipes = ConcurrentHashMap<String, ServerPipe>()
    private val mtus = ConcurrentHashMap<String, Int>()
    private var advertiseCallback: AdvertiseCallback? = null

    override fun startAdvertising(tag: ByteArray, name: String): Boolean {
        if (unavailableReason() != null) return false
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return false
        if (!ensureServer()) return false
        advertiseCallback?.let { runCatching { advertiser.stopAdvertising(it) } }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true).setTimeout(0).build()
        val data = AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false).addServiceUuid(ParcelUuid(serviceUuid)).build()
        val scanResponse = AdvertiseData.Builder().setIncludeDeviceName(false).addManufacturerData(COMPANY_ID, tag).build()
        val cb = object : AdvertiseCallback() {}
        advertiseCallback = cb
        advertiser.startAdvertising(settings, data, scanResponse, cb)
        return true
    }

    override fun stopAdvertising() {
        advertiseCallback?.let { cb -> runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(cb) } }
        advertiseCallback = null
        serverPipes.values.toList().forEach { it.close() }
        serverPipes.clear()
        runCatching { server?.close() }
        server = null; txCharacteristic = null
    }

    private fun ensureServer(): Boolean {
        if (server != null) return true
        val s = manager?.openGattServer(app, serverCallback) ?: return false
        val rx = BluetoothGattCharacteristic(rxUuid, BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE, BluetoothGattCharacteristic.PERMISSION_WRITE)
        val tx = BluetoothGattCharacteristic(txUuid, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        tx.addDescriptor(BluetoothGattDescriptor(cccdUuid, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        val svc = BluetoothGattService(serviceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(rx); svc.addCharacteristic(tx)
        if (!s.addService(svc)) { runCatching { s.close() }; return false }
        server = s; txCharacteristic = tx
        return true
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) { serverPipes.remove(device.address)?.remoteClosed(); mtus.remove(device.address) }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) { mtus[device.address] = mtu }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            val subscribe = descriptor.uuid == cccdUuid && descriptor.characteristic.uuid == txUuid && value != null && value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            if (subscribe && !serverPipes.containsKey(device.address)) {
                val pipe = ServerPipe(device)
                serverPipes[device.address] = pipe
                incomingQueue.trySend(pipe)
            }
            if (responseNeeded) server?.sendResponse(device, requestId, android.bluetooth.BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            if (characteristic.uuid == rxUuid && value != null) serverPipes[device.address]?.rx?.trySend(value.copyOf())
            if (responseNeeded) server?.sendResponse(device, requestId, android.bluetooth.BluetoothGatt.GATT_SUCCESS, offset, null)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            serverPipes[device.address]?.notified?.complete(status == android.bluetooth.BluetoothGatt.GATT_SUCCESS)
        }
    }

    /** Подключённый к нам клиент: записи его кадров приходят в [rx], свои кадры отправляем уведомлениями TX. */
    private inner class ServerPipe(private val device: BluetoothDevice) : BlePipe {
        val rx = Channel<ByteArray>(Channel.UNLIMITED)
        @Volatile var notified: CompletableDeferred<Boolean>? = null
        private val sendLock = Mutex()
        @Volatile private var open = true
        override val remoteId: String get() = device.address
        override val maxChunk: Int get() = minOf(PrivetBle.TARGET_CHUNK, (mtus[device.address] ?: DEFAULT_MTU) - PrivetBle.ATT_OVERHEAD)
        override val incoming: Flow<ByteArray> = rx.receiveAsFlow()
        override val isOpen: Boolean get() = open

        override suspend fun send(chunk: ByteArray): Boolean = sendLock.withLock {
            if (!open) return@withLock false
            val srv = server; val tx = txCharacteristic
            if (srv == null || tx == null) return@withLock false
            val done = CompletableDeferred<Boolean>().also { notified = it }
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                srv.notifyCharacteristicChanged(device, tx, false, chunk) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                legacyNotify(srv, device, tx, chunk)
            }
            if (!started) { notified = null; return@withLock false }
            val ok = withTimeoutOrNull(SEND_TIMEOUT_MS) { done.await() } == true
            if (!ok) close()
            ok
        }

        fun remoteClosed() { open = false; rx.close() }

        override fun close() {
            if (!open) return
            open = false; rx.close()
            serverPipes.remove(device.address)
            runCatching { server?.cancelConnection(device) }
        }
    }

    // ---------- сканирование ----------

    override fun scan(): Flow<BleSighting> = callbackFlow {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null || unavailableReason() != null) { close(); return@callbackFlow }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val tag = result.scanRecord?.getManufacturerSpecificData(COMPANY_ID) ?: return
                if (tag.size == TAG_SIZE) trySend(BleSighting(result.device.address, tag.copyOf(), result.rssi))
            }
            override fun onScanFailed(errorCode: Int) { close() }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceUuid)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
        scanner.startScan(listOf(filter), settings, callback)
        awaitClose { runCatching { scanner.stopScan(callback) } }
    }

    // ---------- клиент ----------

    override suspend fun connect(deviceId: String): BlePipe? {
        if (unavailableReason() != null) return null
        val device = try { adapter?.getRemoteDevice(deviceId) } catch (e: IllegalArgumentException) { null } ?: return null
        val ready = CompletableDeferred<ClientPipe?>()
        val cb = ClientCallback(deviceId, ready)
        val gatt = device.connectGatt(app, false, cb, BluetoothDevice.TRANSPORT_LE)
        cb.gatt = gatt
        val pipe = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { ready.await() }
        if (pipe == null) { runCatching { gatt?.disconnect(); gatt?.close() } }
        return pipe
    }

    private inner class ClientCallback(private val id: String, private val ready: CompletableDeferred<ClientPipe?>) : BluetoothGattCallback() {
        @Volatile var gatt: BluetoothGatt? = null
        @Volatile private var mtu = DEFAULT_MTU
        private var pipe: ClientPipe? = null

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            gatt = g
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (!g.requestMtu(REQUESTED_MTU)) g.discoverServices()
            } else {
                // обрыв (до или после готовности): закрываем и сообщаем наверх
                pipe?.remoteClosed(); ready.complete(null)
                runCatching { g.close() }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(serviceUuid)
            val rx = service?.getCharacteristic(rxUuid); val tx = service?.getCharacteristic(txUuid)
            val cccd = tx?.getDescriptor(cccdUuid)
            if (status != BluetoothGatt.GATT_SUCCESS || rx == null || tx == null || cccd == null) { ready.complete(null); runCatching { g.disconnect() }; return }
            pipe = ClientPipe(id, g, rx, minOf(PrivetBle.TARGET_CHUNK, mtu - PrivetBle.ATT_OVERHEAD))
            g.setCharacteristicNotification(tx, true)
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                legacyEnableNotifications(g, cccd)
            }
            if (!ok) { ready.complete(null); runCatching { g.disconnect() } }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) ready.complete(pipe) else { ready.complete(null); runCatching { g.disconnect() } }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            pipe?.written?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        // API 33+: значение приходит параметром
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == txUuid) pipe?.rx?.trySend(value.copyOf())
        }

        // до API 33
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && characteristic.uuid == txUuid) characteristic.value?.let { pipe?.rx?.trySend(it.copyOf()) }
        }
    }

    private inner class ClientPipe(override val remoteId: String, private val gatt: BluetoothGatt, private val rxChar: BluetoothGattCharacteristic, override val maxChunk: Int) : BlePipe {
        val rx = Channel<ByteArray>(Channel.UNLIMITED)
        @Volatile var written: CompletableDeferred<Boolean>? = null
        private val sendLock = Mutex()
        @Volatile private var open = true
        override val incoming: Flow<ByteArray> = rx.receiveAsFlow()
        override val isOpen: Boolean get() = open

        override suspend fun send(chunk: ByteArray): Boolean = sendLock.withLock {
            if (!open) return@withLock false
            val done = CompletableDeferred<Boolean>().also { written = it }
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(rxChar, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                legacyWrite(gatt, rxChar, chunk)
            }
            if (!started) { written = null; return@withLock false }
            val ok = withTimeoutOrNull(SEND_TIMEOUT_MS) { done.await() } == true
            if (!ok) close()
            ok
        }

        fun remoteClosed() { open = false; rx.close() }

        override fun close() {
            if (!open) return
            open = false; rx.close()
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    // API до 33: значение хранится в самой характеристике/дескрипторе (setValue/value устарели с 33, но это единственный способ там)
    @Suppress("DEPRECATION")
    private fun legacyNotify(srv: BluetoothGattServer, device: BluetoothDevice, tx: BluetoothGattCharacteristic, chunk: ByteArray): Boolean {
        tx.value = chunk
        return srv.notifyCharacteristicChanged(device, tx, false)
    }

    @Suppress("DEPRECATION")
    private fun legacyEnableNotifications(g: BluetoothGatt, cccd: BluetoothGattDescriptor): Boolean {
        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return g.writeDescriptor(cccd)
    }

    @Suppress("DEPRECATION")
    private fun legacyWrite(g: BluetoothGatt, rx: BluetoothGattCharacteristic, chunk: ByteArray): Boolean {
        rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        rx.value = chunk
        return g.writeCharacteristic(rx)
    }

    private companion object {
        /** 0xFFFF — «для тестов» по реестру BT SIG; тег Privet кладётся сюда (см. описание класса). */
        const val COMPANY_ID = 0xFFFF
        const val TAG_SIZE = 4
        const val DEFAULT_MTU = 23
        const val REQUESTED_MTU = 247
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val SEND_TIMEOUT_MS = 5_000L
    }
}
