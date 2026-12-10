package com.ramka.app.ui.radio

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ramka.app.lora.RadioLog
import com.ramka.app.mesh.RadioMode
import com.ramka.app.mesh.SwitchableMeshLink
import com.ramka.domain.model.Contact
import com.ramka.domain.repository.ContactRepository
import com.ramka.network.ble.BleError
import com.ramka.network.ble.BlePeerInfo
import com.ramka.network.ble.DirectBleLink
import com.ramka.network.ble.NearbyDevice
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Статус экрана «Подключить телефон (BLE)»: выключено / сканирование / подключение / подключено — [names]. */
sealed class BlePhoneStatus {
    object Off : BlePhoneStatus()
    object Idle : BlePhoneStatus()
    object Scanning : BlePhoneStatus()
    object Connecting : BlePhoneStatus()
    class Connected(val names: List<String>) : BlePhoneStatus()
}

@HiltViewModel
class BlePhoneViewModel @Inject constructor(
    private val mode: SwitchableMeshLink,
    private val link: DirectBleLink,
    contactRepository: ContactRepository,
    private val radioLog: RadioLog
) : ViewModel() {

    val contacts: StateFlow<List<Contact>> = contactRepository.observeContacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val nearby: StateFlow<List<NearbyDevice>> = link.nearby
    val peers: StateFlow<List<BlePeerInfo>> = link.peers
    val error: StateFlow<BleError?> = link.error

    /** Имя собеседника по статическому ключу — у вас в контактах. */
    fun nameOf(peer: BlePeerInfo, contacts: List<Contact>): String =
        contacts.firstOrNull { it.publicKey.contentEquals(peer.staticPublic) }?.alias ?: "контакт"

    val status: StateFlow<BlePhoneStatus> = combine(link.enabled, link.scanning, link.connecting, link.peers, contacts) { enabled, scanning, connecting, peers, cs ->
        when {
            !enabled -> BlePhoneStatus.Off
            connecting -> BlePhoneStatus.Connecting
            peers.isNotEmpty() -> BlePhoneStatus.Connected(peers.map { p -> cs.firstOrNull { it.publicKey.contentEquals(p.staticPublic) }?.alias ?: "контакт" })
            scanning -> BlePhoneStatus.Scanning
            else -> BlePhoneStatus.Idle
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BlePhoneStatus.Off)

    // События прямого BLE попадают в общий журнал «Радио (dev)» (пока открыт этот экран и пока идёт работа).
    init { viewModelScope.launch { link.events.collect { radioLog.add(it) } } }

    /** Включить режим «телефон по Bluetooth»: реклама и приём подключений (разрешения запрашивает экран до вызова). */
    fun enable() { mode.setMode(RadioMode.DIRECT_BLE) }
    /** Выключить прямой BLE: возврат в режим LAN (радио выключено). */
    fun disable() { mode.setMode(RadioMode.LAN) }
    /** Повторить включение (например, после того как включили Bluetooth). */
    fun retryStart() { link.start() }

    fun scan() { link.startScan() }
    fun connect(deviceId: String) { viewModelScope.launch { link.connect(deviceId) } }
    fun disconnect(peer: BlePeerInfo) { link.disconnect(peer.staticPublic) }
    fun disconnectAll() { link.disconnect(null) }
}
