package com.ramka.domain.group

import com.ramka.domain.model.MessageStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Прямая рассылка: каждый участник шлёт каждому связанному участнику отдельно; создатель для доставки не нужен. */
class GroupBroadcastTest {

    private suspend fun group(vararg members: String, mesh: Boolean = true): Pair<GroupNet, String> {
        val n = GroupNet(listOf("X") + members)
        val g = n["X"].service.createGroup("Г", members.map { "X>$it" })
        members.forEach { n[it].service.acceptInvite(g.groupId) }
        if (mesh) n.bindAll(g.groupId)
        return n to g.groupId
    }

    private suspend fun GroupNet.got(who: String, g: String) = this[who].repo.messages.value.filter { it.groupId == g }.map { it.text }

    /** Связать участника [other] на устройстве [dev] с его контактом по имени. */
    private suspend fun GroupNet.link(dev: String, other: String, g: String) {
        val grp = this[dev].repo.getGroup(g)!!
        val member = grp.roster.first { it.name == other }.memberId
        this[dev].service.bindMember(g, member, this[dev].cid(other))
    }

    @Test fun `message to three participants, one offline - two receive at once, the offline one is queued`() = runBlocking {
        val (n, g) = group("A", "B", "C"); n.online["C"] = false
        val m = n["X"].service.sendText(g, "всем")
        assertEquals(listOf("всем"), n.got("A", g)); assertEquals(listOf("всем"), n.got("B", g)); assertTrue(n.got("C", g).isEmpty())
        val byContact = n["X"].repo.deliveriesOf(m.id).associate { it.contactId to it.state }
        assertEquals(DeliveryState.ACKED, byContact["X>A"]); assertEquals(DeliveryState.ACKED, byContact["X>B"]); assertEquals(DeliveryState.PENDING, byContact["X>C"])
        assertEquals("пока не все получили — не «доставлено»", MessageStatus.SENDING, n["X"].repo.getMessage(m.id)!!.status)
    }

    @Test fun `every sender sends to every linked member directly, separately`() = runBlocking {
        val (n, g) = group("A", "B", "C")
        n.wire.clear()
        n["A"].service.sendText(g, "от A")
        assertEquals(setOf("X", "B", "C"), n.wire.filter { it.first == "A" }.map { it.second }.toSet())
        assertEquals("одна отдельная отправка каждому, пересылок нет", 3, n.wire.size)
        listOf("X", "B", "C").forEach { assertEquals(listOf("от A"), n.got(it, g)) }
    }

    @Test fun `delivery queue has a separate record per participant`() = runBlocking {
        val (n, g) = group("A", "B", "C")
        val m = n["B"].service.sendText(g, "x")
        assertEquals(setOf("B>X", "B>A", "B>C"), n["B"].repo.deliveriesOf(m.id).map { it.contactId }.toSet())
        assertTrue(n["B"].repo.deliveriesOf(m.id).all { it.groupId == g })
    }

    @Test fun `creator offline - members keep talking to each other`() = runBlocking {
        val (n, g) = group("A", "B", "C"); n.online["X"] = false
        n["A"].service.sendText(g, "без создателя")
        assertEquals(listOf("без создателя"), n.got("B", g)); assertEquals(listOf("без создателя"), n.got("C", g))
        n["B"].service.sendText(g, "ответ")
        assertTrue(n.got("A", g).contains("ответ") && n.got("C", g).contains("ответ"))
    }

    @Test fun `creator gone for good - the group still works between the others`() = runBlocking {
        val (n, g) = group("A", "B", "C")
        n["X"].service.leaveGroup(g); n.online["X"] = false
        n["A"].service.sendText(g, "создателя нет")
        assertEquals(listOf("создателя нет"), n.got("B", g)); assertEquals(listOf("создателя нет"), n.got("C", g))
    }

    @Test fun `full mesh - no forwarding traffic, N minus 1 sends per message`() = runBlocking {
        val (n, g) = group("A", "B", "C", "D")
        n.wire.clear()
        n["C"].service.sendText(g, "m")
        assertEquals(4, n.wire.size) // X, A, B, D — и ни одной пересылки
        assertTrue(n.wire.all { it.first == "C" })
    }

    @Test fun `no single point of failure - a chain A to B to C delivers without the creator`() = runBlocking {
        val (n, g) = group("A", "B", "C", mesh = false); n.online["X"] = false
        n.link("A", "B", g); n.link("B", "C", g)   // A–C напрямую не связаны
        n["A"].service.sendText(g, "по цепочке")
        assertEquals(listOf("по цепочке"), n.got("B", g))
        assertEquals("B переслал C, создатель не участвовал", listOf("по цепочке"), n.got("C", g))
        assertTrue(n.got("X", g).isEmpty())
    }

    @Test fun `first direct message links the sender automatically, answers then go direct`() = runBlocking {
        val (n, g) = group("A", "B", "C", mesh = false)
        n.link("B", "A", g)                          // только B знает, что A — участник
        n["B"].service.sendText(g, "привет от B")
        val a = n["A"].repo.getGroup(g)!!
        assertTrue("A узнал B по первому прямому сообщению", a.contactMemberIds.containsKey("A>B"))
        n.wire.clear()
        n["A"].service.sendText(g, "ответ A")
        assertTrue(n.wire.any { it.first == "A" && it.second == "B" })
    }

    @Test fun `a forwarded copy never creates a link`() = runBlocking {
        val (n, g) = group("A", "B", "C", mesh = false)
        n["A"].service.sendText(g, "через X")        // C получает от X, а не от A
        val c = n["C"].repo.getGroup(g)!!
        assertEquals(setOf("C>X"), c.contactMemberIds.keys)
    }

    @Test fun `linking rules - self, unknown member, favorites and a contact already used`() = runBlocking {
        val (n, g) = group("A", "B", "C", mesh = false)
        val a = n["A"]; val grp = a.repo.getGroup(g)!!
        val b = grp.roster.first { it.name == "B" }.memberId; val c = grp.roster.first { it.name == "C" }.memberId
        fun fails(block: suspend () -> Unit) = runBlocking { runCatching { block() }.exceptionOrNull() is GroupException }
        a.contacts.add("A>fav", "Избранное", self = true)
        assertTrue(fails { a.service.bindMember(g, grp.selfMemberId, "A>B") })
        assertTrue(fails { a.service.bindMember(g, "00000000-0000-0000-0000-000000000000", "A>B") })
        assertTrue(fails { a.service.bindMember(g, b, "A>fav") })
        assertTrue(fails { a.service.bindMember(g, b, "A>nobody") })
        a.service.bindMember(g, b, "A>B")
        assertTrue("контакт уже занят другим участником", fails { a.service.bindMember(g, c, "A>B") })
        a.service.unbindMember(g, b)
        assertFalse(a.repo.getGroup(g)!!.contactMemberIds.containsKey("A>B"))
    }

    @Test fun `nobody linked - sending is refused with a clear message`() = runBlocking {
        val (n, g) = group("A", "B", "C", mesh = false)
        n["A"].service.unbindMember(g, n["A"].repo.getGroup(g)!!.creatorMemberId)
        assertTrue(runCatching { n["A"].service.sendText(g, "x") }.exceptionOrNull() is GroupException)
    }

    // ---------- «помощь пересылкой» (прямой BLE: привязан, но вне зоны автора) ----------

    private suspend fun meshGroup(assist: Boolean): Pair<GroupNet, String> {
        val n = GroupNet(listOf("X", "A", "B"), assist = assist)
        val g = n["X"].service.createGroup("Г", listOf("X>A", "X>B"))
        n["A"].service.acceptInvite(g.groupId); n["B"].service.acceptInvite(g.groupId); n.bindAll(g.groupId)
        return n to g.groupId
    }

    @Test fun `author cannot reach a bound member but a common one can - assisted relay delivers through him`() = runBlocking {
        val (n, g) = meshGroup(assist = true)
        n.blocked += ("A" to "B"); n.wire.clear()
        val m = n["A"].service.sendText(g, "через X")
        assertEquals(listOf("через X"), n.got("B", g))
        assertEquals("A→X, помощь A→X, X→B", 3, n.wire.size)
        assertEquals(DeliveryState.PENDING, n["A"].repo.getDelivery(m.id, "A>B")!!.state)
        n.blocked.clear(); n.tick(3_600_000)
        assertEquals("копия от автора напрямую не создаёт дубликата", 1, n.got("B", g).size)
        assertEquals(com.ramka.domain.model.MessageStatus.DELIVERED, n["A"].repo.getMessage(m.id)!!.status)
    }

    @Test fun `without assisted relay a bound member out of the author's reach waits for the direct link`() = runBlocking {
        val (n, g) = meshGroup(assist = false)
        n.blocked += ("A" to "B")
        n["A"].service.sendText(g, "ждать")
        assertTrue(n.got("B", g).isEmpty())
        n.blocked.clear(); n.tick(3_600_000)
        assertEquals(listOf("ждать"), n.got("B", g))
    }

    @Test fun `assisted relay stays silent when nobody was reached`() = runBlocking {
        val (n, g) = meshGroup(assist = true)
        n.online["X"] = false; n.online["B"] = false; n.wire.clear()
        n["A"].service.sendText(g, "в пустоту")
        assertTrue(n.wire.isEmpty())
    }

    @Test fun `assisted relay is sent once per message, not on every retry`() = runBlocking {
        val (n, g) = meshGroup(assist = true)
        n.blocked += ("A" to "B"); n["A"].service.sendText(g, "раз"); val after = n.wire.size
        repeat(3) { n.tick(3_600_000) }
        assertEquals("повторные попытки A→B (неудачные) не порождают новой помощи", after, n.wire.size)
    }

    @Test fun `forwarding does not loop - each member gets one copy even with assisted relay`() = runBlocking {
        val (n, g) = meshGroup(assist = true)
        n.blocked += ("A" to "B"); n["A"].service.sendText(g, "x")
        n.tick(1_000); n.tick(3_600_000)
        listOf("X", "B").forEach { assertEquals(1, n.got(it, g).size) }
    }
}
