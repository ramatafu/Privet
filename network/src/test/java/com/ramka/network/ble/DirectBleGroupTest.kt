package com.ramka.network.ble

import com.ramka.domain.group.DeliveryState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Группы (L8, прямая рассылка) поверх DirectBleLink: три и четыре участника на мок-GATT, без Wi-Fi и ноды. */
class DirectBleGroupTest {
    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private suspend fun <T> until(block: suspend () -> T?): T = withTimeout(10_000) { var r = block(); while (r == null || r == false) { delay(10); r = block() }; r }

    private class World(val air: FakeBleAir, val nodes: Map<String, Node>, val scope: CoroutineScope) {
        operator fun get(n: String) = nodes.getValue(n)
        fun close() { nodes.values.forEach { it.phone.link.stop() }; scope.cancel() }
    }

    /** Телефоны [names] знают друг друга по QR, BLE включён; поиск идёт в фоне (быстрый), чтобы очередь сама находила контакты. */
    private suspend fun world(vararg names: String, maxConnections: Int = 2): World {
        val sc = scope(); val air = FakeBleAir()
        val nodes = names.associateWith { Node(it, air, sc, maxConnections = maxConnections, sightingTtlMs = 5_000, autoScanMs = 120) }
        for (a in nodes.values) for (b in nodes.values) if (a !== b) a.know(b)
        nodes.values.forEach { it.phone.link.start() }
        return World(air, nodes, sc)
    }

    private suspend fun World.createGroup(creator: String, vararg members: String): String {
        val g = this[creator].groups.createGroup("Отряд", members.map { this[creator].cid(this[it]) })
        for (m in members) { until { this[m].groupRepo.invites.value.containsKey(g.groupId) }; this[m].groups.acceptInvite(g.groupId) }
        for (n in nodes.values) { // привязка участников к контактам по имени (в приложении — «Связать» или автоматически)
            val grp = n.groupRepo.getGroup(g.groupId) ?: continue
            for (r in grp.roster) {
                if (r.memberId == grp.selfMemberId || r.memberId in grp.contactMemberIds.values) continue
                n.contacts.all.values.firstOrNull { it.alias == r.name }?.let { n.groups.bindMember(g.groupId, r.memberId, it.localId) }
            }
        }
        return g.groupId
    }

    @Test fun `three participants - invites and messages go over Bluetooth, everyone gets everything`() = runBlocking {
        val w = world("X", "A", "B"); val g = w.createGroup("X", "A", "B")
        w["A"].groups.sendText(g, "от A")
        until { w["X"].groupTexts.contains("от A") && w["B"].groupTexts.contains("от A") }
        w["B"].groups.sendText(g, "от B")
        until { w["X"].groupTexts.contains("от B") && w["A"].groupTexts.contains("от B") }
        assertEquals(listOf("от A", "от B"), w["X"].groupTexts.sorted())
        assertTrue("личные чаты не засорены групповыми пакетами", w.nodes.values.all { it.incomingTexts().isEmpty() })
        w.close()
    }

    @Test fun `each recipient gets its own delivery and the message turns delivered when all acknowledged`() = runBlocking {
        val w = world("X", "A", "B"); val g = w.createGroup("X", "A", "B")
        val m = w["A"].groups.sendText(g, "всем")
        until { w["A"].groupRepo.deliveriesOf(m.id).all { it.state == DeliveryState.ACKED } }
        assertEquals(setOf("A>X", "A>B"), w["A"].groupRepo.deliveriesOf(m.id).map { it.contactId }.toSet())
        until { w["A"].groupRepo.getMessage(m.id)!!.status == com.ramka.domain.model.MessageStatus.DELIVERED }
        w.close()
    }

    @Test fun `a participant out of range does not hold the others up and receives the pile when he is back`() = runBlocking {
        val w = world("X", "A", "B"); val g = w.createGroup("X", "A", "B")
        w.air.moveApart("X", "B"); w.air.moveApart("A", "B")                 // B вышел из зоны
        w["X"].groups.sendText(g, "раз"); w["A"].groups.sendText(g, "два")
        until { w["A"].groupTexts.contains("раз") && w["X"].groupTexts.contains("два") }
        assertTrue(w["B"].groupTexts.isEmpty())
        w.air.moveTogether("X", "B"); w.air.moveTogether("A", "B")           // B вернулся
        until { w["B"].groupTexts.containsAll(listOf("раз", "два")) }
        assertEquals(listOf("два", "раз"), w["B"].groupTexts.sorted())
        w.close()
    }

    @Test fun `no direct Bluetooth link between two participants - the common one forwards`() = runBlocking {
        val w = world("X", "A", "B"); val g = w.createGroup("X", "A", "B")
        w.air.moveApart("A", "B")                                          // A и B не слышат друг друга, X слышит обоих
        w["A"].groups.sendText(g, "через X")
        until { w["B"].groupTexts.contains("через X") }
        assertTrue(w["X"].groupTexts.contains("через X"))
        w.close()
    }

    @Test fun `creator gone - the others keep talking over Bluetooth`() = runBlocking {
        val w = world("X", "A", "B"); val g = w.createGroup("X", "A", "B")
        w["X"].phone.link.stop(); w["X"].phone.radio.bluetoothOn = false
        w["A"].groups.sendText(g, "без создателя")
        until { w["B"].groupTexts.contains("без создателя") }
        w.close()
    }

    @Test fun `four participants with two connections each - everything still arrives, connections are reused or reopened`() = runBlocking {
        val w = world("X", "A", "B", "C", maxConnections = 2); val g = w.createGroup("X", "A", "B", "C")
        w["A"].groups.sendText(g, "из A"); w["B"].groups.sendText(g, "из B"); w["C"].groups.sendText(g, "из C")
        until { w.nodes.values.all { n -> n.groupTexts.toSet().containsAll(listOf("из A", "из B", "из C").filter { t -> !(n.name == t.last().toString()) }) } }
        assertTrue(w.nodes.values.all { it.phone.link.peers.value.size <= 2 })
        w.close()
    }

    @Test fun `ciphertext of a group message on the air does not contain the text`() = runBlocking {
        val w = world("X", "A", "B"); val g = w.createGroup("X", "A", "B")
        w["A"].groups.sendText(g, "секретнейшая-фраза-98765")
        until { w["B"].groupTexts.isNotEmpty() }
        val air = (w["A"].phone.radio.sentChunks + w["X"].phone.radio.sentChunks).fold(ByteArray(0)) { acc, c -> acc + c }
        assertFalse(String(air, Charsets.ISO_8859_1).contains("98765"))
        w.close()
    }
}
