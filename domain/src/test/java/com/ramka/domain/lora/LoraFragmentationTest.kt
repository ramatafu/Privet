package com.ramka.domain.lora

import com.ramka.domain.model.AppMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Длинное сообщение режется на кадры по лимитам по умолчанию (кадр 200 Б, 42 Б накладных) и собирается обратно в любом порядке. */
class LoraFragmentationTest {
    private val limits = LoraLimits()
    private val envelope = LoraEnvelope(limits)
    private val id = "123e4567-e89b-12d3-a456-426614174000"

    private fun frames(text: String): List<InnerFrame> =
        (envelope.encode(AppMessage.Text(id, text).encode()) as LoraEncodeResult.Ok).frames

    @Test fun `500 bytes of text become four frames that fit the limit`() {
        val frames = frames("a".repeat(500)) // поток 16 + 500 = 516 Б при 152 Б на фрагмент -> 4 кадра
        assertEquals(4, frames.size)
        assertTrue(frames.all { it.inner.size + limits.frameOverheadBytes <= limits.maxFrameBytes })
    }

    @Test fun `short text is a single frame`() {
        assertEquals(1, frames("привет").size)
    }

    @Test fun `fragments reassemble into the original text in any order`() {
        val text = "Съешь ещё этих мягких французских булок, да выпей чаю. ".repeat(8) // ~ 460 Б
        val parts = frames(text).map { envelope.decode(it.type, it.inner) as LoraDecoded.Fragment }
        assertTrue(parts.size >= 3)
        val r = LoraReassembler({ 0L })
        var stream: ByteArray? = null
        for (p in parts.reversed()) stream = r.offer("c", p) ?: stream
        val message = envelope.assemble(requireNotNull(stream) { "сообщение не собрано" })
        assertEquals(AppMessage.Text(id, text), message)
    }

    @Test fun `text beyond the fragment limit is refused instead of sent slowly`() {
        val result = envelope.encode(AppMessage.Text(id, "a".repeat(limits.maxTextBytes + 1)).encode())
        assertTrue(result is LoraEncodeResult.TooLong)
    }

    @Test fun `text exactly at the limit still fits`() {
        assertEquals(limits.maxFragments, frames("a".repeat(limits.maxTextBytes)).size)
    }

    @Test fun `772 bytes of text go out as six frames within the frame limit and reassemble`() {
        val text = "я".repeat(386) // 772 Б UTF-8
        assertEquals(772, text.toByteArray().size)
        val frames = frames(text)
        assertEquals(6, frames.size)
        assertTrue(frames.all { it.inner.size + limits.frameOverheadBytes <= limits.maxFrameBytes })
        val r = LoraReassembler({ 0L })
        var stream: ByteArray? = null
        for (f in frames.shuffled(java.util.Random(7))) stream = r.offer("c", envelope.decode(f.type, f.inner) as LoraDecoded.Fragment) ?: stream
        assertEquals(AppMessage.Text(id, text), envelope.assemble(requireNotNull(stream)))
    }
}
