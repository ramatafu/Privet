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
import kotlinx.coroutines.launch
import javax.inject.Inject

/** dev-экран «Радио» (только debug): переключение транспорта, QR, «привет» симулированной ноде, список нод. */
@HiltViewModel
class RadioViewModel @Inject constructor(
    private val link: SwitchableMeshLink,
    private val client: MeshtasticClient,
    private val pairing: LoraPairingService
) : ViewModel() {

    val mode: StateFlow<RadioMode> = link.mode
    val radioState: StateFlow<RadioState> = (client as RadioTransport).state
    val nodes: StateFlow<Map<String, MeshNode>> = client.nodes

    private val _inviteText = MutableStateFlow<String?>(null)
    val inviteText: StateFlow<String?> = _inviteText.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    init {
        // События «ноды»: принятые пакеты, эхо и причины, по которым эха нет. Живут, пока открыт экран; текст без содержимого сообщений.
        viewModelScope.launch { link.sim.events.collect { say(it) } }
        viewModelScope.launch { pairing.diagnostics.collect { say(it) } }
        viewModelScope.launch {
            radioState.collect { s ->
                say(
                    when (s) {
                        RadioState.Disconnected -> "радио: не подключено"
                        RadioState.Connecting -> "радио: подключение…"
                        is RadioState.Ready -> "радио: готово ${s.ownNodeId}"
                    }
                )
            }
        }
    }

    private fun say(line: String) { _log.value = (_log.value + line).takeLast(40) }

    fun selectMode(m: RadioMode) {
        if (!link.setMode(m)) say("Режим ${m.name} пока недоступен (BLE — этап L5)") else say("Транспорт: ${m.name}")
        if (m != RadioMode.SIM_MESH) _inviteText.value = null
    }

    fun showQr() {
        val text = pairing.createInviteText(OWN_NAME)
        _inviteText.value = text
        say(if (text == null) "Нода не подключена: выберите SimMeshLink" else "QR создан")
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
