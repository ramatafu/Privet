package com.ramka.domain.group

/**
 * Шифр группы: XChaCha20-Poly1305 с ключом группы (реализация — в `:crypto`, domain от крипто не зависит).
 * [seal] возвращает `nonce(24) ‖ шифртекст ‖ тег(16)` со случайным nonce; [open] — `null`, если тег не сошёлся (чужой ключ, подделка, не те AAD).
 */
interface GroupCipher {
    fun newKey(): ByteArray
    fun seal(key: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray
    fun open(key: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray?
}

/**
 * Ключи групп. Реализация — `SecureKeyStore` (мастер-ключ в Android Keystore), НЕ база данных. Ключ нужной эпохи; при смене состава
 * (будущая ротация) старые эпохи удаляются. Ожидающие приглашения ([putInvite]) тоже хранятся здесь: внутри них ключ.
 */
interface GroupKeyStore {
    fun putKey(groupId: String, epoch: Int, key: ByteArray)
    fun getKey(groupId: String, epoch: Int): ByteArray?
    fun removeKeys(groupId: String)
    fun putInvite(groupId: String, packet: ByteArray)
    fun getInvite(groupId: String): ByteArray?
    fun removeInvite(groupId: String)
}

/** Сборка и разбор шифрованных сообщений группы поверх [GroupCipher]. */
class GroupMessageCodec(private val cipher: GroupCipher) {

    /** `[kind][epoch][groupId][sealed]` — готовый бинарный пакет сообщения; [messageId] входит в AAD. */
    fun seal(groupId: String, epoch: Int, key: ByteArray, messageId: String, senderMemberId: String, text: String, sentAt: Long = 0L): ByteArray {
        val at = ByteArray(8) { i -> (sentAt ushr (56 - 8 * i)).toByte() }
        val plaintext = GroupWire.uuidBytes(senderMemberId) + at + text.toByteArray(Charsets.UTF_8)
        val sealed = cipher.seal(key, GroupWire.aad(epoch, groupId, messageId), plaintext)
        return GroupWire.encodeText(epoch, groupId, 0, 0, sealed)
    }

    /** [sentAt] — время отправки по часам автора (миллисекунды), только внутри шифртекста: нужно, чтобы запоздавшее сообщение встало на своё место. */
    class Opened(val senderMemberId: String, val sentAt: Long, val text: String)

    fun open(packet: GroupPacket.Text, key: ByteArray, messageId: String): Opened? {
        val plain = cipher.open(key, GroupWire.aad(packet.epoch, packet.groupId, messageId), packet.sealed) ?: return null
        if (plain.size < 24) return null
        var at = 0L
        for (i in 0 until 8) at = (at shl 8) or (plain[16 + i].toLong() and 0xFF)
        return Opened(GroupWire.uuidString(plain, 0), at, String(plain, 24, plain.size - 24, Charsets.UTF_8))
    }
}
