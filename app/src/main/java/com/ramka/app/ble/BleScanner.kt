package com.ramka.app.ble

import android.annotation.SuppressLint
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Найденная нода: [address] — MAC для подключения, [name] — BLE-имя (может отсутствовать), [rssi] — уровень сигнала, дБм. */
data class BleNode(val address: String, val name: String?, val rssi: Int)

/**
 * Поиск нод Meshtastic рядом: показывает только устройства, рекламирующие сервис Meshtastic ([MeshtasticBle.SERVICE]).
 * Останавливается через [graceAfterFirstMs] после первой находки (успеть найти соседние ноды) или по таймауту [timeoutMs].
 */
class BleScanner(private val context: Context, private val scope: CoroutineScope) {

    private val _nodes = MutableStateFlow<List<BleNode>>(emptyList())

    /** Найденные ноды, сильнейший сигнал первым. */
    val nodes: StateFlow<List<BleNode>> = _nodes.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _error = MutableStateFlow<BleError?>(null)
    val error: StateFlow<BleError?> = _error.asStateFlow()

    private var callback: ScanCallback? = null
    private var timeoutJob: Job? = null
    private var graceJob: Job? = null

    @SuppressLint("MissingPermission") // наличие разрешений проверяется выше; SecurityException ловится
    fun start(timeoutMs: Long = DEFAULT_TIMEOUT_MS, graceAfterFirstMs: Long = DEFAULT_GRACE_MS) {
        finish(reportEmpty = false)
        _nodes.value = emptyList()
        _error.value = null

        val adapter = BlePermissions.adapter(context)
        if (adapter == null || !context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_BLUETOOTH_LE)) {
            _error.value = BleError.UNSUPPORTED; return
        }
        if (!BlePermissions.hasAll(context)) { _error.value = BleError.PERMISSION; return }
        if (!adapter.isEnabled) { _error.value = BleError.BLUETOOTH_OFF; return }
        val scanner = adapter.bluetoothLeScanner ?: run { _error.value = BleError.BLUETOOTH_OFF; return }

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = onResult(result, graceAfterFirstMs)
            override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach { onResult(it, graceAfterFirstMs) }
            override fun onScanFailed(errorCode: Int) {
                _error.value = BleError.SCAN_FAILED
                finish(reportEmpty = false)
            }
        }
        callback = cb
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(MeshtasticBle.SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(filters, settings, cb)
        } catch (e: SecurityException) {
            callback = null
            _error.value = BleError.PERMISSION
            return
        }
        _scanning.value = true
        timeoutJob = scope.launch { delay(timeoutMs); finish(reportEmpty = true) }
    }

    /** Ошибка, найденная вызывающим до запуска поиска (разрешение не выдано). */
    fun report(error: BleError) { _error.value = error }

    /** Остановка пользователем: «ничего не найдено» не сообщается. */
    fun stop() = finish(reportEmpty = false)

    @SuppressLint("MissingPermission")
    private fun onResult(result: ScanResult, graceAfterFirstMs: Long) {
        val name = result.scanRecord?.deviceName ?: try { result.device.name } catch (e: SecurityException) { null }
        val node = BleNode(result.device.address, name, result.rssi)
        val wasEmpty = _nodes.value.isEmpty()
        _nodes.update { list -> (list.filterNot { it.address == node.address } + node).sortedByDescending { it.rssi } }
        if (wasEmpty && graceJob == null) graceJob = scope.launch { delay(graceAfterFirstMs); finish(reportEmpty = false) }
    }

    @SuppressLint("MissingPermission")
    private fun finish(reportEmpty: Boolean) {
        timeoutJob?.cancel(); timeoutJob = null
        graceJob?.cancel(); graceJob = null
        val cb = callback
        callback = null
        if (cb != null) {
            try {
                BlePermissions.adapter(context)?.bluetoothLeScanner?.stopScan(cb)
            } catch (e: Exception) { /* адаптер выключили или нет разрешения — сканирование и так остановлено */ }
        }
        _scanning.value = false
        if (reportEmpty && _nodes.value.isEmpty() && _error.value == null) _error.value = BleError.NO_NODES
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 12_000L
        const val DEFAULT_GRACE_MS = 4_000L
    }
}
