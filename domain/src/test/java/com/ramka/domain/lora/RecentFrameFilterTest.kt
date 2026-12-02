package com.ramka.domain.lora

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentFrameFilterTest {
    @Test
    fun `first sight is new, repeat is a duplicate`() {
        val f = RecentFrameFilter()
        val nonce = ByteArray(24) { it.toByte() }
        assertTrue(f.markSeen("c", nonce))
        assertFalse(f.markSeen("c", nonce))
        assertTrue(f.markSeen("other", nonce))
    }

    @Test
    fun `old entries are forgotten beyond capacity`() {
        val f = RecentFrameFilter(capacity = 2)
        f.markSeen("c", byteArrayOf(1)); f.markSeen("c", byteArrayOf(2)); f.markSeen("c", byteArrayOf(3))
        assertTrue(f.markSeen("c", byteArrayOf(1)))
    }
}
