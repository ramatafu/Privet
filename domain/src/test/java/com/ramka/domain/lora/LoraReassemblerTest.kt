package com.ramka.domain.lora

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LoraReassemblerTest {

    private var now = 0L
    private fun frag(group: Int, i: Int, total: Int, data: Byte) = LoraDecoded.Fragment(group, i, total, byteArrayOf(data))

    @Test
    fun `fragments in any order are assembled in index order`() {
        val r = LoraReassembler({ now })
        assertNull(r.offer("c", frag(1, 2, 3, 30)))
        assertNull(r.offer("c", frag(1, 0, 3, 10)))
        assertArrayEquals(byteArrayOf(10, 20, 30), r.offer("c", frag(1, 1, 3, 20)))
        assertEquals(0, r.pendingGroups())
    }

    @Test
    fun `duplicate fragments are ignored, first one wins`() {
        val r = LoraReassembler({ now })
        assertNull(r.offer("c", frag(1, 0, 2, 10)))
        assertNull(r.offer("c", frag(1, 0, 2, 99)))
        assertArrayEquals(byteArrayOf(10, 20), r.offer("c", frag(1, 1, 2, 20)))
    }

    @Test
    fun `late duplicates after completion do not start a new assembly`() {
        val r = LoraReassembler({ now })
        r.offer("c", frag(1, 0, 2, 10)); r.offer("c", frag(1, 1, 2, 20))
        assertNull(r.offer("c", frag(1, 0, 2, 10)))
        assertNull(r.offer("c", frag(1, 1, 2, 20)))
        assertEquals(0, r.pendingGroups())
    }

    @Test
    fun `groups and contacts are independent`() {
        val r = LoraReassembler({ now })
        assertNull(r.offer("a", frag(1, 0, 2, 1)))
        assertNull(r.offer("b", frag(1, 0, 2, 5)))
        assertArrayEquals(byteArrayOf(1, 2), r.offer("a", frag(1, 1, 2, 2)))
        assertArrayEquals(byteArrayOf(5, 6), r.offer("b", frag(1, 1, 2, 6)))
    }

    @Test
    fun `incomplete groups expire after the timeout`() {
        val r = LoraReassembler({ now }, timeoutMs = 1000)
        r.offer("c", frag(1, 0, 2, 10))
        now = 1001
        assertNull(r.offer("c", frag(1, 1, 2, 20))) // старая половина выброшена, это начало новой группы
        assertEquals(1, r.pendingGroups())
        assertNotNull(r.offer("c", frag(1, 0, 2, 10)))
    }

    @Test
    fun `conflicting total is dropped`() {
        val r = LoraReassembler({ now })
        r.offer("c", frag(1, 0, 3, 10))
        assertNull(r.offer("c", frag(1, 1, 2, 20)))
        assertEquals(1, r.pendingGroups())
    }

    @Test
    fun `memory is bounded per contact, oldest group is evicted`() {
        val r = LoraReassembler({ now }, maxGroupsPerContact = 2)
        r.offer("c", frag(1, 0, 2, 1)); r.offer("c", frag(2, 0, 2, 1)); r.offer("c", frag(3, 0, 2, 1))
        assertEquals(2, r.pendingGroups())
        assertNull(r.offer("c", frag(1, 1, 2, 2))) // группа 1 вытеснена, остаётся одиночным обрывком
    }

    @Test
    fun `listener reports progress and the discarded group after the timeout`() {
        val events = mutableListOf<String>()
        val r = LoraReassembler({ now }, timeoutMs = 30_000)
        r.listener = object : LoraReassembler.Listener {
            override fun onProgress(contactId: String, group: Int, received: Int, total: Int) { events += "p $received/$total" }
            override fun onDiscarded(contactId: String, group: Int, received: Int, total: Int) { events += "d $received/$total" }
        }
        r.offer("c", frag(1, 0, 3, 10)); r.offer("c", frag(1, 2, 3, 30))
        now = 31_000
        r.sweep() // не дожидаясь следующего кадра
        assertEquals(listOf("p 1/3", "p 2/3", "d 2/3"), events)
        assertEquals(0, r.pendingGroups())
    }

    @Test
    fun `a completed group reports full progress and is not reported as discarded`() {
        val events = mutableListOf<String>()
        val r = LoraReassembler({ now })
        r.listener = object : LoraReassembler.Listener {
            override fun onProgress(contactId: String, group: Int, received: Int, total: Int) { events += "p $received/$total" }
            override fun onDiscarded(contactId: String, group: Int, received: Int, total: Int) { events += "d" }
        }
        r.offer("c", frag(1, 1, 2, 20)); r.offer("c", frag(1, 0, 2, 10))
        now = 10 * 60 * 1000L + 1
        r.sweep()
        assertEquals(listOf("p 1/2", "p 2/2"), events)
    }
}
