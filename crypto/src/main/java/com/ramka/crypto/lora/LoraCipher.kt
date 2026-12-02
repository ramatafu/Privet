package com.ramka.crypto.lora

import java.security.SecureRandom

/** Константы формата кадра LoRa (LORA_PROTOCOL.md §3): `[hdr 1][epoch 1][nonce 24][ciphertext][tag 16]`. */
object LoraFrame {
    const val VERSION = 1
    const val TYPE_SINGLE = 0
    const val TYPE_FRAGMENT = 1
    const val TYPE_ACK = 2
    const val TYPE_RESERVED = 3

    const val HEADER_SIZE = 2
    const val NONCE_SIZE = XChaCha20Poly1305.NONCE_SIZE
    const val TAG_SIZE = XChaCha20Poly1305.TAG_SIZE

    /** Накладные расходы кадра: 1 + 1 + 24 + 16 = 42 байта. */
    const val OVERHEAD = HEADER_SIZE + NONCE_SIZE + TAG_SIZE

    fun header(type: Int): Byte = ((VERSION shl 6) or (type shl 4)).toByte()
}

/** Результат успешной расшифровки кадра. */
class LoraOpened(val type: Int, val epoch: Int, val plaintext: ByteArray)

/**
 * Шифр кадров LoRa для одной пары собеседников. Аутентифицированное шифрование XChaCha20-Poly1305 со случайным nonce,
 * AAD = `hdr ‖ epoch` (заголовок защищён от подмены). Ключи направлений из [LoraKeys]; кадр, отправленный самим собой,
 * расшифровать нельзя (другой ключ приёма) — защита от отражения.
 *
 * Не потокобезопасен (внутри кэш ключей эпох): вызывающий код сериализует обращения к одному экземпляру.
 * Подлинность отправителя — только по успешной проверке тега (поле `from` в заголовке Meshtastic подделывается).
 *
 * @param secret 32-байтный секрет из QR (копируется; исходный массив вызывающий вправе обнулить)
 */
class LoraCipher(secret: ByteArray, role: LoraRole, private val random: SecureRandom = SecureRandom()) {

    private val sendBase: ByteArray
    private val receiveBase: ByteArray
    private val sendKeys = HashMap<Int, ByteArray>()
    private val receiveKeys = HashMap<Int, ByteArray>()

    init {
        val root = LoraKeys.deriveRootKey(secret)
        sendBase = LoraKeys.deriveDirectionKey(root, role.sendDirection)
        receiveBase = LoraKeys.deriveDirectionKey(root, role.receiveDirection)
        root.fill(0)
    }

    /** Собирает кадр: `[hdr][epoch][nonce][ciphertext][tag]`. [type] — 0..2 (3 зарезервирован), [epoch] — 0..255. */
    fun seal(type: Int, plaintext: ByteArray, epoch: Int = 0): ByteArray {
        require(type in LoraFrame.TYPE_SINGLE..LoraFrame.TYPE_ACK) { "Недопустимый тип кадра" }
        require(epoch in 0..LoraKeys.MAX_EPOCH) { "epoch должна быть в 0..255" }
        val prefix = byteArrayOf(LoraFrame.header(type), epoch.toByte())
        val key = sendKeys.getOrPut(epoch) { LoraKeys.epochKey(sendBase, epoch) }
        return prefix + XChaCha20Poly1305.sealWithRandomNonce(key, plaintext, prefix, random)
    }

    /**
     * Разбирает и расшифровывает кадр. null — кадр не наш: слишком короткий, чужая версия/тип/флаги, эпоха вне
     * [acceptedEpochs], либо тег не сошёлся (не тот ключ, подделка, повреждение при передаче).
     */
    fun open(frame: ByteArray, acceptedEpochs: IntRange = 0..0): LoraOpened? {
        if (frame.size < LoraFrame.OVERHEAD) return null
        val hdr = frame[0].toInt() and 0xFF
        if ((hdr ushr 6) != LoraFrame.VERSION) return null
        if ((hdr and 0x0F) != 0) return null // флаги пока не определены: незнакомые отвергаем
        val type = (hdr ushr 4) and 0x03
        if (type == LoraFrame.TYPE_RESERVED) return null
        val epoch = frame[1].toInt() and 0xFF
        if (epoch !in acceptedEpochs) return null
        val key = receiveKeys.getOrPut(epoch) { LoraKeys.epochKey(receiveBase, epoch) }
        val aad = frame.copyOfRange(0, LoraFrame.HEADER_SIZE)
        val plaintext = XChaCha20Poly1305.openWithNonce(key, frame.copyOfRange(LoraFrame.HEADER_SIZE, frame.size), aad)
            ?: return null
        return LoraOpened(type, epoch, plaintext)
    }

    /** Обнуляет ключевой материал в памяти. После вызова шифр использовать нельзя. */
    fun wipe() {
        sendBase.fill(0); receiveBase.fill(0)
        sendKeys.values.forEach { it.fill(0) }; receiveKeys.values.forEach { it.fill(0) }
        sendKeys.clear(); receiveKeys.clear()
    }
}
