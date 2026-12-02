package com.ramka.domain.lora

import com.ramka.domain.model.AppMessage
import java.security.SecureRandom
import java.util.UUID

/** Тип кадра (биты 5-4 заголовка, совпадают с `LoraFrame.TYPE_*` в `:crypto`; равенство проверяет тест). */
object LoraFrameType {
    const val SINGLE = 0
    const val FRAGMENT = 1
    const val ACK = 2
}

/** Вид содержимого внутри шифртекста (первый байт). 2 (read-ack) зарезервирован: на LoRa по умолчанию не отправляется. */
object LoraKind {
    const val TEXT = 0
    const val DELIVERED_ACK = 1
    const val DELETE = 3
    /** Первый кадр ответчика после скана QR: `[kind][nodeId 4][имя UTF-8 ≤ 32]`. nodeId внутри шифртекста — достоверный (заголовок Meshtastic подделывается). */
    const val HELLO = 4
}

/** Готовый к шифрованию кадр: [type] идёт в заголовок, [inner] — открытый текст для AEAD. */
class InnerFrame(val type: Int, val inner: ByteArray)

sealed class LoraEncodeResult {
    class Ok(val frames: List<InnerFrame>) : LoraEncodeResult()

    /** Этот вид сообщения по LoRa не передаётся (файлы, голос, READ-ACK) или в нём нет валидного UUID. Повторять бессмысленно. */
    class Unsupported(val reason: String) : LoraEncodeResult()

    /** Текст длиннее лимита ([maxTextBytes] байт UTF-8). */
    class TooLong(val textBytes: Int, val maxTextBytes: Int) : LoraEncodeResult()
}

sealed class LoraDecoded {
    class Message(val message: AppMessage) : LoraDecoded()
    class Hello(val nodeId: String, val name: String) : LoraDecoded()
    class Fragment(val group: Int, val index: Int, val total: Int, val chunk: ByteArray) : LoraDecoded()
}

/**
 * Преобразование `AppMessage` ⇄ компактный вид LoRa (LORA_PROTOCOL.md §3). Главная экономия — UUID: 36 ASCII-символов
 * заменяются 16 байтами (−20 байт на сообщение) без потери (канонический UUID восстанавливается точно). Сам `AppMessage`
 * и его формат для других каналов не меняются.
 *
 * Внутренний вид:
 * - SINGLE: `[kind 1][messageId 16][текст UTF-8]` (TEXT) или `[kind 1][messageId 16]` (DELETE)
 * - ACK: `[kind 1][messageId 16]`
 * - FRAGMENT: `[kind 1][group 4][idx:4|total-1:4][данные]`; поток данных = `messageId 16 ‖ текст`, режется на куски
 */
class LoraEnvelope(
    private val limits: LoraLimits = LoraLimits(),
    private val groupIdSource: () -> Int = { SecureRandom().nextInt() }
) {

    /** [appMessageBytes] — закодированный `AppMessage` (то, что получает `TransportRepository.sendEncryptedPacket`). */
    fun encode(appMessageBytes: ByteArray): LoraEncodeResult {
        val message = AppMessage.decode(appMessageBytes) ?: return LoraEncodeResult.Unsupported("не удалось разобрать сообщение")
        return when (message) {
            is AppMessage.Text -> encodeText(message)
            is AppMessage.DeliveredAck -> {
                val id = uuidBytes(message.messageLocalId) ?: return badUuid()
                LoraEncodeResult.Ok(listOf(InnerFrame(LoraFrameType.ACK, byteArrayOf(LoraKind.DELIVERED_ACK.toByte()) + id)))
            }
            is AppMessage.DeleteMessage -> {
                val id = uuidBytes(message.messageId) ?: return badUuid()
                LoraEncodeResult.Ok(listOf(InnerFrame(LoraFrameType.SINGLE, byteArrayOf(LoraKind.DELETE.toByte()) + id)))
            }
            is AppMessage.ReadAck -> LoraEncodeResult.Unsupported("READ-ACK по LoRa отключён")
            is AppMessage.FileMeta, is AppMessage.FileChunk -> LoraEncodeResult.Unsupported("файлы по LoRa не передаются")
        }
    }

    /** «Привет» с собственным nodeId и именем (имя обрезается до 32 байт по границе символа). */
    fun encodeHello(ownNodeId: String, name: String): InnerFrame {
        val id = MeshNodeId.parse(ownNodeId) ?: throw IllegalArgumentException("Некорректный nodeId")
        var nameBytes = name.toByteArray(Charsets.UTF_8)
        if (nameBytes.size > MAX_HELLO_NAME_BYTES) {
            var end = MAX_HELLO_NAME_BYTES
            while (end > 0 && (nameBytes[end].toInt() and 0xC0) == 0x80) end-- // не резать посреди символа
            nameBytes = nameBytes.copyOfRange(0, end)
        }
        return InnerFrame(LoraFrameType.SINGLE, byteArrayOf(LoraKind.HELLO.toByte()) + intBytes(id) + nameBytes)
    }

    private fun encodeText(message: AppMessage.Text): LoraEncodeResult {
        val id = uuidBytes(message.messageId) ?: return badUuid()
        val text = message.text.toByteArray(Charsets.UTF_8)
        if (text.size > limits.maxTextBytes) return LoraEncodeResult.TooLong(text.size, limits.maxTextBytes)
        if (text.size <= limits.singleTextCapacity) {
            return LoraEncodeResult.Ok(listOf(InnerFrame(LoraFrameType.SINGLE, byteArrayOf(LoraKind.TEXT.toByte()) + id + text)))
        }
        val stream = id + text
        val chunk = limits.fragmentChunkCapacity
        val total = (stream.size + chunk - 1) / chunk
        // total ≥ 2 здесь гарантировано (одиночный вариант не влез), total ≤ maxFragments гарантирует проверка maxTextBytes.
        val group = groupIdSource()
        val frames = (0 until total).map { i ->
            val part = stream.copyOfRange(i * chunk, minOf(stream.size, (i + 1) * chunk))
            InnerFrame(
                LoraFrameType.FRAGMENT,
                byteArrayOf(LoraKind.TEXT.toByte()) + intBytes(group) + byteArrayOf(((i shl 4) or (total - 1)).toByte()) + part
            )
        }
        return LoraEncodeResult.Ok(frames)
    }

    /** Разбирает расшифрованный кадр. null — незнакомый или повреждённый (отбрасывается). */
    fun decode(type: Int, inner: ByteArray): LoraDecoded? {
        if (inner.isEmpty()) return null
        val kind = inner[0].toInt() and 0xFF
        when (type) {
            LoraFrameType.SINGLE -> {
                if (kind == LoraKind.HELLO) {
                    if (inner.size < 5 || inner.size > 5 + MAX_HELLO_NAME_BYTES) return null
                    return LoraDecoded.Hello(MeshNodeId.format(readInt(inner, 1)), String(inner, 5, inner.size - 5, Charsets.UTF_8))
                }
                if (inner.size < LoraLimits.SINGLE_HEADER_BYTES) return null
                val id = uuidString(inner, 1)
                return when (kind) {
                    LoraKind.TEXT -> LoraDecoded.Message(AppMessage.Text(id, String(inner, LoraLimits.SINGLE_HEADER_BYTES, inner.size - LoraLimits.SINGLE_HEADER_BYTES, Charsets.UTF_8)))
                    LoraKind.DELETE -> if (inner.size == LoraLimits.SINGLE_HEADER_BYTES) LoraDecoded.Message(AppMessage.DeleteMessage(id)) else null
                    else -> null
                }
            }
            LoraFrameType.ACK -> {
                if (kind != LoraKind.DELIVERED_ACK || inner.size != LoraLimits.SINGLE_HEADER_BYTES) return null
                return LoraDecoded.Message(AppMessage.DeliveredAck(uuidString(inner, 1)))
            }
            LoraFrameType.FRAGMENT -> {
                if (kind != LoraKind.TEXT || inner.size <= LoraLimits.FRAGMENT_HEADER_BYTES) return null
                val group = readInt(inner, 1)
                val idxTotal = inner[5].toInt() and 0xFF
                val index = idxTotal ushr 4
                val total = (idxTotal and 0x0F) + 1
                if (total < 2 || index >= total) return null
                return LoraDecoded.Fragment(group, index, total, inner.copyOfRange(LoraLimits.FRAGMENT_HEADER_BYTES, inner.size))
            }
            else -> return null
        }
    }

    /** Собирает сообщение из полного потока фрагментов (`messageId 16 ‖ текст`). null — поток короче идентификатора. */
    fun assemble(stream: ByteArray): AppMessage? {
        if (stream.size < LoraLimits.MESSAGE_ID_BYTES) return null
        return AppMessage.Text(uuidString(stream, 0), String(stream, LoraLimits.MESSAGE_ID_BYTES, stream.size - LoraLimits.MESSAGE_ID_BYTES, Charsets.UTF_8))
    }

    private fun badUuid() = LoraEncodeResult.Unsupported("идентификатор сообщения не UUID")

    private companion object {
        const val MAX_HELLO_NAME_BYTES = 32

        /** Канонический (строчный) UUID в 16 байт; иначе null: в обратную сторону другое написание не восстановилось бы точно. */
        fun uuidBytes(text: String): ByteArray? {
            val uuid = try { UUID.fromString(text) } catch (e: IllegalArgumentException) { return null }
            if (uuid.toString() != text) return null
            return ByteArray(16).also { out ->
                for (i in 0 until 8) out[i] = (uuid.mostSignificantBits ushr (56 - 8 * i)).toByte()
                for (i in 0 until 8) out[8 + i] = (uuid.leastSignificantBits ushr (56 - 8 * i)).toByte()
            }
        }

        fun uuidString(b: ByteArray, offset: Int): String {
            var msb = 0L; var lsb = 0L
            for (i in 0 until 8) msb = (msb shl 8) or (b[offset + i].toLong() and 0xFF)
            for (i in 0 until 8) lsb = (lsb shl 8) or (b[offset + 8 + i].toLong() and 0xFF)
            return UUID(msb, lsb).toString()
        }

        fun intBytes(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun readInt(b: ByteArray, o: Int) =
            ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    }
}
