package com.ramka.crypto.group

import com.ramka.crypto.keys.InMemoryKeyValueStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SecureGroupKeyStoreTest {
    private val raw = InMemoryKeyValueStore()
    private val store = SecureGroupKeyStore(raw)

    @Test fun `key is stored per group and epoch and returned as a copy`() {
        val k = ByteArray(32) { 7 }
        store.putKey("g1", 0, k); k.fill(0)
        assertArrayEquals(ByteArray(32) { 7 }, store.getKey("g1", 0))
        assertNull(store.getKey("g1", 1)); assertNull(store.getKey("g2", 0))
    }

    @Test fun `removing keys wipes every epoch of that group only`() {
        store.putKey("g1", 0, ByteArray(32) { 1 }); store.putKey("g1", 1, ByteArray(32) { 2 }); store.putKey("g2", 0, ByteArray(32) { 3 })
        store.removeKeys("g1")
        assertNull(store.getKey("g1", 0)); assertNull(store.getKey("g1", 1))
        assertArrayEquals(ByteArray(32) { 3 }, store.getKey("g2", 0))
    }

    @Test fun `invite is stored and removed`() {
        store.putInvite("g1", byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), store.getInvite("g1"))
        store.removeInvite("g1")
        assertNull(store.getInvite("g1"))
    }
}
