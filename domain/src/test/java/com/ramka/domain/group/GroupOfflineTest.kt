package com.ramka.domain.group

import com.ramka.domain.model.MessageStatus
import com.ramka.domain.model.OutboxPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Участник был офлайн и появился в сети: получает накопленное, остальные при этом не страдают. */
class GroupOfflineTest {

    private suspend fun group(net: GroupNet = GroupNet(listOf("X", "A", "B", "C"))): Pair<GroupNet, String> {
        val g = net["X"].service.createGroup("Г", listOf("X>A", "X>B", "X>C"))
        listOf("A", "B", "C").forEach { net[it].service.acceptInvite(g.groupId) }
        net.bindAll(g.groupId)
        return net to g.groupId
    }

    private fun GroupNet.texts(who: String, g: String) = this[who].repo.messages.value.filter { it.groupId == g }.sortedBy { it.timestamp }.map { it.text }

    @Test fun `member comes online and receives everything that piled up, in order, once`() = runBlocking {
        val (n, g) = group(); n.online["C"] = false
        n["X"].service.sendText(g, "раз"); n.clock += 10; n["A"].service.sendText(g, "два"); n.clock += 10; n["B"].service.sendText(g, "три")
        assertTrue(n.texts("C", g).isEmpty())
        n.online["C"] = true
        n.tick(3_600_000)
        assertEquals(listOf("раз", "два", "три"), n.texts("C", g))
        n.tick(3_600_000); n.tick(3_600_000) // повторов не будет
        assertEquals(3, n.texts("C", g).size)
        assertTrue(n["X"].repo.messages.value.filter { it.outgoing }.all { it.status == MessageStatus.DELIVERED })
    }

    @Test fun `others get messages immediately while one member is offline`() = runBlocking {
        val (n, g) = group(); n.online["C"] = false
        n["A"].service.sendText(g, "срочно")
        assertEquals(listOf("срочно"), n.texts("B", g)); assertEquals(listOf("срочно"), n.texts("X", g))
    }

    @Test fun `while a member is offline the sender does not hammer the network, retries back off`() = runBlocking {
        val (n, g) = group(); n.online["C"] = false
        val m = n["A"].service.sendText(g, "ждём")
        val first = n["A"].repo.getDelivery(m.id, "A>C")!!
        assertEquals(1, first.attempts)
        n.tick(1_000); n.tick(1_000)
        assertEquals("до срока повтора попыток не прибавилось", 1, n["A"].repo.getDelivery(m.id, "A>C")!!.attempts)
        n.tick(60_000)
        assertEquals(2, n["A"].repo.getDelivery(m.id, "A>C")!!.attempts)
        n.online["C"] = true; n.tick(3_600_000)
        assertEquals(listOf("ждём"), n.texts("C", g))
    }

    @Test fun `messages written while the sender itself was offline go out when it is back`() = runBlocking {
        val (n, g) = group(); n.online["B"] = false
        n["B"].service.sendText(g, "из подвала")
        listOf("X", "A", "C").forEach { assertTrue(n.texts(it, g).isEmpty()) }
        n.online["B"] = true; n.tick(3_600_000)
        listOf("X", "A", "C").forEach { assertEquals(listOf("из подвала"), n.texts(it, g)) }
    }

    @Test fun `two members offline at different times each get only what they are due`() = runBlocking {
        val (n, g) = group()
        n.online["A"] = false; n["X"].service.sendText(g, "1"); n.clock += 1_000
        n.online["A"] = true; n.online["C"] = false; n["X"].service.sendText(g, "2")
        n.tick(3_600_000); n.online["C"] = true; n.tick(3_600_000)
        assertEquals(listOf("1", "2"), n.texts("A", g)); assertEquals(listOf("1", "2"), n.texts("C", g))
    }

    @Test fun `LoRa policy - three attempts, then FAILED for the absent one only, manual retry delivers`() = runBlocking {
        val net = GroupNet(listOf("X", "A", "B", "C")) { OutboxPolicy.Limited(3, 5_000) }
        val (n, g) = group(net); n.online["C"] = false
        val m = n["A"].service.sendText(g, "может дойти")
        repeat(4) { n.tick(5_000) }
        val states = n["A"].repo.deliveriesOf(m.id).associate { it.contactId to it.state }
        assertEquals(DeliveryState.FAILED, states["A>C"]); assertEquals(DeliveryState.ACKED, states["A>B"]); assertEquals(DeliveryState.ACKED, states["A>X"])
        n.online["C"] = true
        n["A"].service.retry(m.id)
        assertEquals(listOf("может дойти"), n.texts("C", g))
        assertEquals(MessageStatus.DELIVERED, n["A"].repo.getMessage(m.id)!!.status)
    }

    @Test fun `a member who was offline also catches up on messages relayed by others`() = runBlocking {
        val net = GroupNet(listOf("X", "A", "B"))
        val g = net["X"].service.createGroup("Г", listOf("X>A", "X>B")).groupId
        net["A"].service.acceptInvite(g); net["B"].service.acceptInvite(g) // связей между A и B нет: только через X
        net.online["B"] = false
        net["A"].service.sendText(g, "для B через X")
        net.online["B"] = true; net.tick(3_600_000)
        assertEquals(listOf("для B через X"), net.texts("B", g))
    }

    @Test fun `a late message takes its place by the sender's time, not the arrival time`() = runBlocking {
        val (n, g) = group(); n.online["C"] = false
        n["X"].service.sendText(g, "первое"); n.clock += 5_000
        n["A"].service.sendText(g, "второе"); n.clock += 5_000
        n.online["C"] = true; n.tick(3_600_000)
        n["B"].service.sendText(g, "третье")
        assertEquals(listOf("первое", "второе", "третье"), n.texts("C", g))
    }

    @Test fun `a sender clock in the future cannot pin a message below newer ones`() = runBlocking {
        val (n, g) = group()
        val key = n["X"].keys.getKey(g, 0)!!; val grp = n["A"].repo.getGroup(g)!!
        val id = "66666666-6666-6666-6666-666666666666"
        val packet = GroupMessageCodec(TestCipher()).seal(g, 0, key, id, grp.roster.first { it.name == "B" }.memberId, "из будущего", n.clock + 10_000_000_000L)
        n["A"].service.handleIncoming("A>X", com.ramka.domain.model.AppMessage.Text(id, GroupWire.wrap(packet))) {}
        assertTrue(n["A"].repo.getMessage(id)!!.timestamp <= n.clock)
    }

    @Test fun `a packet sent into a connection the peer closed unread is sent again when no acknowledgement comes`() = runBlocking {
        val net = GroupNet(listOf("X", "A", "B"), ackTimeout = 15_000)
        val g = net["X"].service.createGroup("Г", listOf("X>A", "X>B")).groupId
        net["A"].service.acceptInvite(g); net["B"].service.acceptInvite(g); net.bindAll(g)
        net.dropAcks = true                                   // пакет «ушёл», но получатель его не прочитал: подтверждения нет
        val m = net["X"].service.sendText(g, "потерялось")
        net.dropAcks = false
        assertEquals(com.ramka.domain.group.DeliveryState.SENT, net["X"].repo.getDelivery(m.id, "X>A")!!.state)
        net.tick(14_000); assertEquals("раньше срока повторов нет", 1, net["X"].repo.getDelivery(m.id, "X>A")!!.attempts)
        net.tick(2_000)
        assertEquals(com.ramka.domain.group.DeliveryState.ACKED, net["X"].repo.getDelivery(m.id, "X>A")!!.state)
        assertEquals("дубликат у получателя не создан", 1, net.texts("A", g).size)
    }

    @Test fun `resends stop after a few tries - a silent peer does not get an endless stream`() = runBlocking {
        val net = GroupNet(listOf("X", "A", "B"), ackTimeout = 10_000)
        val g = net["X"].service.createGroup("Г", listOf("X>A", "X>B")).groupId
        net["A"].service.acceptInvite(g); net["B"].service.acceptInvite(g); net.bindAll(g)
        net.dropAcks = true
        val m = net["X"].service.sendText(g, "молчун")
        repeat(10) { net.tick(10_000) }
        assertEquals(4, net["X"].repo.getDelivery(m.id, "X>A")!!.attempts)
    }

    @Test fun `with acknowledgement timeout off nothing is resent`() = runBlocking {
        val net = GroupNet(listOf("X", "A", "B"))
        val g = net["X"].service.createGroup("Г", listOf("X>A", "X>B")).groupId
        net["A"].service.acceptInvite(g); net["B"].service.acceptInvite(g); net.bindAll(g)
        net.dropAcks = true
        val m = net["X"].service.sendText(g, "один раз")
        repeat(5) { net.tick(3_600_000) }
        assertEquals(1, net["X"].repo.getDelivery(m.id, "X>A")!!.attempts)
    }
}
