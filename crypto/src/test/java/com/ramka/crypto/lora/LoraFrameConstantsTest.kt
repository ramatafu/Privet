package com.ramka.crypto.lora

import com.ramka.domain.lora.LoraFrameType
import com.ramka.domain.lora.LoraLimits
import org.junit.Assert.assertEquals
import org.junit.Test

/** `:domain` не зависит от `:crypto`, поэтому числа формата продублированы; этот тест не даёт им разойтись. */
class LoraFrameConstantsTest {
    @Test
    fun `domain limits use the real frame overhead`() {
        assertEquals(LoraFrame.OVERHEAD, LoraLimits.FRAME_OVERHEAD_BYTES)
    }

    @Test
    fun `frame types agree between domain and crypto`() {
        assertEquals(LoraFrame.TYPE_SINGLE, LoraFrameType.SINGLE)
        assertEquals(LoraFrame.TYPE_FRAGMENT, LoraFrameType.FRAGMENT)
        assertEquals(LoraFrame.TYPE_ACK, LoraFrameType.ACK)
    }

    @Test
    fun `a full-size frame sealed by the cipher has the size the limits promise`() {
        val limits = LoraLimits()
        val cipher = LoraCipher(ByteArray(32) { 1 }, LoraRole.INITIATOR)
        val frame = cipher.seal(LoraFrame.TYPE_SINGLE, ByteArray(limits.maxInnerBytes))
        assertEquals(limits.maxFrameBytes, frame.size)
    }
}
