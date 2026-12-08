package com.ramka.app.mesh

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.ramka.network.local.LanAddressPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import kotlin.coroutines.resume

/** Нода Meshtastic, найденная по mDNS: имя службы, IPv4-адрес и порт TCP-сервера. */
data class FoundTcpNode(val name: String, val host: String, val port: Int)

/**
 * Поиск ноды Meshtastic в Wi-Fi по mDNS (`_meshtastic._tcp`). Отдельный от [com.ramka.network.local.LanDiscoveryService] класс: тот ищет
 * только контакты Privet (`_privet._tcp`) и здесь не меняется.
 *
 * Поиск ограничен [SCAN_MS] (потом сам останавливается), на его время берётся MulticastLock. Найденные службы разрешаются по одной
 * (NsdManager не допускает параллельных разрешений); принимаются только IPv4-адреса из локальной сети ([LanAddressPolicy]).
 */
class MeshtasticMdnsDiscovery(context: Context, private val scope: CoroutineScope) {

    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as? NsdManager

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _found = MutableStateFlow<List<FoundTcpNode>>(emptyList())
    val found: StateFlow<List<FoundTcpNode>> = _found.asStateFlow()

    /** Понятная причина, если поиск не запустился; `null` — всё в порядке. */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 32)

    /** Ход поиска для журнала «Радио (dev)». */
    val events: SharedFlow<String> = _events

    private fun note(text: String) { _events.tryEmit("tcp: mDNS $text") }

    private var listener: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var queue: Channel<NsdServiceInfo>? = null
    private var worker: Job? = null
    private var stopper: Job? = null

    @Synchronized
    fun start() {
        val manager = nsd ?: run { _error.value = "Поиск по сети недоступен на этом устройстве"; return }
        if (listener != null) return
        _found.value = emptyList()
        _error.value = null
        acquireMulticast()
        val q = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        queue = q
        worker = scope.launch { for (info in q) resolve(manager, info) }
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { note("поиск запущен") }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                note("поиск не запустился, код $errorCode")
                _error.value = "Не удалось начать поиск (код $errorCode). Введите IP ноды вручную"
                stop()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { note("остановка поиска: код $errorCode") }
            override fun onDiscoveryStopped(serviceType: String) { note("поиск остановлен") }
            override fun onServiceFound(service: NsdServiceInfo) { q.trySend(service) }
            override fun onServiceLost(service: NsdServiceInfo) { _found.update { list -> list.filterNot { it.name == service.serviceName } } }
        }
        listener = l
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
            _scanning.value = true
            stopper = scope.launch { delay(SCAN_MS); stop() }
        } catch (e: Exception) {
            note("исключение при запуске: ${e.javaClass.simpleName}")
            _error.value = "Не удалось начать поиск. Введите IP ноды вручную"
            stop()
        }
    }

    @Synchronized
    fun stop() {
        stopper?.cancel(); stopper = null
        val l = listener
        listener = null
        if (l != null) runCatching { nsd?.stopServiceDiscovery(l) }
        queue?.close(); queue = null
        worker?.cancel(); worker = null
        releaseMulticast()
        _scanning.value = false
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(manager: NsdManager, service: NsdServiceInfo) {
        val info = withTimeoutOrNull(RESOLVE_MS) {
            suspendCancellableCoroutine<NsdServiceInfo?> { cont ->
                try {
                    manager.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { note("не разрешена «${info.serviceName}», код $errorCode"); if (cont.isActive) cont.resume(null) }
                        override fun onServiceResolved(info: NsdServiceInfo) { if (cont.isActive) cont.resume(info) }
                    })
                } catch (e: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        } ?: return
        val address = info.host as? Inet4Address ?: run { note("«${info.serviceName}»: нет IPv4-адреса — пропущена"); return }
        val host = address.hostAddress ?: return
        if (!LanAddressPolicy.allows(host)) { note("«${info.serviceName}»: адрес не из локальной сети — пропущена"); return }
        val node = FoundTcpNode(info.serviceName, host, info.port)
        note("найдена «${node.name}» ${node.host}:${node.port}")
        _found.update { list -> (list.filterNot { it.name == node.name || it.host == node.host } + node) }
    }

    private fun acquireMulticast() {
        if (multicast != null) return
        multicast = try {
            (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.createMulticastLock("privet_mesh_mdns")?.apply {
                setReferenceCounted(false); acquire()
            }
        } catch (e: Exception) { null }
    }

    private fun releaseMulticast() {
        runCatching { multicast?.takeIf { it.isHeld }?.release() }
        multicast = null
    }

    private companion object {
        const val SERVICE_TYPE = "_meshtastic._tcp."
        const val SCAN_MS = 20_000L
        const val RESOLVE_MS = 6_000L
    }
}
