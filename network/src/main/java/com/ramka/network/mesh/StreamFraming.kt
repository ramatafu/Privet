package com.ramka.network.mesh

import java.io.IOException
import java.io.InputStream

/**
 * Потоковое обрамление Meshtastic для TCP (порт 4403) и serial: `0x94 0xC3 <длина старшим байтом> <длина младшим> <protobuf>`.
 * Внутри кадра — то же сообщение `ToRadio`/`FromRadio`, что и в BLE-характеристиках. Между кадрами нода может выводить обычный
 * текст отладочного журнала: всё, что не похоже на заголовок кадра, пропускается.
 */
object StreamFraming {
    const val START1 = 0x94
    const val START2 = 0xC3

    /** Максимальный размер protobuf-сообщения в кадре (как в прошивке). */
    const val MAX_PAYLOAD = 512

    fun encode(payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "кадр больше $MAX_PAYLOAD байт" }
        val out = ByteArray(4 + payload.size)
        out[0] = START1.toByte()
        out[1] = START2.toByte()
        out[2] = (payload.size shr 8).toByte()
        out[3] = (payload.size and 0xFF).toByte()
        payload.copyInto(out, 4)
        return out
    }

    /**
     * Читает следующий кадр: пропускает мусор до `0x94 0xC3`, затем длину и тело. Кадр с длиной больше [MAX_PAYLOAD] считается ложным
     * заголовком (случайные байты журнала) и пропускается. Возвращает `null`, когда поток закончился (соединение закрыто собеседником);
     * ошибка сокета — [IOException]. Блокирует вызывающий поток. [onSkipped] получает число пропущенных байт перед найденным кадром.
     */
    @Throws(IOException::class)
    fun readFrame(input: InputStream, onSkipped: (Int) -> Unit = {}): ByteArray? {
        var skipped = 0
        var b = input.read()
        while (true) {
            if (b < 0) return null
            if (b != START1) { skipped++; b = input.read(); continue }
            b = input.read()
            if (b < 0) return null
            if (b == START1) { skipped++; continue } // 0x94 0x94 0xC3: заголовок начинается со второго байта
            if (b != START2) { skipped += 2; b = input.read(); continue }
            val hi = input.read(); if (hi < 0) return null
            val lo = input.read(); if (lo < 0) return null
            val len = (hi shl 8) or lo
            if (len > MAX_PAYLOAD) { skipped += 4; b = input.read(); continue }
            val body = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = input.read(body, off, len - off)
                if (n < 0) return null
                off += n
            }
            if (skipped > 0) onSkipped(skipped)
            return body
        }
    }
}
