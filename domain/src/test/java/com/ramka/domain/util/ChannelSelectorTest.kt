package com.ramka.domain.util

import com.ramka.domain.model.Contact
import com.ramka.domain.model.KeyVerificationStatus
import com.ramka.domain.model.TransportChannel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChannelSelectorTest {
    private fun contact() = Contact(
        localId = "c", alias = "a", publicKey = ByteArray(32), signingPublicKey = ByteArray(32),
        lastKnownAddress = null, verification = KeyVerificationStatus.UNVERIFIED, addedAtEpochDay = 0
    )

    @Test fun localNetworkIsSelectedWhenAvailable() {
        val s = ChannelSelector(isLocalNetworkAvailable = { true })
        assertEquals(TransportChannel.LOCAL_WIFI, runBlocking { s.selectChannel(contact()) })
    }

    @Test fun loraIsUsedWhenLocalNetworkIsNot() {
        val s = ChannelSelector(isLocalNetworkAvailable = { false }, isLoraAvailable = { true })
        assertEquals(TransportChannel.LORA, runBlocking { s.selectChannel(contact()) })
    }

    @Test fun localNetworkBeatsLora() {
        val s = ChannelSelector(isLocalNetworkAvailable = { true }, isLoraAvailable = { true })
        assertEquals(TransportChannel.LOCAL_WIFI, runBlocking { s.selectChannel(contact()) })
    }

    @Test fun nullWhenNothingIsAvailable() {
        val s = ChannelSelector(isLocalNetworkAvailable = { false })
        assertNull(runBlocking { s.selectChannel(contact()) })
    }
}
