package com.ramka.network.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleFramesTest {
    private fun roundTrip(size: Int, chunk: Int): List<Int> {
        val msg = ByteArray(size) { (it * 7).toByte() }
        val chunks = BleFrames.split(msg, 5, chunk)
        val r = BleFrames.Reassembler()
        var out: ByteArray? = null
        chunks.forEachIndexed { i, c -> val x = r.feed(c); if (i < chunks.size - 1) assertNull(x) else out = x }
        assertArrayEquals(msg, out)
        return chunks.map { it.size }
    }

    @Test fun `messages of any size survive splitting and reassembly`() {
        listOf(0, 1, 197, 198, 1000, 5000).forEach { roundTrip(it, 200) }
    }

    @Test fun `no chunk is larger than the limit, also for a tiny MTU`() {
        assertTrue(roundTrip(3000, 200).all { it <= 200 })
        assertTrue(roundTrip(300, 20).all { it <= 20 })
    }

    @Test fun `chunks may arrive interleaved with another message`() {
        val a = BleFrames.split(ByteArray(500) { 1 }, 1, 100); val b = BleFrames.split(ByteArray(300) { 2 }, 2, 100)
        val r = BleFrames.Reassembler(); val done = ArrayList<ByteArray>()
        for (i in 0 until maxOf(a.size, b.size)) { if (i < a.size) r.feed(a[i])?.let { done += it }; if (i < b.size) r.feed(b[i])?.let { done += it } }
        assertEquals(setOf(500, 300), done.map { it.size }.toSet())
    }

    @Test fun `duplicate and garbage chunks do not break reassembly`() {
        val chunks = BleFrames.split(ByteArray(450) { 9 }, 3, 100); val r = BleFrames.Reassembler()
        assertNull(r.feed(byteArrayOf())); assertNull(r.feed(byteArrayOf(1, 9, 3, 0))); assertNull(r.feed(byteArrayOf(1, 0, 0, 0)))
        chunks.dropLast(1).forEach { r.feed(it); r.feed(it) }
        assertEquals(450, r.feed(chunks.last())!!.size)
    }

    @Test fun `too large a message is refused`() {
        assertTrue(runCatching { BleFrames.split(ByteArray(100_000), 0, 200) }.isFailure)
    }

    @Test fun `tag is stable within a bucket, rotates between buckets, differs between phones`() {
        val a = ByteArray(32) { 1 }; val b = ByteArray(32) { 2 }
        assertArrayEquals(BleTag.compute(a, 100), BleTag.compute(a, 100))
        assertFalse(BleTag.compute(a, 100).contentEquals(BleTag.compute(a, 101)))
        assertFalse(BleTag.compute(a, 100).contentEquals(BleTag.compute(b, 100)))
        assertEquals(4, BleTag.compute(a, 1).size)
    }

    @Test fun `a contact is recognised within one bucket of clock skew only`() {
        val a = ByteArray(32) { 1 }
        val now = 10 * BleTag.BUCKET_MS + 1_000
        val tag = BleTag.compute(a, BleTag.bucket(now))
        assertTrue(BleTag.matches(tag, a, now))
        assertTrue(BleTag.matches(tag, a, now + BleTag.BUCKET_MS)); assertTrue(BleTag.matches(tag, a, now - BleTag.BUCKET_MS))
        assertFalse(BleTag.matches(tag, a, now + 3 * BleTag.BUCKET_MS))
        assertFalse(BleTag.matches(tag, ByteArray(32) { 2 }, now))
    }

    @Test fun `display name has the Privet-XXXX form`() {
        assertTrue(Regex("Privet-[0-9A-F]{4}").matches(BleTag.displayName(byteArrayOf(0x0A, 0xBC.toByte(), 1, 2))))
    }
}
