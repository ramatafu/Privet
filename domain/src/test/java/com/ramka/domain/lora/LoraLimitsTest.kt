package com.ramka.domain.lora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoraLimitsTest {

    @Test
    fun `default limits match the numbers in LORA_PROTOCOL`() {
        val l = LoraLimits()
        assertEquals(158, l.maxInnerBytes)
        assertEquals(141, l.singleTextCapacity)
        assertEquals(152, l.fragmentChunkCapacity)
        assertEquals(6 * 152 - 16, l.maxTextBytes) // 896 Б
    }

    @Test
    fun `full 233 byte payload gives 174 bytes of text per frame`() {
        val l = LoraLimits(maxFrameBytes = 233)
        assertEquals(191, l.maxInnerBytes)
        assertEquals(174, l.singleTextCapacity)
        assertEquals(185, l.fragmentChunkCapacity)
        assertEquals(6 * 185 - 16, l.maxTextBytes)
    }

    @Test
    fun `single fragment limit equals single capacity`() {
        val l = LoraLimits(maxFragments = 1)
        assertEquals(l.singleTextCapacity, l.maxTextBytes)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `too many fragments are rejected`() {
        LoraLimits(maxFragments = 17)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `tiny frame is rejected`() {
        LoraLimits(maxFrameBytes = 60)
    }

    @Test
    fun `a 772 byte text needs six fragments and fits the default limit`() {
        val l = LoraLimits()
        val stream = 772 + LoraLimits.MESSAGE_ID_BYTES // 788 Б потока: id сообщения + текст
        val fragments = (stream + l.fragmentChunkCapacity - 1) / l.fragmentChunkCapacity
        assertEquals(6, fragments)
        assertTrue(772 <= l.maxTextBytes)
    }
}
