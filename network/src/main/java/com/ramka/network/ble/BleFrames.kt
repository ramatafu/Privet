package com.ramka.network.ble

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Разбиение сообщения на кадры GATT и обратная сборка. Заголовок кадра 3 байта: `[seq][index][total]`, дальше часть сообщения.
 * Нужен потому, что одна запись/уведомление GATT ограничены MTU, а сообщения (кадры рукопожатия, шифртекст) больше. Существующая
 * LoRa-фрагментация (`LoraEnvelope`) не трогается: её кадры привязаны к конвертам LoRa.
 */
object BleFrames {
    const val HEADER = 3
    /** Сообщений в сборке одновременно (защита памяти от мусора). */
    const val MAX_PENDING = 4
    const val MAX_CHUNKS = 255

    fun split(message: ByteArray, seq: Int, maxChunk: Int): List<ByteArray> {
        require(maxChunk > HEADER) { "кадр слишком мал" }
        val body = maxChunk - HEADER
        val total = maxOf(1, (message.size + body - 1) / body)
        require(total <= MAX_CHUNKS) { "сообщение слишком большое для BLE: ${message.size} Б" }
        return List(total) { i ->
            val from = i * body; val to = minOf(message.size, from + body)
            byteArrayOf(seq.toByte(), i.toByte(), total.toByte()) + message.copyOfRange(from, to)
        }
    }

    /** Сборщик: принимает кадры по порядку; [feed] возвращает целое сообщение, когда собраны все части. Неконсистентные кадры отбрасываются. */
    class Reassembler {
        private class Partial(val total: Int) { val parts = arrayOfNulls<ByteArray>(total); var have = 0 }
        private val pending = LinkedHashMap<Int, Partial>()

        fun feed(chunk: ByteArray): ByteArray? {
            if (chunk.size < HEADER) return null
            val seq = chunk[0].toInt() and 0xFF; val idx = chunk[1].toInt() and 0xFF; val total = chunk[2].toInt() and 0xFF
            if (total == 0 || idx >= total) return null
            var p = pending[seq]
            if (p != null && p.total != total) { pending.remove(seq); p = null } // новое сообщение с тем же seq
            if (p == null) {
                while (pending.size >= MAX_PENDING) pending.remove(pending.keys.first())
                p = Partial(total); pending[seq] = p
            }
            if (p.parts[idx] == null) { p.parts[idx] = chunk.copyOfRange(HEADER, chunk.size); p.have++ }
            if (p.have < p.total) return null
            pending.remove(seq)
            val size = p.parts.sumOf { it!!.size }
            val out = ByteArray(size); var o = 0
            for (part in p.parts) { part!!.copyInto(out, o); o += part.size }
            return out
        }
    }
}

/**
 * Тег в рекламе: 4 байта HMAC-SHA256 от статического ключа владельца и 5-минутного «ведра» времени. Знающий открытый ключ контакта
 * вычисляет тот же тег и узнаёт его устройство; посторонний видит случайные 4 байта, которые каждые 5 минут меняются — отследить телефон
 * по рекламе нельзя. Допуск ±1 ведро на расхождение часов.
 */
object BleTag {
    const val BUCKET_MS = 5 * 60_000L
    const val SIZE = 4

    fun bucket(nowMs: Long) = nowMs / BUCKET_MS

    fun compute(staticPublic: ByteArray, bucket: Long): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(staticPublic, "HmacSHA256"))
        mac.update("privet-ble-v1".toByteArray(Charsets.US_ASCII))
        mac.update(ByteArray(8) { i -> (bucket ushr (56 - 8 * i)).toByte() })
        return mac.doFinal().copyOf(SIZE)
    }

    fun matches(tag: ByteArray, staticPublic: ByteArray, nowMs: Long): Boolean {
        val b = bucket(nowMs)
        return (b - 1..b + 1).any { MessageDigest.isEqual(tag, compute(staticPublic, it)) }
    }

    /** «Privet-XXXX» — имя в рекламе и в списке неизвестных устройств; меняется вместе с тегом. */
    fun displayName(tag: ByteArray) = "Privet-" + tag.take(2).joinToString("") { "%02X".format(it) }
}
