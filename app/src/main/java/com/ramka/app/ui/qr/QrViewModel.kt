package com.ramka.app.ui.qr

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ramka.crypto.keys.KeyFingerprint
import com.ramka.crypto.keys.KeyManager
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.usecase.AddContactUseCase
import com.ramka.domain.usecase.Invite
import com.ramka.network.local.LanAddressUtil
import com.ramka.network.protocol.InviteCodec
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val LAN_PORT = com.ramka.network.local.LanDefaults.PORT
private const val LORA_OWN_NAME = "Privet"

@HiltViewModel
class QrViewModel @Inject constructor(
    private val keyManager: KeyManager,
    private val contactRepository: ContactRepository,
    private val loraPairing: com.ramka.app.lora.LoraPairingService
) : ViewModel() {

    private val addContactUseCase = AddContactUseCase(contactRepository)

    private val _myInviteText = MutableStateFlow<String?>(null)
    val myInviteText: StateFlow<String?> = _myInviteText.asStateFlow()

    private val _pendingVerification = MutableStateFlow<PendingVerification?>(null)
    val pendingVerification: StateFlow<PendingVerification?> = _pendingVerification.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _loraInviteText = MutableStateFlow<String?>(null)
    val loraInviteText: StateFlow<String?> = _loraInviteText.asStateFlow()

    private val _loraAdded = MutableStateFlow(false)
    val loraAdded: StateFlow<Boolean> = _loraAdded.asStateFlow()

    /** QR для LoRa-пары (nodeId своей ноды + секрет). Нужна подключённая нода: nodeId берётся из её состояния. */
    fun generateLoraInvite() {
        val text = loraPairing.createInviteText(LORA_OWN_NAME)
        if (text == null) _error.value = "LoRa-нода не подключена" else _loraInviteText.value = text
    }

    fun generateMyInvite() {
        val identity = keyManager.getOrCreateIdentity()
        val host = LanAddressUtil.getLocalIpv4Address()
        _myInviteText.value = InviteCodec.createForSelf(identity.x25519Public, identity.ed25519Public, host, LAN_PORT)
    }

    /** Вызывается сканером после успешного распознавания QR. */
    fun onQrScanned(qrText: String) {
        if (com.ramka.domain.lora.LoraInvite.decode(qrText) != null) { // LoRa-приглашение: контакт создаётся сразу, подлинность даёт секрет
            viewModelScope.launch {
                when (val r = loraPairing.acceptInvite(qrText, LORA_OWN_NAME)) {
                    is com.ramka.app.lora.PairResult.Ok -> _loraAdded.value = true
                    com.ramka.app.lora.PairResult.Invalid -> _error.value = "Не удалось распознать приглашение"
                }
            }
            return
        }
        val invite = runCatching { InviteCodec.parse(qrText) }.getOrNull()
        if (invite == null) {
            _error.value = "Не удалось распознать приглашение"
            return
        }
        if (invite.isExpired()) {
            _error.value = "Срок действия приглашения истёк"
            return
        }
        // Экран верификации ключа перед сохранением контакта — п. 8.4: показываем
        // отпечаток пары ключей, чтобы пользователь мог свериться "из рук в руки".
        val fingerprint = KeyFingerprint.compute(invite.publicKey, invite.signingPublicKey)
        _pendingVerification.value = PendingVerification(invite, fingerprint)
    }

    fun confirmAddContact(alias: String) {
        val invite = _pendingVerification.value?.invite ?: return
        viewModelScope.launch {
            addContactUseCase(invite, alias.ifBlank { "Новый контакт" })
            _pendingVerification.value = null
        }
    }

    fun cancelVerification() {
        _pendingVerification.value = null
    }

    fun consumeError() {
        _error.value = null
    }
}

data class PendingVerification(val invite: Invite, val fingerprint: String)
