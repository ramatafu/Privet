package com.ramka.app.connection

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionStatusHelpTest {

    @Test
    fun `help lists every connection state exactly once`() {
        val states = connectionStatusHelpItems.map { it.state }
        assertEquals(ConnectionState.values().toSet(), states.toSet())
        assertEquals(states.size, states.toSet().size)
    }

    @Test
    fun `every state has its own colour so the dots in the help are distinguishable`() {
        val colours = connectionStatusHelpItems.map { it.state.indicatorColor() }
        assertEquals(colours.size, colours.toSet().size)
    }

    @Test
    fun `texts match the agreed wording`() {
        val byState = connectionStatusHelpItems.associateBy { it.state }
        assertEquals("Прямое P2P-соединение с собеседником в той же сети.", byState.getValue(ConnectionState.P2P).description)
        assertEquals("Нет активного соединения.", byState.getValue(ConnectionState.OFFLINE).description)
    }
}
