package com.ramka.app.lora

import com.ramka.crypto.lora.LoraKeyRepository
import com.ramka.crypto.lora.LoraKeys
import com.ramka.crypto.lora.LoraRole
import com.ramka.data.repository.MeshtasticTransportRepository
import com.ramka.domain.lora.LoraContactDirectory
import com.ramka.domain.lora.LoraInvite
import com.ramka.domain.lora.RadioState
import com.ramka.domain.lora.RadioTransport
import com.ramka.domain.model.Contact
import com.ramka.network.mesh.SimMeshLink

sealed class PairResult {
    /** Контакт создан; [helloSent] — ушёл ли «привет» (нужна подключённая нода). */
    class Ok(val contact: Contact, val helloSent: Boolean) : PairResult()
    object Invalid : PairResult()
}

/** Показ и приём LoRa-приглашений (LORA_PROTOCOL.md §4): QR → контакт → «привет». */
class LoraPairingService(
    private val keys: LoraKeyRepository,
    private val directory: LoraContactDirectory,
    private val transport: MeshtasticTransportRepository,
    private val radio: RadioTransport,
    private val sim: SimMeshLink
) {
    /** Текст для QR своей пары (nodeId своей ноды + новый секрет); `null`, если нода не подключена и nodeId неизвестен. */
    fun createInviteText(ownName: String): String? {
        val ready = radio.state.value as? RadioState.Ready ?: return null
        val pending = keys.createPendingInvite()
        return try {
            LoraInvite(ready.ownNodeId, pending.secret, fitName(ownName)).encode()
        } finally {
            pending.secret.fill(0)
        }
    }

    /** Приём отсканированного QR: контакт с общим секретом (роль RESPONDER) и первый «привет». */
    suspend fun acceptInvite(text: String, ownName: String): PairResult {
        val invite = LoraInvite.decode(text) ?: return PairResult.Invalid
        val identity = LoraKeys.deriveIdentity(invite.secret)
        try {
            val contact = directory.createContactFromHello(invite.name, invite.nodeId, identity)
            keys.saveForContact(contact.localId, LoraRole.RESPONDER, invite.secret)
            // dev: симулятор выступает тем, кто показал QR (INITIATOR), чтобы чат с этим контактом работал без железа
            sim.registerPairing(invite.nodeId, invite.secret, LoraRole.INITIATOR)
            return PairResult.Ok(contact, transport.sendHello(contact, ownName))
        } finally {
            identity.fill(0)
            invite.secret.fill(0)
        }
    }

    /** dev: пара с симулированной нодой за одно нажатие (как если бы мы отсканировали её QR) и «привет» ей. */
    suspend fun pairWithSim(ownName: String): PairResult {
        val peer = sim.peers.firstOrNull() ?: return PairResult.Invalid
        val secret = LoraKeys.generateSecret()
        return try {
            acceptInvite(LoraInvite(peer.nodeId, secret, fitName(peer.longName)).encode(), ownName)
        } finally {
            secret.fill(0)
        }
    }

    /** Ход обработки LoRa-кадров транспортом — для журнала dev-экрана. */
    val diagnostics get() = transport.diagnostics

    /**
     * То же, что [simScans], но ждёт результата: `true`, если после «привета» в списке появился новый контакт (до [timeoutMs]),
     * `false` — «привет» ушёл, а контакта нет; `null` — QR не разобран.
     */
    suspend fun simScansAndWait(inviteText: String, timeoutMs: Long = 3_000): Boolean? {
        val before = directory.contacts().size
        if (!simScans(inviteText)) return null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (directory.contacts().size > before) return true
            kotlinx.coroutines.delay(100)
        }
        return false
    }

    /** dev: симулированная нода «сканирует» QR, показанный [createInviteText], и шлёт «привет» (полный путь инициатора). */
    fun simScans(inviteText: String): Boolean {
        val invite = LoraInvite.decode(inviteText) ?: return false
        return try {
            sim.simScansInvite(invite.secret, sim.peers.firstOrNull()?.longName ?: "sim")
            true
        } finally {
            invite.secret.fill(0)
        }
    }

    private fun fitName(name: String): String {
        var n = name.trim().ifEmpty { "Privet" }
        while (n.toByteArray(Charsets.UTF_8).size > MAX_NAME) n = n.dropLast(1)
        return n
    }

    private companion object { const val MAX_NAME = 32 }
}
