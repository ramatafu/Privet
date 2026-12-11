package com.ramka.domain.group

import com.ramka.domain.model.AppMessage
import com.ramka.domain.model.MessageStatus
import com.ramka.domain.model.OutboxPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Создание группы, добавление участников, отправка и приём сообщений, ретрансляция через создателя, офлайн, выход. Без реального транспорта. */
class GroupRepositoryTest {

    /** [mesh] = true: все участники связаны друг с другом (прямая рассылка); false: связаны только с создателем («звезда»). */
    private suspend fun joined(net: GroupNet = GroupNet(listOf("X", "A", "B")), mesh: Boolean = true): Pair<GroupNet, String> {
        val g = net["X"].service.createGroup("Семья", listOf("X>A", "X>B"))
        net["A"].service.acceptInvite(g.groupId); net["B"].service.acceptInvite(g.groupId)
        if (mesh) net.bindAll(g.groupId)
        return net to g.groupId
    }

    private suspend fun texts(n: GroupNet, who: String, g: String) = n[who].repo.messages.value.filter { it.groupId == g }.map { it.text }

    @Test fun `creator message reaches every member, decrypted, and shows as delivered after acks`() = runBlocking {
        val (n, g) = joined()
        val m = n["X"].service.sendText(g, "Всем привет")
        assertEquals(MessageStatus.DELIVERED, n["X"].repo.getMessage(m.id)!!.status)
        assertEquals(listOf("Всем привет"), texts(n, "A", g)); assertEquals(listOf("Всем привет"), texts(n, "B", g))
        assertTrue(n["A"].personal.isEmpty())
        val stored = n["A"].repo.messages.value.single()
        assertFalse(stored.outgoing); assertEquals(n["X"].repo.getGroup(g)!!.selfMemberId, stored.senderMemberId)
    }

    @Test fun `without direct links the message is forwarded by the common member and not back`() = runBlocking {
        val (n, g) = joined(mesh = false)
        n.wire.clear()
        n["A"].service.sendText(g, "от A")
        val hops = n.wire.filter { n["A"].cid("X") != "" && it.third.isNotEmpty() }.map { it.first to it.second }
        assertEquals("A→X и X→B, больше ничего", listOf("A" to "X", "X" to "B"), hops)
        assertEquals(listOf("от A"), texts(n, "B", g))
        assertEquals("A видит своё сообщение один раз", 1, texts(n, "A", g).size)
        assertEquals(listOf("от A"), texts(n, "X", g))
        val senderOnB = n["B"].repo.messages.value.single().senderMemberId
        assertEquals(n["A"].repo.getGroup(g)!!.selfMemberId, senderOnB)
    }

    @Test fun `member sends only to linked members`() = runBlocking {
        val (n, g) = joined(mesh = false)
        n.wire.clear(); n["B"].service.sendText(g, "x")
        assertTrue(n.wire.none { it.first == "B" && it.second == "A" })
    }

    @Test fun `duplicate delivery of the same message is stored once but acknowledged`() = runBlocking {
        val (n, g) = joined()
        val m = n["X"].service.sendText(g, "один раз")
        var acked = 0
        val dup = AppMessage.Text(m.id, GroupWire.wrap(m.encryptedPayload))
        n["A"].service.handleIncoming("A>X", dup) { acked++ }
        assertEquals(1, texts(n, "A", g).size); assertEquals(1, acked)
    }

    @Test fun `offline member gets the message later, status goes SENDING then SENT then DELIVERED`() = runBlocking {
        val (n, g) = joined(); n.online["B"] = false
        val m = n["X"].service.sendText(g, "дождись")
        assertEquals(MessageStatus.SENDING, n["X"].repo.getMessage(m.id)!!.status)
        assertEquals(listOf("дождись"), texts(n, "A", g)); assertTrue(texts(n, "B", g).isEmpty())
        n.tick(1_000) // раньше срока повтора ничего не уходит
        assertTrue(texts(n, "B", g).isEmpty())
        n.online["B"] = true; n.tick(60_000)
        assertEquals(listOf("дождись"), texts(n, "B", g))
        assertEquals(MessageStatus.DELIVERED, n["X"].repo.getMessage(m.id)!!.status)
    }

    @Test fun `LoRa style limited policy gives up after three attempts and the message becomes FAILED, retry works`() = runBlocking {
        val net = GroupNet(listOf("X", "A", "B")) { OutboxPolicy.Limited(3, 5_000) }
        val (n, g) = joined(net); n.online["B"] = false
        val m = n["X"].service.sendText(g, "потеряется")
        repeat(5) { n.tick(5_000) }
        val d = n["X"].repo.getDelivery(m.id, "X>B")!!
        assertEquals(DeliveryState.FAILED, d.state); assertEquals(3, d.attempts)
        assertEquals(MessageStatus.FAILED, n["X"].repo.getMessage(m.id)!!.status)
        n.online["B"] = true
        n["X"].service.retry(m.id)
        assertEquals(listOf("потеряется"), texts(n, "B", g))
        assertEquals(MessageStatus.DELIVERED, n["X"].repo.getMessage(m.id)!!.status)
    }

    @Test fun `offline creator without direct links - the message waits and is forwarded when the creator is back`() = runBlocking {
        val (n, g) = joined(mesh = false); n.online["X"] = false
        n["A"].service.sendText(g, "через создателя")
        assertTrue(texts(n, "B", g).isEmpty())
        n.online["X"] = true; n.tick(60_000)
        assertEquals(listOf("через создателя"), texts(n, "B", g))
    }

    @Test fun `a valid copy from a known but unlinked contact is accepted, from an unknown or self contact it is dropped`() = runBlocking {
        val (n, g) = joined()
        val m = n["X"].service.sendText(g, "секрет")
        n["A"].contacts.add("A>stranger", "stranger"); n["A"].contacts.add("A>fav", "Избранное", self = true)
        n["A"].repo.messages.value = emptyList()
        var acked = 0
        val text = AppMessage.Text(m.id, GroupWire.wrap(m.encryptedPayload))
        n["A"].service.handleIncoming("A>nobody", text) { acked++ }
        n["A"].service.handleIncoming("A>fav", text) { acked++ }
        assertTrue(texts(n, "A", g).isEmpty()); assertEquals(0, acked)
        n["A"].service.handleIncoming("A>stranger", text) { acked++ }
        assertEquals(listOf("секрет"), texts(n, "A", g)); assertEquals(1, acked)
    }

    @Test fun `message sealed with another key or for another group is dropped`() = runBlocking {
        val (n, g) = joined()
        val other = GroupNet(listOf("X", "A", "B"))
        val (n2, g2) = joined(other)
        val foreign = n2["X"].service.sendText(g2, "чужая группа")
        assertTrue(texts(n, "A", g).isEmpty())
        // подмена groupId на нашу группу при чужом ключе
        val p = GroupWire.decode(foreign.encryptedPayload) as GroupPacket.Text
        val forged = GroupWire.encodeText(0, g, 0, 0, p.sealed)
        n["A"].service.handleIncoming("A>X", AppMessage.Text(foreign.id, GroupWire.wrap(forged))) {}
        assertTrue(texts(n, "A", g).isEmpty())
    }

    @Test fun `unknown sender member id is dropped`() = runBlocking {
        val (n, g) = joined()
        val key = n["X"].keys.getKey(g, 0)!!
        val id = "33333333-3333-3333-3333-333333333333"
        val packet = GroupMessageCodec(TestCipher()).seal(g, 0, key, id, "44444444-4444-4444-4444-444444444444", "от призрака")
        n["A"].service.handleIncoming("A>X", AppMessage.Text(id, GroupWire.wrap(packet))) {}
        assertTrue(texts(n, "A", g).isEmpty())
    }

    @Test fun `leaving deletes the group, messages, queue and key locally and notifies nobody`() = runBlocking {
        val (n, g) = joined()
        n["X"].service.sendText(g, "до ухода")
        n.wire.clear()
        n["A"].service.leaveGroup(g)
        assertNull(n["A"].repo.getGroup(g)); assertNull(n["A"].keys.getKey(g, 0))
        assertTrue(n["A"].repo.messages.value.isEmpty() && n["A"].repo.deliveries.value.isEmpty())
        assertTrue("никаких уведомлений участникам", n.wire.isEmpty())
        // остальные группу сохранили; сообщение, пришедшее ушедшему, просто отбрасывается
        n["X"].service.sendText(g, "после ухода A")
        assertTrue(texts(n, "A", g).isEmpty()); assertTrue("после ухода A сообщение у B есть", texts(n, "B", g).contains("после ухода A"))
    }

    @Test fun `message length and empty text are validated`() = runBlocking {
        val (n, g) = joined()
        fun fails(t: String) = runBlocking { runCatching { n["X"].service.sendText(g, t) }.exceptionOrNull() is GroupException }
        assertTrue(fails("   ")); assertTrue(fails("я".repeat(GroupWire.MAX_TEXT_BYTES))) // 2 байта на символ
        assertNotNull(n["X"].service.sendText(g, "я".repeat(GroupWire.MAX_TEXT_BYTES / 2)))
        assertTrue(runCatching { n["X"].service.sendText("00000000-0000-0000-0000-000000000000", "x") }.exceptionOrNull() is GroupException)
    }

    @Test fun `stored ciphertext does not contain the plain text`() = runBlocking {
        val (n, g) = joined()
        val m = n["A"].service.sendText(g, "супер-секретная-фраза")
        assertFalse(String(m.encryptedPayload, Charsets.UTF_8).contains("секретная"))
        assertFalse(String(m.encryptedPayload, Charsets.ISO_8859_1).contains("sekret"))
    }

    @Test fun `ack for an unknown message or contact is ignored`() = runBlocking {
        val (n, g) = joined()
        n["X"].service.onDeliveredAck("X>A", "55555555-5555-5555-5555-555555555555")
        n["X"].service.onDeliveredAck("X>nobody", "55555555-5555-5555-5555-555555555555")
        assertTrue(n["X"].repo.messages.value.none { it.groupId == g })
    }

    // ---------- чат группы как личный чат: «удалить у меня» и непрочитанные ----------

    @Test fun `delete for me removes the message and its queue, the others keep theirs`() = runBlocking {
        val (n, g) = joined(); n.online["B"] = false
        val m = n["A"].service.sendText(g, "уберу у себя")
        assertTrue(n["A"].repo.deliveriesOf(m.id).isNotEmpty())
        n["A"].service.deleteMessageLocally(m.id)
        assertNull(n["A"].repo.getMessage(m.id)); assertTrue(n["A"].repo.deliveriesOf(m.id).isEmpty())
        assertEquals("у других сообщение остаётся", listOf("уберу у себя"), texts(n, "X", g))
        n.online["B"] = true; n.tick(3_600_000)
        assertTrue("после удаления у себя повторов нет", texts(n, "B", g).isEmpty())
    }

    @Test fun `deleting an unknown message is harmless`() = runBlocking {
        val (n, g) = joined()
        n["A"].service.deleteMessageLocally("77777777-7777-7777-7777-777777777777")
        assertTrue(n["A"].repo.getGroup(g) != null)
    }

    @Test fun `unread counter goes up and is reset when the chat is read`() = runBlocking {
        val (n, g) = joined()
        n["A"].repo.incrementUnread(g); n["A"].repo.incrementUnread(g)
        assertEquals(2, n["A"].repo.getGroup(g)!!.unreadCount)
        n["A"].service.markRead(g)
        assertEquals(0, n["A"].repo.getGroup(g)!!.unreadCount)
    }

    @Test fun `incoming text callback fires once per new message and not for duplicates`() = runBlocking {
        val (n, g) = joined()
        val seen = ArrayList<String>()
        n["A"].service = GroupService(n["A"].repo, n["A"].contacts, n["A"].keys, TestCipher(), send = { _, _ -> true }, onIncomingText = { seen += it.text })
        val m = n["X"].service.sendText(g, "раз")
        assertEquals(listOf("раз"), seen)
        n["A"].service.handleIncoming("A>X", AppMessage.Text(m.id, GroupWire.wrap(m.encryptedPayload))) {}  // дубликат
        assertEquals(listOf("раз"), seen)
        n["X"].service.sendText(g, "два")
        assertEquals(listOf("раз", "два"), seen)
    }
}
