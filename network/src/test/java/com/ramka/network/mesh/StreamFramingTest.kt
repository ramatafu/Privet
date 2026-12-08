package com.ramka.network.mesh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** Потоковое обрамление Meshtastic (TCP/serial): `0x94 0xC3 len_hi len_lo payload`. */
class StreamFramingTest {

    private fun read(bytes: ByteArray, skipped: (Int) -> Unit = {}) = StreamFraming.readFrame(ByteArrayInputStream(bytes), skipped)

    @Test fun `encode puts magic and big-endian length before payload`() {
        val frame = StreamFraming.encode(byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(0x94.toByte(), 0xC3.toByte(), 0, 3, 1, 2, 3), frame)
    }

    @Test fun `length above 255 uses both length bytes`() {
        val payload = ByteArray(300) { it.toByte() }
        val frame = StreamFraming.encode(payload)
        assertEquals(1, frame[2].toInt()); assertEquals(44, frame[3].toInt())
        assertArrayEquals(payload, read(frame))
    }

    @Test fun `real ToRadio vector survives a round trip`() {
        val vector = MeshtasticVectors.TO_WANT_CONFIG.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(vector, read(StreamFraming.encode(vector)))
    }

    @Test fun `empty payload is a valid frame`() {
        assertArrayEquals(ByteArray(0), read(StreamFraming.encode(ByteArray(0))))
    }

    @Test fun `node debug log text before a frame is skipped and counted`() {
        val log = "INFO  | 12:00:01 5 [Router] hello\r\n".toByteArray()
        var skipped = -1
        val frame = read(log + StreamFraming.encode(byteArrayOf(7, 7)), { skipped = it })
        assertArrayEquals(byteArrayOf(7, 7), frame)
        assertEquals(log.size, skipped)
    }

    @Test fun `repeated start byte still finds the header`() {
        val bytes = byteArrayOf(0x94.toByte()) + StreamFraming.encode(byteArrayOf(9))
        assertArrayEquals(byteArrayOf(9), read(bytes))
    }

    @Test fun `false header with absurd length is skipped`() {
        val fake = byteArrayOf(0x94.toByte(), 0xC3.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertArrayEquals(byteArrayOf(5), read(fake + StreamFraming.encode(byteArrayOf(5))))
    }

    @Test fun `two frames in a row are read one by one`() {
        val stream = ByteArrayInputStream(StreamFraming.encode(byteArrayOf(1)) + StreamFraming.encode(byteArrayOf(2, 2)))
        assertArrayEquals(byteArrayOf(1), StreamFraming.readFrame(stream))
        assertArrayEquals(byteArrayOf(2, 2), StreamFraming.readFrame(stream))
        assertNull(StreamFraming.readFrame(stream))
    }

    @Test fun `stream cut in the middle of a frame returns null`() {
        val full = StreamFraming.encode(ByteArray(10))
        assertNull(read(full.copyOf(7)))
        assertNull(read(full.copyOf(3)))
        assertNull(read(ByteArray(0)))
    }

    @Test fun `payload over the limit is refused on encode`() {
        val ok = runCatching { StreamFraming.encode(ByteArray(StreamFraming.MAX_PAYLOAD + 1)) }.isFailure
        assertTrue(ok)
        assertEquals(StreamFraming.MAX_PAYLOAD + 4, StreamFraming.encode(ByteArray(StreamFraming.MAX_PAYLOAD)).size)
    }
}
