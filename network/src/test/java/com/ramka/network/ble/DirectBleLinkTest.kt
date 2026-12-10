package com.ramka.network.ble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** DirectBleLink без железа: мок GATT-сервера и клиента ([FakeBleAir]), настоящие Noise IK и сессия. */
class DirectBleLinkTest {

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private suspend fun <T> until(what: String = "условие", block: suspend () -> T?): T = withTimeout(6_000) { var r = block(); while (r == null || r == false) { delay(10); r = block() }; r }

    /** Два телефона, знающие друг друга; оба включены, A просканировал и видит B. */
    private class Pair2(val air: FakeBleAir, val a: Phone, val b: Phone, val scope: CoroutineScope)
    private suspend fun pair(chunk: Int = 200, aKnowsB: Boolean = true, bKnowsA: Boolean = true): Pair2 {
        val sc = scope(); val air = FakeBleAir()
        val a = Phone("A", air, sc, chunk); val b = Phone("B", air, sc, chunk)
        if (aKnowsB) a.know(b); if (bKnowsA) b.know(a)
        assertTrue(a.link.start()); assertTrue(b.link.start())
        a.link.startScan(10_000)
        until { a.link.nearby.value.firstOrNull { it.deviceId == "B" } }
        return Pair2(air, a, b, sc)
    }
    private suspend fun Pair2.connected() { assertTrue(a.link.connect("B")); until { b.link.peers.value.firstOrNull() } }
    private fun Pair2.close() { a.link.stop(); b.link.stop(); scope.cancel() }
    private fun Phone.collect(sc: CoroutineScope) { link.incoming.onEach { received += (it.first.joinToString("") { b -> "%02x".format(b) }) to it.second }.launchIn(sc) }

    @Test fun `phone advertises a Privet-XXXX name and a tag only its contacts can recognise`() = runBlocking {
        val p = pair()
        val name = p.b.radio.advertisedName!!
        assertTrue(Regex("Privet-[0-9A-F]{4}").matches(name))
        assertTrue(BleTag.matches(p.b.radio.advertisedTag!!, p.b.staticPublic, System.currentTimeMillis()))
        assertFalse(BleTag.matches(p.b.radio.advertisedTag!!, p.a.staticPublic, System.currentTimeMillis()))
        p.close()
    }

    @Test fun `scan shows a known contact by alias and a stranger as Privet-XXXX`() = runBlocking {
        val sc = scope(); val air = FakeBleAir()
        val a = Phone("A", air, sc); val b = Phone("B", air, sc); val c = Phone("C", air, sc)
        a.know(b, alias = "Боб")
        b.link.start(); c.link.start(); a.link.start(); a.link.startScan(10_000)
        until { a.link.nearby.value.size == 2 }
        val byId = a.link.nearby.value.associateBy { it.deviceId }
        assertEquals("Боб", byId["B"]!!.name); assertNotNull(byId["B"]!!.contact)
        assertTrue(byId["C"]!!.name.startsWith("Privet-")); assertNull(byId["C"]!!.contact)
        a.link.stop(); b.link.stop(); c.link.stop(); sc.cancel()
    }

    @Test fun `a stranger cannot be connected to - contacts are never created over Bluetooth`() = runBlocking {
        val sc = scope(); val air = FakeBleAir()
        val a = Phone("A", air, sc); val c = Phone("C", air, sc)
        a.link.start(); c.link.start(); a.link.startScan(10_000)
        until { a.link.nearby.value.firstOrNull() }
        assertFalse(a.link.connect("C"))
        assertEquals(BleError.NOT_A_CONTACT, a.link.error.value)
        assertEquals(0, a.radio.connectAttempts.get()); assertTrue(a.contacts.isEmpty())
        a.link.stop(); c.link.stop(); sc.cancel()
    }

    @Test fun `connect runs the Noise IK handshake and both sides see each other, roles are client and server`() = runBlocking {
        val p = pair(); p.connected()
        val onA = p.a.link.peers.value.single(); val onB = p.b.link.peers.value.single()
        assertArrayEquals(p.b.staticPublic, onA.staticPublic); assertArrayEquals(p.a.staticPublic, onB.staticPublic)
        assertTrue(onA.weInitiated); assertFalse(onB.weInitiated)
        assertTrue(p.a.link.isConnected(p.b.staticPublic) && p.b.link.isConnected(p.a.staticPublic))
        until { p.a.connectedEvents.size == 1 && p.b.connectedEvents.size == 1 } // каждая сторона получает «подключён» ровно один раз
        p.close()
    }

    @Test fun `packets travel both ways over the same connection`() = runBlocking {
        val p = pair(); p.a.collect(p.scope); p.b.collect(p.scope); p.connected()
        assertTrue(p.a.link.send(p.b.staticPublic, "привет от A".toByteArray()))
        assertTrue(p.b.link.send(p.a.staticPublic, "привет от B".toByteArray()))
        until { p.b.received.firstOrNull() }; until { p.a.received.firstOrNull() }
        assertEquals("привет от A", String(p.b.received.single().second)); assertEquals("привет от B", String(p.a.received.single().second))
        assertEquals(1, p.b.radio.clientPipes.size + p.a.radio.clientPipes.size) // одно соединение на двоих
        p.close()
    }

    @Test fun `a long message is cut into GATT frames no larger than the MTU limit and arrives whole`() = runBlocking {
        val p = pair(chunk = 200); p.b.collect(p.scope); p.connected()
        val big = ByteArray(2500) { (it % 251).toByte() }
        assertTrue(p.a.link.send(p.b.staticPublic, big))
        until { p.b.received.firstOrNull() }
        assertArrayEquals(big, p.b.received.single().second)
        assertTrue(p.a.radio.sentChunks.size > 10 && p.a.radio.sentChunks.all { it.size <= 200 })
        p.close()
    }

    @Test fun `works with a tiny negotiated MTU`() = runBlocking {
        val p = pair(chunk = 23); p.b.collect(p.scope); p.connected()
        assertTrue(p.a.link.send(p.b.staticPublic, ByteArray(300) { 5 }))
        until { p.b.received.firstOrNull() }
        assertEquals(300, p.b.received.single().second.size)
        assertTrue((p.a.radio.sentChunks + p.b.radio.sentChunks).all { it.size <= 23 })
        p.close()
    }

    @Test fun `ciphertext on the air does not contain the plain text`() = runBlocking {
        val p = pair(); p.b.collect(p.scope); p.connected()
        p.a.link.send(p.b.staticPublic, "очень-секретная-строка-12345".toByteArray())
        until { p.b.received.firstOrNull() }
        val air = p.a.radio.sentChunks.fold(ByteArray(0)) { acc, c -> acc + c }
        assertFalse(String(air, Charsets.ISO_8859_1).contains("12345") || String(air, Charsets.UTF_8).contains("секретная"))
        p.close()
    }

    @Test fun `someone who has us not as a contact is rejected by the handshake`() = runBlocking {
        val p = pair(bKnowsA = false)
        assertFalse(p.a.link.connect("B"))
        assertEquals(BleError.HANDSHAKE_FAILED, p.a.link.error.value)
        assertTrue(p.b.link.peers.value.isEmpty() && p.a.link.peers.value.isEmpty())
        p.close()
    }

    @Test fun `a link that drops is reconnected by the client by itself`() = runBlocking {
        val p = pair(); p.b.collect(p.scope); p.connected()
        p.a.radio.dropAll()
        until { if (p.a.link.peers.value.isEmpty()) true else null }
        until { p.a.link.peers.value.firstOrNull() }; until { p.b.link.peers.value.firstOrNull() }
        assertTrue(p.a.link.send(p.b.staticPublic, "после обрыва".toByteArray()))
        until { p.b.received.firstOrNull() }
        assertEquals("после обрыва", String(p.b.received.single().second))
        p.close()
    }

    @Test fun `reconnect gives up after three attempts and reports the loss`() = runBlocking {
        val p = pair(); p.connected()
        val before = p.a.radio.connectAttempts.get()
        p.air.blocked += ("A" to "B") // вышли из зоны
        p.a.radio.dropAll()
        until { p.a.link.error.value }
        assertEquals(BleError.LOST, p.a.link.error.value)
        assertEquals(3, p.a.radio.connectAttempts.get() - before)
        assertTrue(p.a.link.peers.value.isEmpty() && !p.a.link.connecting.value)
        p.close()
    }

    @Test fun `refused connection is tried three times then reported`() = runBlocking {
        val p = pair(); p.b.radio.refuseConnections = true
        assertFalse(p.a.link.connect("B"))
        assertEquals(3, p.a.radio.connectAttempts.get()); assertEquals(BleError.CONNECT_FAILED, p.a.link.error.value)
        p.close()
    }

    @Test fun `a user disconnect is final - no reconnect`() = runBlocking {
        val p = pair(); p.connected()
        p.a.link.disconnect(p.b.staticPublic)
        delay(400)
        assertTrue(p.a.link.peers.value.isEmpty()); assertEquals(1, p.a.radio.connectAttempts.get())
        p.close()
    }

    @Test fun `at most two connections at once - the oldest is closed`() = runBlocking {
        val sc = scope(); val air = FakeBleAir()
        val a = Phone("A", air, sc); val others = listOf("B", "C", "D").map { Phone(it, air, sc) }
        others.forEach { a.know(it); it.know(a); it.link.start() }
        a.link.start(); a.link.startScan(10_000)
        until { a.link.nearby.value.size == 3 }
        assertTrue(a.link.connect("B")); delay(20); assertTrue(a.link.connect("C")); delay(20); assertTrue(a.link.connect("D"))
        until { if (a.link.peers.value.size == 2) true else null }
        assertEquals(setOf("C", "D"), a.link.peers.value.map { it.deviceId }.toSet())
        a.link.stop(); others.forEach { it.link.stop() }; sc.cancel()
    }

    @Test fun `two phones connecting to each other at once end up with exactly one session`() = runBlocking {
        val p = pair(); p.b.link.startScan(10_000); until { p.b.link.nearby.value.firstOrNull { it.deviceId == "A" } }
        val x = p.scope.async { p.a.link.connect("B") }; val y = p.scope.async { p.b.link.connect("A") }
        x.await(); y.await(); delay(300)
        assertEquals(1, p.a.link.peers.value.size); assertEquals(1, p.b.link.peers.value.size)
        val initA = p.a.link.peers.value.single().weInitiated; val initB = p.b.link.peers.value.single().weInitiated
        assertTrue("одна и та же сессия с двух сторон: клиент ровно один", initA != initB)
        p.a.collect(p.scope); p.b.collect(p.scope)
        assertTrue(p.a.link.send(p.b.staticPublic, "x".toByteArray())); until { p.b.received.firstOrNull() }
        p.close()
    }

    @Test fun `send without a connection connects first when the contact is nearby`() = runBlocking {
        val p = pair(); p.b.collect(p.scope)
        assertEquals(0, p.a.radio.connectAttempts.get())
        assertTrue(p.a.link.send(p.b.staticPublic, "сам подключусь".toByteArray()))
        until { p.b.received.firstOrNull() }
        assertEquals("сам подключусь", String(p.b.received.single().second))
        assertEquals(1, p.a.radio.connectAttempts.get())
        p.close()
    }

    @Test fun `send fails at once, without connecting, when the contact was not seen recently`() = runBlocking {
        val sc = scope(); val air = FakeBleAir()
        val a = Phone("A", air, sc, sightingTtlMs = 150); val b = Phone("B", air, sc); a.know(b); b.know(a)
        a.link.start(); b.link.start(); a.link.startScan(10_000)
        until { a.link.nearby.value.firstOrNull() }
        air.blocked += ("A" to "B"); delay(400) // B ушёл из зоны, обнаружение устарело
        assertFalse(a.link.send(b.staticPublic, "некому".toByteArray()))
        assertEquals(0, a.radio.connectAttempts.get())
        val unknown = Phone("Q", air, sc)
        assertFalse(a.link.send(unknown.staticPublic, "незнакомец".toByteArray()))
        a.link.stop(); b.link.stop(); sc.cancel()
    }

    @Test fun `a forged data frame closes the session`() = runBlocking {
        val p = pair(); p.connected()
        val pipe = p.a.radio.clientPipes.getValue("B")
        pipe.inject(byteArrayOf(9, 0, 1, 0x04) + ByteArray(40) { 7 }) // «данные» с мусорным шифртекстом
        until { if (p.a.link.peers.value.isEmpty() || p.b.link.peers.value.isEmpty()) true else null }
        until { if (p.b.link.peers.value.isEmpty()) true else null }
        p.close()
    }

    @Test fun `bluetooth off - start refuses with a clear error, send fails`() = runBlocking {
        val sc = scope(); val air = FakeBleAir(); val a = Phone("A", air, sc)
        a.radio.bluetoothOn = false
        assertFalse(a.link.start()); assertEquals(BleError.UNAVAILABLE, a.link.error.value); assertFalse(a.link.enabled.value)
        assertFalse(a.link.send(ByteArray(32), byteArrayOf(1)))
        sc.cancel()
    }

    @Test fun `stop closes connections and stops advertising`() = runBlocking {
        val p = pair(); p.connected()
        p.a.link.stop()
        until { if (p.b.link.peers.value.isEmpty()) true else null }
        assertTrue(p.a.link.peers.value.isEmpty() && !p.a.link.enabled.value)
        assertNull(p.a.radio.advertisedTag)
        p.b.link.stop(); p.scope.cancel()
    }

    @Test fun `journal lines carry no keys and no message text`() = runBlocking {
        val p = pair(); p.b.collect(p.scope)
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        p.a.link.events.onEach { lines += it }.launchIn(p.scope); delay(50)
        p.connected(); p.a.link.send(p.b.staticPublic, "СЕКРЕТНЫЙ-ТЕКСТ".toByteArray()); until { p.b.received.firstOrNull() }
        val all = lines.joinToString("\n")
        assertTrue(all.contains("ble-direct: подключено"))
        assertFalse(all.contains("СЕКРЕТНЫЙ")); assertFalse(all.contains(p.b.staticPublic.joinToString("") { "%02x".format(it) }))
        p.close()
    }
}
