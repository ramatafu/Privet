package com.ramka.crypto.lora

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.SecureRandom

class LoraCipherTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val secret = ByteArray(32) { (100 + it).toByte() }

    private fun pair() = LoraCipher(secret, LoraRole.INITIATOR) to LoraCipher(secret, LoraRole.RESPONDER)

    /** SecureRandom с заданным результатом: нужен, чтобы сравнить кадр с независимым эталоном. */
    private class FixedRandom(private val bytes: ByteArray) : SecureRandom() {
        override fun nextBytes(out: ByteArray) { System.arraycopy(bytes, 0, out, 0, out.size) }
    }

    @Test
    fun `frame matches independent libsodium reference`() {
        val cipher = LoraCipher(secret, LoraRole.INITIATOR, FixedRandom(hex("c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf")))
        val frame = cipher.seal(LoraFrame.TYPE_SINGLE, "privet test".toByteArray())
        assertArrayEquals(hex("4000c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedffd70e74b3eaaf7a71dc8e69dae399a468667ecba8fa8ac8cab8011"), frame)
    }

    @Test
    fun `initiator to responder and back`() {
        val (a, b) = pair()
        val text = "Привет, это Privet по LoRa".toByteArray()
        val opened = b.open(a.seal(LoraFrame.TYPE_SINGLE, text))
        assertNotNull(opened)
        assertEquals(LoraFrame.TYPE_SINGLE, opened!!.type)
        assertEquals(0, opened.epoch)
        assertArrayEquals(text, opened.plaintext)
        val back = a.open(b.seal(LoraFrame.TYPE_ACK, byteArrayOf(1, 2, 3)))
        assertEquals(LoraFrame.TYPE_ACK, back!!.type)
        assertArrayEquals(byteArrayOf(1, 2, 3), back.plaintext)
    }

    @Test
    fun `frame size is plaintext plus 42 bytes`() {
        val (a, _) = pair()
        for (n in listOf(0, 1, 17, 100, 191)) {
            assertEquals(n + 42, a.seal(LoraFrame.TYPE_SINGLE, ByteArray(n)).size)
        }
        assertEquals(42, LoraFrame.OVERHEAD)
    }

    @Test
    fun `own frame cannot be opened - reflection protection`() {
        val (a, b) = pair()
        assertNull(a.open(a.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1))))
        assertNull(b.open(b.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1))))
    }

    @Test
    fun `other secret cannot open`() {
        val (a, _) = pair()
        val stranger = LoraCipher(ByteArray(32) { 7 }, LoraRole.RESPONDER)
        assertNull(stranger.open(a.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1))))
    }

    @Test
    fun `any flipped byte in the frame is rejected`() {
        val (a, b) = pair()
        val frame = a.seal(LoraFrame.TYPE_SINGLE, "hello".toByteArray())
        for (i in frame.indices) {
            val bad = frame.copyOf(); bad[i] = (bad[i].toInt() xor 0x01).toByte()
            assertNull("байт $i", b.open(bad))
        }
    }

    @Test
    fun `type and epoch in header are authenticated`() {
        val (a, b) = pair()
        val frame = a.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(5))
        val asFragment = frame.copyOf(); asFragment[0] = LoraFrame.header(LoraFrame.TYPE_FRAGMENT)
        assertNull(b.open(asFragment))
        val epoch1 = frame.copyOf(); epoch1[1] = 1
        assertNull(b.open(epoch1, acceptedEpochs = 0..1))
    }

    @Test
    fun `truncated and garbage frames return null`() {
        val (a, b) = pair()
        val frame = a.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1, 2, 3))
        assertNull(b.open(byteArrayOf()))
        assertNull(b.open(frame.copyOf(41)))
        assertNull(b.open(frame.copyOf(frame.size - 1)))
        assertNull(b.open(ByteArray(100) { 0x55 }))
    }

    @Test
    fun `unknown version, reserved type and flags are rejected`() {
        val (_, b) = pair()
        val base = ByteArray(60)
        base[0] = ((2 shl 6) or (0 shl 4)).toByte()
        assertNull(b.open(base))
        base[0] = ((1 shl 6) or (3 shl 4)).toByte()
        assertNull(b.open(base))
        base[0] = ((1 shl 6) or 0x01).toByte()
        assertNull(b.open(base))
    }

    @Test
    fun `epochs work and are checked against accepted range`() {
        val (a, b) = pair()
        val frame = a.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(9), epoch = 2)
        assertNull("по умолчанию принимается только эпоха 0", b.open(frame))
        val opened = b.open(frame, acceptedEpochs = 0..3)
        assertEquals(2, opened!!.epoch)
        assertArrayEquals(byteArrayOf(9), opened.plaintext)
    }

    @Test
    fun `same plaintext gives different frames`() {
        val (a, _) = pair()
        val x = a.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1, 2, 3))
        val y = a.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1, 2, 3))
        assertFalse(x.contentEquals(y))
    }

    @Test
    fun `caller may wipe the secret after construction`() {
        val s = ByteArray(32) { (100 + it).toByte() }
        val a = LoraCipher(s, LoraRole.INITIATOR)
        s.fill(0)
        val b = LoraCipher(secret, LoraRole.RESPONDER)
        assertNotNull(b.open(a.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1))))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `reserved type cannot be sealed`() {
        pair().first.seal(3, byteArrayOf())
    }
}
