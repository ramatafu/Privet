package com.ramka.domain.lora

import java.util.Base64

/**
 * Содержимое QR-приглашения LoRa (LORA_PROTOCOL.md §4): имя, `nodeId` ноды и 256-битный секрет. QR — СЕКРЕТ: тот, кто его снял,
 * может читать и писать от имени пары, поэтому показывать его нужно только при личной встрече.
 *
 * Текст QR: `PRIVET1:` + base64url без дополнения от `[версия 1][nodeId 4][секрет 32][имя UTF-8 ≤ 32]`.
 * Секрет не попадает в [toString].
 */
class LoraInvite(val nodeId: String, val secret: ByteArray, val name: String) {

    init {
        require(MeshNodeId.isValid(nodeId)) { "Некорректный nodeId" }
        require(secret.size == SECRET_BYTES) { "Секрет должен быть 32 байта" }
        require(name.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) { "Имя длиннее $MAX_NAME_BYTES байт" }
    }

    fun encode(): String {
        val id = MeshNodeId.parse(nodeId)!!
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val raw = ByteArray(1 + 4 + SECRET_BYTES + nameBytes.size)
        raw[0] = VERSION.toByte()
        for (i in 0 until 4) raw[1 + i] = (id ushr (24 - 8 * i)).toByte()
        System.arraycopy(secret, 0, raw, 5, SECRET_BYTES)
        System.arraycopy(nameBytes, 0, raw, 5 + SECRET_BYTES, nameBytes.size)
        val text = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        raw.fill(0)
        return text
    }

    override fun toString(): String = "LoraInvite(nodeId=$nodeId, name=$name, secret=***)"

    companion object {
        const val PREFIX = "PRIVET1:"
        const val VERSION = 1
        const val SECRET_BYTES = 32
        const val MAX_NAME_BYTES = 32

        /** null — не приглашение Privet LoRa, повреждено или другой версии. */
        fun decode(text: String): LoraInvite? {
            val trimmed = text.trim()
            if (!trimmed.startsWith(PREFIX)) return null
            val raw = try {
                Base64.getUrlDecoder().decode(trimmed.substring(PREFIX.length))
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (raw.size < 5 + SECRET_BYTES || raw.size > 5 + SECRET_BYTES + MAX_NAME_BYTES) return null
            if ((raw[0].toInt() and 0xFF) != VERSION) return null
            var id = 0
            for (i in 0 until 4) id = (id shl 8) or (raw[1 + i].toInt() and 0xFF)
            val name = String(raw, 5 + SECRET_BYTES, raw.size - 5 - SECRET_BYTES, Charsets.UTF_8)
            val secret = raw.copyOfRange(5, 5 + SECRET_BYTES)
            raw.fill(0)
            return LoraInvite(MeshNodeId.format(id), secret, name)
        }
    }
}
