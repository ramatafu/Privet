package com.ramka.network.ble

import com.ramka.domain.model.MessageStatus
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

/** Личные сообщения через DirectBleLink: настоящие SendMessage/ProcessOutbox/HandleIncomingText поверх мок-GATT, без Wi-Fi и ноды. */
class DirectBleChatTest {
    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private suspend fun <T> until(block: suspend () -> T?): T = withTimeout(8_000) { var r = block(); while (r == null || r == false) { delay(10); r = block() }; r }

    private class Duo(val air: FakeBleAir, val a: Node, val b: Node, val scope: CoroutineScope) {
        fun close() { a.phone.link.stop(); b.phone.link.stop(); scope.cancel() }
    }
    private suspend fun duo(chunk: Int = 200, ttl: Long = 30_000L): Duo {
        val sc = scope(); val air = FakeBleAir()
        val a = Node("A", air, sc, chunk, sightingTtlMs = ttl); val b = Node("B", air, sc, chunk, sightingTtlMs = ttl)
        a.know(b); b.know(a)
        a.phone.link.start(); b.phone.link.start()
        return Duo(air, a, b, sc)
    }
    private suspend fun Duo.scanA() { a.phone.link.startScan(10_000); until { a.phone.link.nearby.value.firstOrNull { it.deviceId == "B" } } }

    @Test fun `a message goes over Bluetooth, gets SENT then DELIVERED by the ack on the same connection`() = runBlocking {
        val d = duo(); d.scanA(); assertTrue(d.a.phone.link.connect("B"))
        val m = d.a.send(d.a.cid(d.b), "привет по Bluetooth")
        until { d.b.incomingTexts().firstOrNull() }
        assertEquals(listOf("привет по Bluetooth"), d.b.incomingTexts())
        until { d.a.status(m.localId) == MessageStatus.DELIVERED }
        assertTrue("очередь пуста", d.a.outbox.entries.isEmpty())
        d.close()
    }

    @Test fun `the receiver can answer over the very same connection`() = runBlocking {
        val d = duo(); d.scanA(); d.a.phone.link.connect("B")
        d.a.send(d.a.cid(d.b), "ты тут?"); until { d.b.incomingTexts().firstOrNull() }
        val reply = d.b.send(d.b.cid(d.a), "тут")
        fun dump() = "A.in=${d.a.incomingTexts()} B.in=${d.b.incomingTexts()} replyStatus=${d.b.status(reply.localId)} outboxB=${d.b.outbox.entries.size} peersA=${d.a.phone.link.peers.value.size} peersB=${d.b.phone.link.peers.value.size}"
        try { until { d.a.incomingTexts().firstOrNull() } } catch (e: Exception) { throw AssertionError("ответ не дошёл: " + dump()) }
        assertEquals(listOf("тут"), d.a.incomingTexts())
        try { until { d.b.status(reply.localId) == MessageStatus.DELIVERED } } catch (e: Exception) { throw AssertionError("нет подтверждения: " + dump()) }
        assertEquals("новых соединений не открывалось", 1, d.a.phone.radio.connectAttempts.get() + d.b.phone.radio.connectAttempts.get())
        d.close()
    }

    @Test fun `without a connection the contact nearby is connected to automatically`() = runBlocking {
        val d = duo(); d.scanA()
        val m = d.a.send(d.a.cid(d.b), "сам подключусь")
        until { d.b.incomingTexts().firstOrNull() }
        until { d.a.status(m.localId) == MessageStatus.DELIVERED }
        d.close()
    }

    @Test fun `out of range - the message waits in the outbox, and goes out when the phones meet again`() = runBlocking {
        val d = duo(ttl = 200); d.air.moveApart("A", "B")
        val m = d.a.send(d.a.cid(d.b), "до встречи")
        assertEquals(MessageStatus.SENDING, d.a.status(m.localId)); assertEquals(1, d.a.outbox.entries.size)
        delay(300)
        d.air.moveTogether("A", "B")               // встретились
        d.a.phone.link.startScan(10_000)           // обнаружение → onContactSeen → «повторить очередь» (как ConnectionRestoredResender)
        until { d.b.incomingTexts().firstOrNull() }
        assertEquals(listOf("до встречи"), d.b.incomingTexts())
        until { d.a.status(m.localId) == MessageStatus.DELIVERED && d.a.outbox.entries.isEmpty() }
        d.close()
    }

    @Test fun `background scan finds the contact by itself, no button needed`() = runBlocking {
        val sc = scope(); val air = FakeBleAir()
        val a = Node("A", air, sc, autoScanMs = 100); val b = Node("B", air, sc); a.know(b); b.know(a)
        air.blocked += ("A" to "B"); a.phone.link.start(); b.phone.link.start()
        val m = a.send(a.cid(b), "найди меня")
        assertEquals(MessageStatus.SENDING, a.status(m.localId))
        air.blocked.clear()
        until { b.incomingTexts().firstOrNull() }
        until { a.status(m.localId) == MessageStatus.DELIVERED }
        a.phone.link.stop(); b.phone.link.stop(); sc.cancel()
    }

    @Test fun `a dropped connection is restored and the queued message is delivered`() = runBlocking {
        val d = duo(); d.scanA(); d.a.phone.link.connect("B")
        d.a.phone.radio.dropAll()
        val m = d.a.send(d.a.cid(d.b), "после обрыва")
        until { d.b.incomingTexts().firstOrNull() }
        until { d.a.status(m.localId) == MessageStatus.DELIVERED }
        assertEquals(listOf("после обрыва"), d.b.incomingTexts())
        d.close()
    }

    @Test fun `a long message is delivered whole and every GATT frame fits the MTU`() = runBlocking {
        val d = duo(chunk = 100); d.scanA(); d.a.phone.link.connect("B")
        val text = "Длинное сообщение. ".repeat(40)
        d.a.send(d.a.cid(d.b), text)
        until { d.b.incomingTexts().firstOrNull() }
        assertEquals(text, d.b.incomingTexts().single())
        assertTrue(d.a.phone.radio.sentChunks.size > 10 && d.a.phone.radio.sentChunks.all { it.size <= 100 })
        d.close()
    }

    @Test fun `the same packet delivered twice is stored once and acknowledged`() = runBlocking {
        val d = duo(); d.scanA(); d.a.phone.link.connect("B")
        val m = d.a.send(d.a.cid(d.b), "один раз")
        until { d.b.incomingTexts().firstOrNull() }
        val packet = com.ramka.domain.model.AppMessage.Text(m.localId, "один раз").encode()
        assertTrue(d.a.attempt(d.a.cid(d.b), packet)); assertTrue(d.a.attempt(d.a.cid(d.b), packet)); delay(300)
        assertEquals(1, d.b.incomingTexts().size)
        d.close()
    }

    @Test fun `a stranger nearby gets nothing and cannot inject messages`() = runBlocking {
        val sc = scope(); val air = FakeBleAir()
        val a = Node("A", air, sc); val e = Node("E", air, sc); a.phone.link.start(); e.phone.link.start()
        e.know(a)                                   // E знает A, но A не знает E → рукопожатие E отклонено
        e.phone.link.startScan(10_000); until { e.phone.link.nearby.value.firstOrNull() }
        assertFalse(e.phone.link.connect("A"))
        e.send(e.cid(a), "спам")
        delay(300)
        assertTrue(a.incomingTexts().isEmpty())
        a.phone.link.stop(); e.phone.link.stop(); sc.cancel()
    }
}
