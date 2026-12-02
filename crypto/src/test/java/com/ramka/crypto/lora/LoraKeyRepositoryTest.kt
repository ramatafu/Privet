package com.ramka.crypto.lora

import com.ramka.crypto.keys.InMemoryKeyValueStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoraKeyRepositoryTest {

    private fun repo() = LoraKeyRepository(InMemoryKeyValueStore())

    @Test
    fun `pending invites are created, listed and discarded`() {
        val r = repo()
        val a = r.createPendingInvite(); val b = r.createPendingInvite()
        assertEquals(32, a.secret.size)
        assertFalse(a.id == b.id)
        assertEquals(listOf(a.id, b.id), r.pendingIds())
        r.discardPending(a.id)
        assertEquals(listOf(b.id), r.pendingIds())
        r.discardPending(b.id)
        assertEquals(emptyList<String>(), r.pendingIds())
    }

    @Test
    fun `hello from the scanner is recognised and promoted to a contact`() {
        val initiator = repo()
        val invite = initiator.createPendingInvite()
        initiator.createPendingInvite() // второе ожидающее приглашение не должно мешать

        // Ответчик отсканировал QR и сохранил секрет у себя.
        val scanner = repo()
        scanner.saveForContact("alice", LoraRole.RESPONDER, invite.secret)
        val hello = scanner.cipherFor("alice")!!.seal(LoraFrame.TYPE_SINGLE, "привет".toByteArray())

        val match = initiator.openFromPending(hello)
        assertNotNull(match)
        assertEquals(invite.id, match!!.inviteId)
        assertArrayEquals("привет".toByteArray(), match.opened.plaintext)

        assertTrue(initiator.promotePending(match.inviteId, "bob"))
        assertFalse(initiator.pendingIds().contains(invite.id))
        assertTrue(initiator.hasPairing("bob"))

        // Дальше обычный обмен по контакту в обе стороны.
        val toScanner = initiator.cipherFor("bob")!!.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1, 2))
        assertArrayEquals(byteArrayOf(1, 2), scanner.cipherFor("alice")!!.open(toScanner)!!.plaintext)
    }

    @Test
    fun `unknown frame matches no pending invite`() {
        val r = repo()
        r.createPendingInvite()
        val stranger = LoraCipher(ByteArray(32) { 3 }, LoraRole.RESPONDER)
        assertNull(r.openFromPending(stranger.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1))))
        assertNull(r.openFromPending(ByteArray(10)))
    }

    @Test
    fun `promote of unknown invite fails`() {
        assertFalse(repo().promotePending("nope", "c"))
    }

    @Test
    fun `missing and removed pairings give null`() {
        val r = repo()
        assertNull(r.cipherFor("x"))
        assertFalse(r.hasPairing("x"))
        r.saveForContact("x", LoraRole.INITIATOR, ByteArray(32) { 1 })
        assertTrue(r.hasPairing("x"))
        r.removeContact("x")
        assertNull(r.cipherFor("x"))
        assertFalse(r.hasPairing("x"))
    }

    @Test
    fun `stored role decides the direction`() {
        val r = repo()
        val secret = ByteArray(32) { 5 }
        r.saveForContact("i", LoraRole.INITIATOR, secret)
        r.saveForContact("r", LoraRole.RESPONDER, secret)
        val frame = r.cipherFor("i")!!.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(7))
        assertNotNull(r.cipherFor("r")!!.open(frame))
        assertNull(r.cipherFor("i")!!.open(frame))
    }

    @Test
    fun `both sides derive the same pair identity`() {
        val a = repo(); val b = repo()
        val invite = a.createPendingInvite()
        b.saveForContact("alice", LoraRole.RESPONDER, invite.secret)
        val pending = a.pendingIdentity(invite.id)!!
        assertEquals(32, pending.size)
        assertArrayEquals(pending, b.contactIdentity("alice"))
        a.promotePending(invite.id, "bob")
        assertArrayEquals(pending, a.contactIdentity("bob"))
        assertNull(a.pendingIdentity(invite.id))
        assertNull(a.contactIdentity("nobody"))
    }

    @Test
    fun `identity differs from the keys and between pairs`() {
        val r = repo()
        r.saveForContact("x", LoraRole.INITIATOR, ByteArray(32) { 1 })
        r.saveForContact("y", LoraRole.INITIATOR, ByteArray(32) { 2 })
        assertFalse(r.contactIdentity("x")!!.contentEquals(r.contactIdentity("y")!!))
        assertFalse(r.contactIdentity("x")!!.contentEquals(LoraKeys.deriveDirectionKey(LoraKeys.deriveRootKey(ByteArray(32) { 1 }), LoraDirection.INITIATOR_TO_RESPONDER)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `short secret is rejected`() {
        repo().saveForContact("c", LoraRole.INITIATOR, ByteArray(8))
    }
}
