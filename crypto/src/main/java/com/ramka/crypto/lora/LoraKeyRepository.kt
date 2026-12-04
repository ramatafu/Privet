package com.ramka.crypto.lora

import com.ramka.crypto.keys.KeyValueStore
import java.security.SecureRandom

/** Приглашение, показанное этим устройством, но ещё не принятое собеседником ([id] — локальный идентификатор, в эфир не уходит). */
class PendingLoraInvite(val id: String, val secret: ByteArray)

/** Результат пробной расшифровки по ожидающим приглашениям: какое приглашение подошло и что внутри. */
class PendingMatch(val inviteId: String, val opened: LoraOpened)

/**
 * Секреты LoRa-пар. Хранятся только в [KeyValueStore] (в приложении это `SecureKeyStore`: EncryptedSharedPreferences с
 * мастер-ключом в Android Keystore); в Room и логах секретов нет.
 *
 * Жизненный цикл (односторонний скан QR, LORA_PROTOCOL.md §4):
 * 1. Инициатор: [createPendingInvite] → показывает QR (секрет + nodeId).
 * 2. Ответчик, отсканировав QR: [saveForContact] с ролью [LoraRole.RESPONDER] и отправляет первый «привет»-кадр.
 * 3. Инициатор получает кадр от неизвестной ноды: [openFromPending] перебирает ожидающие приглашения; при совпадении
 *    приложение создаёт контакт и вызывает [promotePending] — секрет переезжает к контакту с ролью INITIATOR.
 */
class LoraKeyRepository(
    private val store: KeyValueStore,
    private val random: SecureRandom = SecureRandom()
) {

    fun createPendingInvite(): PendingLoraInvite {
        val id = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val secret = LoraKeys.generateSecret(random)
        store.putBytes(PENDING_PREFIX + id, secret)
        writeIndex(pendingIds() + id)
        return PendingLoraInvite(id, secret)
    }

    fun pendingIds(): List<String> =
        store.getBytes(PENDING_INDEX)?.toString(Charsets.US_ASCII)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()

    fun discardPending(id: String) {
        store.remove(PENDING_PREFIX + id)
        writeIndex(pendingIds() - id)
    }

    /** Перебирает ожидающие приглашения как инициатор. null — ни одно не подошло (чужой или повреждённый кадр). */
    fun openFromPending(frame: ByteArray, acceptedEpochs: IntRange = 0..0): PendingMatch? {
        for (id in pendingIds()) {
            val secret = store.getBytes(PENDING_PREFIX + id)?.takeIf { it.size == LoraKeys.SECRET_SIZE } ?: continue
            val cipher = LoraCipher(secret, LoraRole.INITIATOR)
            secret.fill(0)
            val opened = cipher.open(frame, acceptedEpochs)
            cipher.wipe()
            if (opened != null) return PendingMatch(id, opened)
        }
        return null
    }

    /** Привязывает ожидающее приглашение к контакту (роль INITIATOR) и удаляет его из списка ожидающих. false — приглашения нет. */
    fun promotePending(inviteId: String, contactId: String): Boolean {
        val secret = store.getBytes(PENDING_PREFIX + inviteId)?.takeIf { it.size == LoraKeys.SECRET_SIZE } ?: return false
        saveForContact(contactId, LoraRole.INITIATOR, secret)
        secret.fill(0)
        discardPending(inviteId)
        return true
    }

    fun saveForContact(contactId: String, role: LoraRole, secret: ByteArray) {
        require(secret.size == LoraKeys.SECRET_SIZE) { "Секрет должен быть 32 байта" }
        val value = ByteArray(1 + LoraKeys.SECRET_SIZE)
        value[0] = if (role == LoraRole.INITIATOR) 0 else 1
        System.arraycopy(secret, 0, value, 1, LoraKeys.SECRET_SIZE)
        store.putBytes(CONTACT_PREFIX + contactId, value)
        value.fill(0)
    }

    /** Шифр для контакта или null, если LoRa-пары с ним нет. Вызывающий отвечает за [LoraCipher.wipe], когда шифр больше не нужен. */
    fun cipherFor(contactId: String): LoraCipher? {
        val value = store.getBytes(CONTACT_PREFIX + contactId)?.takeIf { it.size == 1 + LoraKeys.SECRET_SIZE } ?: return null
        val role = if (value[0].toInt() == 0) LoraRole.INITIATOR else LoraRole.RESPONDER
        val cipher = LoraCipher(value.copyOfRange(1, value.size), role)
        value.fill(0)
        return cipher
    }

    /**
     * Шифр СОБЕСЕДНИКА (обратная роль) для контакта. Только для dev-симулятора ([com.ramka.network.mesh.SimMeshLink]): он играет вторую
     * сторону пары и должен уметь открывать наши кадры и отвечать своими. В рабочем коде не используется. Вызывающий делает [LoraCipher.wipe].
     */
    fun counterpartCipherFor(contactId: String): LoraCipher? {
        val value = store.getBytes(CONTACT_PREFIX + contactId)?.takeIf { it.size == 1 + LoraKeys.SECRET_SIZE } ?: return null
        val ourRole = if (value[0].toInt() == 0) LoraRole.INITIATOR else LoraRole.RESPONDER
        val theirs = if (ourRole == LoraRole.INITIATOR) LoraRole.RESPONDER else LoraRole.INITIATOR
        val cipher = LoraCipher(value.copyOfRange(1, value.size), theirs)
        value.fill(0)
        return cipher
    }

    /** Идентификатор пары для ожидающего приглашения (см. [LoraKeys.deriveIdentity]); null — приглашения нет. */
    fun pendingIdentity(inviteId: String): ByteArray? {
        val secret = store.getBytes(PENDING_PREFIX + inviteId)?.takeIf { it.size == LoraKeys.SECRET_SIZE } ?: return null
        return LoraKeys.deriveIdentity(secret).also { secret.fill(0) }
    }

    /** Идентификатор пары для контакта; null — LoRa-пары нет. */
    fun contactIdentity(contactId: String): ByteArray? {
        val value = store.getBytes(CONTACT_PREFIX + contactId)?.takeIf { it.size == 1 + LoraKeys.SECRET_SIZE } ?: return null
        val secret = value.copyOfRange(1, value.size)
        value.fill(0)
        return LoraKeys.deriveIdentity(secret).also { secret.fill(0) }
    }

    fun hasPairing(contactId: String): Boolean =
        store.getBytes(CONTACT_PREFIX + contactId)?.let { it.size == 1 + LoraKeys.SECRET_SIZE } ?: false

    fun removeContact(contactId: String) {
        store.remove(CONTACT_PREFIX + contactId)
    }

    private fun writeIndex(ids: List<String>) {
        if (ids.isEmpty()) store.remove(PENDING_INDEX) else store.putBytes(PENDING_INDEX, ids.joinToString("\n").toByteArray(Charsets.US_ASCII))
    }

    private companion object {
        const val CONTACT_PREFIX = "lora_secret_"
        const val PENDING_PREFIX = "lora_pending_"
        const val PENDING_INDEX = "lora_pending_ids"
    }
}
