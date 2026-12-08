package com.ramka.app.ui.radio

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ramka.app.lora.RadioLog
import com.ramka.app.mesh.FoundTcpNode
import com.ramka.app.mesh.MeshtasticMdnsDiscovery
import com.ramka.app.mesh.RadioMode
import com.ramka.app.mesh.SwitchableMeshLink
import com.ramka.domain.lora.RadioState
import com.ramka.network.mesh.MeshtasticClient
import com.ramka.network.mesh.TcpMeshLink
import com.ramka.network.mesh.TcpState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Статус подключения к ноде по Wi-Fi для экрана: отключено / подключение / подключено (+ имя ноды после рукопожатия). */
sealed class WifiNodeStatus {
    object Disconnected : WifiNodeStatus()
    /** Сокет устанавливается или уже открыт, но нода ещё не закончила выгрузку конфигурации (рукопожатие). */
    object Connecting : WifiNodeStatus()
    /** Рукопожатие завершено; [name] — имя ноды в mesh (`null`, если нода его ещё не сообщила), [nodeId] вида `!f6f96698`. */
    class Connected(val nodeId: String, val name: String?) : WifiNodeStatus()
}

/** Экран «Подключить ноду (Wi-Fi)» (debug): IP/пароль, поиск по mDNS, статус и имя ноды. */
@HiltViewModel
class TcpNodeViewModel @Inject constructor(
    private val link: SwitchableMeshLink,
    client: MeshtasticClient,
    private val discovery: MeshtasticMdnsDiscovery,
    private val radioLog: RadioLog
) : ViewModel() {

    private val tcp: TcpMeshLink = link.tcp

    /** Подключение показывается как «подключено» только после рукопожатия клиента: сам открытый TCP-порт ещё не значит, что там Meshtastic. */
    val status: StateFlow<WifiNodeStatus> = combine(link.mode, tcp.state, client.state, client.nodes) { mode, tcpState, radio, nodes ->
        when {
            mode != RadioMode.TCP_MESH || tcpState == TcpState.DISCONNECTED -> WifiNodeStatus.Disconnected
            radio is RadioState.Ready -> WifiNodeStatus.Connected(radio.ownNodeId, nodes[radio.ownNodeId]?.longName)
            else -> WifiNodeStatus.Connecting
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WifiNodeStatus.Disconnected)

    /** Ошибка последнего подключения или поиска (понятным текстом) или `null`; подключение приоритетнее поиска. */
    val errorText: StateFlow<String?> = combine(tcp.error, discovery.error) { conn, scan -> conn?.message ?: scan }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Адрес, к которому идёт или шло подключение (`host:port`). */
    val target: StateFlow<String?> = tcp.target

    val scanning: StateFlow<Boolean> = discovery.scanning
    val found: StateFlow<List<FoundTcpNode>> = discovery.found

    // События mDNS-поиска попадают в общий журнал «Радио (dev)» (поиск запускается только с этого экрана).
    init { viewModelScope.launch { discovery.events.collect { radioLog.add(it) } } }

    fun startScan() { radioLog.add("tcp: поиск ноды по mDNS"); discovery.start() }
    fun stopScan() = discovery.stop()

    /**
     * Включает режим [RadioMode.TCP_MESH] и подключается к ноде. [ip] — литерал локального IP; пароль [password] в журнал не пишется
     * и не сохраняется (Meshtastic по TCP его не проверяет, см. [TcpMeshLink]).
     */
    fun connect(ip: String, password: String) {
        discovery.stop()
        link.setMode(RadioMode.TCP_MESH)
        tcp.connect(ip.trim(), TcpMeshLink.DEFAULT_PORT, password.ifEmpty { null })
    }

    fun connectFound(node: FoundTcpNode, password: String) {
        discovery.stop()
        link.setMode(RadioMode.TCP_MESH)
        tcp.connect(node.host, node.port, password.ifEmpty { null })
    }

    fun disconnect() = tcp.disconnectUser()

    override fun onCleared() { discovery.stop() }
}
