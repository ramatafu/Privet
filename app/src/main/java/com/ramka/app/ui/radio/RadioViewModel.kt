package com.ramka.app.ui.radio

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ramka.app.lora.LoraPairingService
import com.ramka.app.lora.PairResult
import com.ramka.app.mesh.RadioMode
import com.ramka.app.mesh.SwitchableMeshLink
import com.ramka.domain.lora.RadioState
import com.ramka.domain.lora.RadioTransport
import com.ramka.network.mesh.MeshNode
import com.ramka.network.mesh.MeshtasticClient
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** dev-экран «Радио» (только debug): переключение транспорта, QR, «привет» симулированной ноде, список нод. */
@HiltViewModel
class RadioViewModel @Inject constructor(
    private val link: SwitchableMeshLink,
    private val client: MeshtasticClient,
    private val pairing: LoraPairingService,
    private val radioLog: com.ramka.app.lora.RadioLog,
    private val scanner: com.ramka.app.ble.BleScanner,
    private val lan: com.ramka.network.local.SecureLanChannel,
    private val keyManager: com.ramka.crypto.keys.KeyManager
) : ViewModel() {

    val mode: StateFlow<RadioMode> = link.mode
    val radioState: StateFlow<RadioState> = (client as RadioTransport).state
    val nodes: StateFlow<Map<String, MeshNode>> = client.nodes

    // --- LAN ---
    val lanServerState: StateFlow<com.ramka.network.local.LanServerState> = lan.serverState

    private val _lanAddress = MutableStateFlow(com.ramka.network.local.LanAddressUtil.getLocalIpv4Address())

    /** Наш адрес в локальной сети (Wi-Fi/Ethernet); `null`, если телефон не в локальной сети. */
    val lanAddress: StateFlow<String?> = _lanAddress.asStateFlow()

    private val _lanInviteText = MutableStateFlow<String?>(null)
    val lanInviteText: StateFlow<String?> = _lanInviteText.asStateFlow()

    /** QR LAN-приглашения: ключи этого телефона + адрес и порт сервера. Второй телефон сканирует его через «+» → «Добавить контакт (QR)». */
    fun showLanQr() {
        val host = com.ramka.network.local.LanAddressUtil.getLocalIpv4Address()
        _lanAddress.value = host
        if (host == null) { say("LAN: нет адреса в локальной сети — подключите Wi-Fi"); _lanInviteText.value = null; return }
        val identity = keyManager.getOrCreateIdentity()
        _lanInviteText.value = com.ramka.network.protocol.InviteCodec.createForSelf(identity.x25519Public, identity.ed25519Public, host, lan.listenPort)
        say("LAN: QR создан для $host:${lan.listenPort}")
    }

    // --- BLE ---
    val bleState: StateFlow<com.ramka.app.ble.BleState> = link.ble.state
    val bleScanning: StateFlow<Boolean> = scanner.scanning
    val bleNodes: StateFlow<List<com.ramka.app.ble.BleNode>> = scanner.nodes

    /** Текст последней ошибки BLE (подключение приоритетнее поиска) или `null`. */
    val bleMessage: StateFlow<String?> = kotlinx.coroutines.flow.combine(link.ble.error, scanner.error) { conn, scan -> (conn ?: scan)?.message }
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), null)

    /** Имя нашей ноды в mesh из рукопожатия клиента (NodeDB), если нода подключена и уже сообщила его. */
    val ownNodeName: StateFlow<String?> = kotlinx.coroutines.flow.combine(client.state, client.nodes) { s, n ->
        (s as? RadioState.Ready)?.let { n[it.ownNodeId]?.longName }
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), null)

    val bleDeviceName: StateFlow<String?> = link.ble.deviceName

    // --- Wi-Fi (TcpMeshLink): подключение — на отдельном экране «Подключить ноду (Wi-Fi)», здесь только состояние ---
    val tcpState: StateFlow<com.ramka.network.mesh.TcpState> = link.tcp.state
    val tcpTarget: StateFlow<String?> = link.tcp.target
    val tcpError: StateFlow<com.ramka.network.mesh.TcpError?> = link.tcp.error

    fun startScan() { say("ble: поиск нод Meshtastic"); scanner.start() }
    fun stopScan() = scanner.stop()
    fun connectBle(node: com.ramka.app.ble.BleNode) {
        scanner.stop()
        say("ble: подключаюсь к ${node.name ?: node.address}")
        link.ble.connect(node.address, node.name)
    }
    fun disconnectBle() = link.ble.disconnectUser()

    /** Ошибка, возникшая до обращения к BLE (например, отказ в разрешении): показывается так же, как остальные. */
    fun reportBleError(error: com.ramka.app.ble.BleError) = scanner.report(error)

    private val _inviteText = MutableStateFlow<String?>(null)
    val inviteText: StateFlow<String?> = _inviteText.asStateFlow()

    /** Общий журнал радио (живёт с приложением): события ноды, клиента и транспорта плюс действия на этом экране. */
    val log: StateFlow<List<String>> = radioLog.lines

    private fun say(line: String) = radioLog.add(line)

    fun clearLog() = radioLog.clear()

    fun selectMode(m: RadioMode) {
        link.setMode(m)
        if (m != RadioMode.BLE_MESH) scanner.stop()
        if (m != RadioMode.SIM_MESH) _inviteText.value = null
    }

    fun showQr() {
        val text = pairing.createInviteText(OWN_NAME)
        _inviteText.value = text
        say(if (text == null) "LoRa-QR: нода не подключена (выберите SimMeshLink, BleMeshLink или TcpMeshLink). QR для LAN — в режиме LAN" else "LoRa-QR создан")
    }

    fun onQrScanned(text: String) = viewModelScope.launch {
        when (val r = pairing.acceptInvite(text, OWN_NAME)) {
            is PairResult.Ok -> say("Контакт «${r.contact.alias}» создан; привет ${if (r.helloSent) "отправлен" else "НЕ отправлен (нода не подключена)"}")
            PairResult.Invalid -> say("Не LoRa-приглашение")
        }
    }

    fun sendHelloToSim() = viewModelScope.launch {
        when (val r = pairing.pairWithSim(OWN_NAME)) {
            is PairResult.Ok -> say("Привет симулированной ноде: контакт «${r.contact.alias}», ${if (r.helloSent) "отправлен" else "НЕ отправлен (нода не подключена)"}")
            PairResult.Invalid -> say("Не удалось создать пару с симулятором")
        }
    }

    fun simScansMyQr() {
        val text = _inviteText.value ?: run { say("Сначала «Показать QR»"); return }
        viewModelScope.launch {
            when (pairing.simScansAndWait(text)) {
                true -> say("Контакт создан (появился после «привет»)")
                false -> say("«Привет» отправлен, но контакт НЕ появился за 3 с — см. строки «sim:» и «LoRa:» выше")
                null -> say("QR не разобран")
            }
        }
    }

    private companion object { const val OWN_NAME = "Privet" }
}
