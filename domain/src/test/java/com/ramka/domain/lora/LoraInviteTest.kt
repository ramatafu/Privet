package com.ramka.domain.lora

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoraInviteTest {

    private val secret = ByteArray(32) { (it * 7).toByte() }

    @Test
    fun `invite roundtrips including cyrillic name`() {
        val invite = LoraInvite("!a1b2c3d4", secret, "Алиса")
        val decoded = LoraInvite.decode(invite.encode())
        assertNotNull(decoded)
        assertEquals("!a1b2c3d4", decoded!!.nodeId)
        assertEquals("Алиса", decoded.name)
        assertArrayEquals(secret, decoded.secret)
    }

    @Test
    fun `text form has a prefix and stays short enough for a QR`() {
        val text = LoraInvite("!00000001", secret, "x".repeat(32)).encode()
        assertTrue(text.startsWith("PRIVET1:"))
        assertTrue(text.length < 120)
    }

    @Test
    fun `secret never appears in toString`() {
        val s = LoraInvite("!a1b2c3d4", secret, "A").toString()
        assertFalse(s.contains("secret=[") || s.contains(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(secret)))
        assertTrue(s.contains("***"))
    }

    @Test
    fun `foreign and damaged texts are rejected`() {
        assertNull(LoraInvite.decode(""))
        assertNull(LoraInvite.decode("https://example.com"))
        assertNull(LoraInvite.decode("PRIVET1:"))
        assertNull(LoraInvite.decode("PRIVET1:!!!!"))
        val good = LoraInvite("!a1b2c3d4", secret, "A").encode()
        assertNull(LoraInvite.decode(good.dropLast(8)))
        assertNull(LoraInvite.decode(good + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))
        assertNotNull(LoraInvite.decode("  $good \n"))
    }

    @Test
    fun `unknown version is rejected`() {
        val raw = java.util.Base64.getUrlDecoder().decode(LoraInvite("!a1b2c3d4", secret, "A").encode().removePrefix("PRIVET1:"))
        raw[0] = 2
        assertNull(LoraInvite.decode("PRIVET1:" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `bad node id is rejected`() {
        LoraInvite("a1b2c3d4", secret, "A")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `short secret is rejected`() {
        LoraInvite("!a1b2c3d4", ByteArray(8), "A")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `too long name is rejected`() {
        LoraInvite("!a1b2c3d4", secret, "я".repeat(17))
    }
}
