package com.ramka.crypto.lora

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LoraKeysTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** RFC 5869, Test Case 1. */
    @Test
    fun `hkdf matches RFC 5869 test case 1`() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val okm = LoraKeys.hkdf(ikm, salt, info, 42)
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), okm)
    }

    private val secret = ByteArray(32) { (100 + it).toByte() }

    /** Эталон посчитан независимо в Python (hmac/hashlib). */
    @Test
    fun `derivation matches independent reference`() {
        val root = LoraKeys.deriveRootKey(secret)
        assertArrayEquals(hex("e6e8a10bc425c570e35702fb8049da4daef8180b6ed0745eaaaa9bff55150ac7"), root)
        val i2r = LoraKeys.deriveDirectionKey(root, LoraDirection.INITIATOR_TO_RESPONDER)
        val r2i = LoraKeys.deriveDirectionKey(root, LoraDirection.RESPONDER_TO_INITIATOR)
        assertArrayEquals(hex("d368ccb9fe0519b64a90c174e4ea1f91db3cd5cade460719411be34d3a1117e7"), i2r)
        assertArrayEquals(hex("01407eed00cbadb1c23c2868f605abe23b95d5d4dc9790838e2f2200b87da52b"), r2i)
        assertArrayEquals(hex("e299bf2ceb56607c61d801f764c561457164bd499c01b65ece93c094a306ffc0"), LoraKeys.epochKey(i2r, 1))
        assertArrayEquals(hex("096cc977e41e8ad816379097181324634bd6837b14e177b35f19887f319eef0f"), LoraKeys.epochKey(i2r, 2))
    }

    @Test
    fun `epoch 0 is the direction key itself and does not alias the input`() {
        val dir = ByteArray(32) { it.toByte() }
        val e0 = LoraKeys.epochKey(dir, 0)
        assertArrayEquals(dir, e0)
        e0.fill(0)
        assertEquals(31, dir[31].toInt())
    }

    @Test
    fun `directions and epochs give different keys`() {
        val root = LoraKeys.deriveRootKey(secret)
        val a = LoraKeys.deriveDirectionKey(root, LoraDirection.INITIATOR_TO_RESPONDER)
        val b = LoraKeys.deriveDirectionKey(root, LoraDirection.RESPONDER_TO_INITIATOR)
        assertFalse(a.contentEquals(b))
        assertFalse(LoraKeys.epochKey(a, 1).contentEquals(a))
        assertFalse(LoraKeys.epochKey(a, 1).contentEquals(LoraKeys.epochKey(a, 2)))
    }

    @Test
    fun `initiator sends where responder receives`() {
        assertEquals(LoraRole.INITIATOR.sendDirection, LoraRole.RESPONDER.receiveDirection)
        assertEquals(LoraRole.RESPONDER.sendDirection, LoraRole.INITIATOR.receiveDirection)
        assertFalse(LoraRole.INITIATOR.sendDirection == LoraRole.INITIATOR.receiveDirection)
    }

    @Test
    fun `generated secrets are 32 bytes and differ`() {
        val a = LoraKeys.generateSecret(); val b = LoraKeys.generateSecret()
        assertEquals(32, a.size)
        assertFalse(a.contentEquals(b))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `short secret is rejected`() {
        LoraKeys.deriveRootKey(ByteArray(16))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `epoch out of range is rejected`() {
        LoraKeys.epochKey(ByteArray(32), 256)
    }
}
