package com.ramka.domain.group

import com.ramka.domain.model.AppMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Приглашение: создание, получение, принятие, ключ расшифрован и совпадает, подтверждение создателю. Без реального транспорта. */
class GroupInviteTest {

    private fun net() = GroupNet(listOf("X", "A", "B"))

    @Test fun `creator sends an invite to every chosen contact`() = runBlocking {
        val n = net()
        val g = n["X"].service.createGroup("Семья", listOf("X>A", "X>B"))
        assertEquals(setOf("A", "B"), n.wire.map { it.second }.toSet())
        assertEquals(1, n["A"].repo.invites.value.size)
        assertEquals(g.groupId, n["A"].repo.invites.value.values.single().groupId)
        assertEquals("Семья", n["B"].repo.invites.value.values.single().groupName)
        assertTrue("групповой пакет не попал в личный чат", n["A"].personal.isEmpty() && n["B"].personal.isEmpty())
    }

    @Test fun `accepting stores the same key and the group, then creator sees the join`() = runBlocking {
        val n = net()
        val g = n["X"].service.createGroup("Семья", listOf("X>A", "X>B"))
        val ga = n["A"].service.acceptInvite(g.groupId)
        assertArrayEquals(n["X"].keys.getKey(g.groupId, 0), n["A"].keys.getKey(g.groupId, 0))
        assertEquals(32, n["A"].keys.getKey(g.groupId, 0)!!.size)
        assertFalse(ga.isCreator)
        assertEquals(listOf("A>X"), ga.members)
        assertEquals("A>X", ga.creatorContactId)
        assertEquals(3, ga.roster.size)
        assertNull("приглашение снято", n["A"].repo.getInvite(g.groupId))
        assertNull(n["A"].keys.getInvite(g.groupId))
        val creator = n["X"].repo.getGroup(g.groupId)!!
        assertTrue(creator.roster.first { it.memberId == creator.contactMemberIds["X>A"] }.joined)
        assertFalse("B ещё не принял", creator.roster.first { it.memberId == creator.contactMemberIds["X>B"] }.joined)
    }

    @Test fun `group key is not stored in the database and the roster does not carry it`() = runBlocking {
        val n = net()
        val g = n["X"].service.createGroup("Семья", listOf("X>A", "X>B"))
        assertTrue("ключ только в хранилище ключей", n["X"].repo.groups.value.values.all { it.groupKey.isEmpty() })
        assertNotNull(n["X"].keys.getKey(g.groupId, 0))
        assertTrue(n["X"].repo.deliveries.value.none { it.lastError?.contains("ключ") == true })
    }

    @Test fun `each invitee gets their own member id and the same roster`() = runBlocking {
        val n = net()
        val g = n["X"].service.createGroup("Г", listOf("X>A", "X>B"))
        val a = n["A"].service.acceptInvite(g.groupId); val b = n["B"].service.acceptInvite(g.groupId)
        assertTrue(a.selfMemberId != b.selfMemberId)
        assertEquals(a.roster.map { it.memberId }.toSet(), b.roster.map { it.memberId }.toSet())
        assertEquals(a.creatorMemberId, b.creatorMemberId)
        assertTrue(a.roster.any { it.memberId == a.selfMemberId })
    }

    @Test fun `offline invitee receives the invite later`() = runBlocking {
        val n = net(); n.online["B"] = false
        val g = n["X"].service.createGroup("Г", listOf("X>A", "X>B"))
        assertNull(n["B"].repo.getInvite(g.groupId))
        n.online["B"] = true
        n.tick()
        assertNotNull(n["B"].repo.getInvite(g.groupId))
    }

    @Test fun `declining removes the invite and the stored key material`() = runBlocking {
        val n = net()
        val g = n["X"].service.createGroup("Г", listOf("X>A", "X>B"))
        n["A"].service.declineInvite(g.groupId)
        assertNull(n["A"].repo.getInvite(g.groupId)); assertNull(n["A"].keys.getInvite(g.groupId))
        assertNull(n["A"].repo.getGroup(g.groupId))
        assertTrue(n["A"].keys.keys.isEmpty())
    }

    @Test fun `accepting a missing invite fails with a clear message`() = runBlocking {
        val n = net()
        val e = runCatching { n["A"].service.acceptInvite("00000000-0000-0000-0000-000000000000") }.exceptionOrNull()
        assertTrue(e is GroupException)
    }

    @Test fun `duplicate invite does not replace a pending one or an existing group`() = runBlocking {
        val n = net()
        val g = n["X"].service.createGroup("Г", listOf("X>A", "X>B"))
        n["A"].service.acceptInvite(g.groupId)
        n.tick() // повтор доставки не должен ломать уже принятую группу
        assertNotNull(n["A"].repo.getGroup(g.groupId)); assertNull(n["A"].repo.getInvite(g.groupId))
    }

    @Test fun `join from a contact that was not given that member id is ignored`() = runBlocking {
        val n = net()
        val g = n["X"].service.createGroup("Г", listOf("X>A", "X>B"))
        val b = n["X"].repo.getGroup(g.groupId)!!.contactMemberIds.getValue("X>B")
        // A пытается подтвердить вступление «за B»
        val forged = AppMessage.Text("11111111-1111-1111-1111-111111111111", GroupWire.wrap(GroupWire.encodeJoin(g.groupId, b)))
        n["X"].service.handleIncoming("X>A", forged) {}
        assertFalse(n["X"].repo.getGroup(g.groupId)!!.roster.first { it.memberId == b }.joined)
    }

    @Test fun `invite from an unknown or self contact is dropped`() = runBlocking {
        val n = net()
        val g = n["X"].service.createGroup("Г", listOf("X>A", "X>B"))
        val raw = n["A"].keys.getInvite(g.groupId)!!
        val text = AppMessage.Text("22222222-2222-2222-2222-222222222222", GroupWire.wrap(raw))
        val fresh = GroupNet(listOf("X", "A", "B"))
        fresh["B"].contacts.add("B>Q", "Q", self = true)
        fresh["B"].service.handleIncoming("B>Q", text) {}
        assertNull(fresh["B"].repo.getInvite(g.groupId))
    }

    @Test fun `creation rules - at least two members, at most twenty, no favorites, a name is required`() = runBlocking {
        val n = net(); n["X"].contacts.add("X>self", "Избранное", self = true)
        fun fails(block: suspend () -> Unit) = runBlocking { runCatching { block() }.exceptionOrNull() is GroupException }
        assertTrue(fails { n["X"].service.createGroup("Г", listOf("X>A")) })
        assertTrue(fails { n["X"].service.createGroup("  ", listOf("X>A", "X>B")) })
        assertTrue(fails { n["X"].service.createGroup("Г", listOf("X>A", "X>self")) })
        assertTrue(fails { n["X"].service.createGroup("Г", listOf("X>A", "X>nobody")) })
        (1..20).forEach { n["X"].contacts.add("X>m$it", "m$it") }
        assertTrue(fails { n["X"].service.createGroup("Г", (1..20).map { "X>m$it" }) })
        assertEquals(20, n["X"].service.createGroup("Г", (1..19).map { "X>m$it" }).roster.size)
    }
}
