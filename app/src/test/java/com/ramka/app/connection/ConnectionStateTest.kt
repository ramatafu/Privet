package com.ramka.app.connection

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionStateTest {

    @Test
    fun `no network is offline`() {
        assertEquals(ConnectionState.OFFLINE, resolveConnectionState(NetworkKind.NONE, false))
        assertEquals(ConnectionState.OFFLINE, resolveConnectionState(NetworkKind.NONE, true))
    }

    @Test
    fun `local network with discovered peer is P2P`() {
        assertEquals(ConnectionState.P2P, resolveConnectionState(NetworkKind.LOCAL, true))
    }

    @Test
    fun `no LAN peer is offline`() {
        assertEquals(ConnectionState.OFFLINE, resolveConnectionState(NetworkKind.LOCAL, false))
        assertEquals(ConnectionState.OFFLINE, resolveConnectionState(NetworkKind.OTHER, false))
    }

    @Test
    fun `lora node ready gives LORA even without any network`() {
        assertEquals(ConnectionState.LORA, resolveConnectionState(NetworkKind.NONE, false, loraReady = true))
        assertEquals(ConnectionState.LORA, resolveConnectionState(NetworkKind.OTHER, false, loraReady = true))
        assertEquals(ConnectionState.LORA, resolveConnectionState(NetworkKind.LOCAL, false, loraReady = true))
    }

    @Test
    fun `LAN peer beats LoRa`() {
        assertEquals(ConnectionState.P2P, resolveConnectionState(NetworkKind.LOCAL, true, loraReady = true))
    }

    @Test
    fun `indicator colors`() {
        assertEquals(Color(0xFF00FF41), ConnectionState.P2P.indicatorColor())
        assertEquals(Color(0xFFFF9800), ConnectionState.LORA.indicatorColor())
        assertEquals(Color(0xFF808080), ConnectionState.OFFLINE.indicatorColor())
    }
}
