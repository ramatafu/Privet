package com.ramka.domain.lora

import com.ramka.domain.model.AppMessage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class LoraEnvelopeTest {

    private val id = "3f2b8a10-6c1d-4e5f-9a7b-1c2d3e4f5a6b"
    private val limits = LoraLimits()
    private val env = LoraEnvelope(limits, groupIdSource = { 0x01020304 })

    private fun encode(m: AppMessage) = env.encode(m.encode())
    private fun ok(r: LoraEncodeResult) = (r as LoraEncodeResult.Ok).frames

    private fun roundTrip(m: AppMessage): AppMessage {
        val frames = ok(encode(m))
        if (frames.size == 1) return (env.decode(frames[0].type, frames[0].inner) as LoraDecoded.Message).message
        val r = LoraReassembler({ 0L })
        var stream: ByteArray? = null
        for (f in frames) stream = r.offer("c", env.decode(f.type, f.inner) as LoraDecoded.Fragment) ?: stream
        return env.assemble(stream!!)!!
    }

    @Test
    fun `short cyrillic text is one SINGLE frame of 17 plus text bytes`() {
        val text = "Привет, как дела?"
        val frames = ok(encode(AppMessage.Text(id, text)))
        assertEquals(1, frames.size)
        assertEquals(LoraFrameType.SINGLE, frames[0].type)
        assertEquals(17 + text.toByteArray().size, frames[0].inner.size)
        assertEquals(AppMessage.Text(id, text), roundTrip(AppMessage.Text(id, text)))
    }

    @Test
    fun `compact form saves 20 bytes against AppMessage encoding`() {
        val m = AppMessage.Text(id, "ok")
        assertEquals(m.encode().size - 20, ok(encode(m))[0].inner.size)
    }

    @Test
    fun `text exactly at single capacity stays SINGLE, one byte more is fragmented`() {
        val atLimit = "a".repeat(limits.singleTextCapacity)
        assertEquals(1, ok(encode(AppMessage.Text(id, atLimit))).size)
        val over = "a".repeat(limits.singleTextCapacity + 1)
        val frames = ok(encode(AppMessage.Text(id, over)))
        assertEquals(2, frames.size)
        assertTrue(frames.all { it.type == LoraFrameType.FRAGMENT })
        assertEquals(AppMessage.Text(id, over), roundTrip(AppMessage.Text(id, over)))
    }

    @Test
    fun `every frame fits the maximum inner size`() {
        for (n in listOf(0, 1, 141, 142, 300, limits.maxTextBytes)) {
            val frames = ok(encode(AppMessage.Text(id, "x".repeat(n))))
            assertTrue("n=$n", frames.all { it.inner.size <= limits.maxInnerBytes })
        }
    }

    @Test
    fun `maximum text is exactly the maximum number of fragments and roundtrips`() {
        val text = "я".repeat(limits.maxTextBytes / 2)
        val frames = ok(encode(AppMessage.Text(id, text)))
        assertTrue(frames.size in 2..limits.maxFragments)
        assertEquals(AppMessage.Text(id, text), roundTrip(AppMessage.Text(id, text)))
        val full = "x".repeat(limits.maxTextBytes)
        assertEquals(limits.maxFragments, ok(encode(AppMessage.Text(id, full))).size)
        assertEquals(AppMessage.Text(id, full), roundTrip(AppMessage.Text(id, full)))
    }

    @Test
    fun `text over the limit is refused with the numbers`() {
        val r = encode(AppMessage.Text(id, "x".repeat(limits.maxTextBytes + 1))) as LoraEncodeResult.TooLong
        assertEquals(limits.maxTextBytes + 1, r.textBytes)
        assertEquals(limits.maxTextBytes, r.maxTextBytes)
    }

    @Test
    fun `fragments carry the group id and ordered indices`() {
        val frames = ok(encode(AppMessage.Text(id, "x".repeat(300))))
        frames.forEachIndexed { i, f ->
            val d = env.decode(f.type, f.inner) as LoraDecoded.Fragment
            assertEquals(0x01020304, d.group)
            assertEquals(i, d.index)
            assertEquals(frames.size, d.total)
        }
    }

    @Test
    fun `delivered ack and delete are small and roundtrip`() {
        val ack = ok(encode(AppMessage.DeliveredAck(id)))
        assertEquals(LoraFrameType.ACK, ack[0].type)
        assertEquals(17, ack[0].inner.size)
        assertEquals(AppMessage.DeliveredAck(id), roundTrip(AppMessage.DeliveredAck(id)))

        val del = ok(encode(AppMessage.DeleteMessage(id)))
        assertEquals(LoraFrameType.SINGLE, del[0].type)
        assertEquals(17, del[0].inner.size)
        assertEquals(AppMessage.DeleteMessage(id), roundTrip(AppMessage.DeleteMessage(id)))
    }

    @Test
    fun `read ack and files are unsupported`() {
        assertTrue(encode(AppMessage.ReadAck(listOf(id))) is LoraEncodeResult.Unsupported)
        assertTrue(encode(AppMessage.FileMeta(id, "a.txt", 1, 1, 1, "text/plain")) is LoraEncodeResult.Unsupported)
        assertTrue(encode(AppMessage.FileChunk(id, 0, byteArrayOf(1))) is LoraEncodeResult.Unsupported)
    }

    @Test
    fun `non uuid and non canonical ids are unsupported`() {
        assertTrue(encode(AppMessage.Text("x".repeat(36), "hi")) is LoraEncodeResult.Unsupported)
        assertTrue(encode(AppMessage.Text(id.uppercase(), "hi")) is LoraEncodeResult.Unsupported)
    }

    @Test
    fun `garbage app message is unsupported`() {
        assertTrue(env.encode(byteArrayOf()) is LoraEncodeResult.Unsupported)
        assertTrue(env.encode(byteArrayOf(99, 1, 2)) is LoraEncodeResult.Unsupported)
    }

    @Test
    fun `random uuids roundtrip exactly`() {
        repeat(200) {
            val u = UUID.randomUUID().toString()
            assertEquals(AppMessage.Text(u, "t"), roundTrip(AppMessage.Text(u, "t")))
        }
    }

    @Test
    fun `malformed inner frames decode to null`() {
        assertNull(env.decode(LoraFrameType.SINGLE, byteArrayOf()))
        assertNull(env.decode(LoraFrameType.SINGLE, ByteArray(16)))
        assertNull(env.decode(LoraFrameType.SINGLE, byteArrayOf(9) + ByteArray(16)))
        assertNull(env.decode(LoraFrameType.SINGLE, byteArrayOf(LoraKind.DELETE.toByte()) + ByteArray(17)))
        assertNull(env.decode(LoraFrameType.ACK, byteArrayOf(LoraKind.TEXT.toByte()) + ByteArray(16)))
        assertNull(env.decode(LoraFrameType.ACK, ByteArray(18)))
        assertNull(env.decode(LoraFrameType.FRAGMENT, ByteArray(6)))
        assertNull(env.decode(3, ByteArray(30)))
        // total = 1 (idx|total-1 = 0x00) и index >= total недопустимы
        assertNull(env.decode(LoraFrameType.FRAGMENT, byteArrayOf(0, 0, 0, 0, 1, 0x00, 7)))
        assertNull(env.decode(LoraFrameType.FRAGMENT, byteArrayOf(0, 0, 0, 0, 1, 0x21, 7)))
        assertNotNull(env.decode(LoraFrameType.FRAGMENT, byteArrayOf(0, 0, 0, 0, 1, 0x01, 7)))
    }

    @Test
    fun `assemble rejects too short stream`() {
        assertNull(env.assemble(ByteArray(15)))
        assertNotNull(env.assemble(ByteArray(16)))
    }

    @Test
    fun `single frame inner layout is kind id text`() {
        val inner = ok(encode(AppMessage.Text(id, "ab")))[0].inner
        assertEquals(LoraKind.TEXT.toByte(), inner[0])
        assertArrayEquals(byteArrayOf(0x3f, 0x2b, 0x8a.toByte(), 0x10), inner.copyOfRange(1, 5))
        assertArrayEquals("ab".toByteArray(), inner.copyOfRange(17, 19))
    }

    @Test
    fun `hello carries node id and name and roundtrips`() {
        val f = env.encodeHello("!a1b2c3d4", "Борис")
        assertEquals(LoraFrameType.SINGLE, f.type)
        assertEquals(1 + 4 + "Борис".toByteArray().size, f.inner.size)
        val d = env.decode(f.type, f.inner) as LoraDecoded.Hello
        assertEquals("!a1b2c3d4", d.nodeId)
        assertEquals("Борис", d.name)
    }

    @Test
    fun `hello name is cut at a character boundary to 32 bytes`() {
        val f = env.encodeHello("!00000001", "я".repeat(40))
        val d = env.decode(f.type, f.inner) as LoraDecoded.Hello
        assertEquals("я".repeat(16), d.name)
        assertTrue(f.inner.size <= 1 + 4 + 32)
    }

    @Test
    fun `malformed hello is rejected`() {
        assertNull(env.decode(LoraFrameType.SINGLE, byteArrayOf(LoraKind.HELLO.toByte(), 1, 2, 3)))
        assertNull(env.decode(LoraFrameType.SINGLE, byteArrayOf(LoraKind.HELLO.toByte()) + ByteArray(4 + 33)))
        assertNull(env.decode(LoraFrameType.ACK, byteArrayOf(LoraKind.HELLO.toByte()) + ByteArray(4)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `hello with bad node id is refused`() {
        env.encodeHello("nope", "x")
    }
}
