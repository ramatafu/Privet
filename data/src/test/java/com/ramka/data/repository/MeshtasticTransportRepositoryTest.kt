package com.ramka.data.repository

import com.ramka.crypto.keys.KeyValueStore
import com.ramka.crypto.lora.LoraKeyRepository
import com.ramka.crypto.lora.LoraRole
import com.ramka.domain.lora.LoraContactDirectory
import com.ramka.domain.lora.LoraEnvelope
import com.ramka.domain.lora.LoraLimits
import com.ramka.domain.lora.RadioPacket
import com.ramka.domain.lora.RadioSendResult
import com.ramka.domain.lora.RadioState
import com.ramka.domain.lora.RadioTransport
import com.ramka.domain.model.AppMessage
import com.ramka.domain.model.Contact
import com.ramka.domain.model.KeyVerificationStatus
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshtasticTransportRepositoryTest {

    private class MemoryStore : KeyValueStore {
        private val map = HashMap<String, ByteArray>()
        override fun getBytes(key: String) = map[key]?.copyOf()
        override fun putBytes(key: String, value: ByteArray) { map[key] = value.copyOf() }
        override fun remove(key: String) { map.remove(key) }
    }

    /** Нода-заглушка: отправленные пакеты кладёт в очередь партнёра (как эфир), запоминает, что отправлено. */
    private class FakeRadio(val ownNode: String, ready: Boolean = true) : RadioTransport {
        override val state: MutableStateFlow<RadioState> =
            MutableStateFlow(if (ready) RadioState.Ready(ownNode) else RadioState.Disconnected)
        var peer: FakeRadio? = null
        var inbox = Channel<RadioPacket>(Channel.UNLIMITED)
        val sent = mutableListOf<Pair<String, ByteArray>>()
        var result: RadioSendResult = RadioSendResult.Accepted
        override val incoming: Flow<RadioPacket> get() = inbox.receiveAsFlow()

        override suspend fun send(toNodeId: String, payload: ByteArray): RadioSendResult {
            if (result is RadioSendResult.Accepted) {
                sent += toNodeId to payload
                peer?.inbox?.trySend(RadioPacket(ownNode, payload))
            }
            return result
        }

        /** Всё, что накопилось во входящих; после вызова очередь пуста. */
        fun deliverTo(repo: MeshtasticTransportRepository): List<Pair<ByteArray, ByteArray>> = runBlocking {
            inbox.close()
            val out = repo.incomingPackets().toList()
            inbox = Channel(Channel.UNLIMITED)
            out
        }

        fun inject(from: String, payload: ByteArray) { inbox.trySend(RadioPacket(from, payload)) }
    }

    private class FakeDirectory : LoraContactDirectory {
        val list = mutableListOf<Contact>()
        override suspend fun contacts(): List<Contact> = list.toList()
        override suspend fun bindNode(contactId: String, nodeId: String) {
            val i = list.indexOfFirst { it.localId == contactId }
            list[i] = list[i].copy(nodeId = nodeId)
        }
        override suspend fun createContactFromHello(name: String, nodeId: String, identity: ByteArray): Contact {
            val c = Contact("c-${list.size}", name, identity, ByteArray(32), null, KeyVerificationStatus.VERIFIED_BY_QR, 0, nodeId = nodeId)
            list += c
            return c
        }
    }

    /** Одно устройство: нода, ключи, справочник контактов, транспорт. */
    private class Device(node: String, limits: LoraLimits = LoraLimits(), ready: Boolean = true) {
        val radio = FakeRadio(node, ready)
        val store = MemoryStore()
        val keys = LoraKeyRepository(store)
        val directory = FakeDirectory()
        val repo = MeshtasticTransportRepository(
            radio, keys, directory, LoraEnvelope(limits), interFrameDelayMs = 0
        )
    }

    private val idA = "3f2b8a10-6c1d-4e5f-9a7b-1c2d3e4f5a6b"
    private val nodeA = "!aaaaaaaa"
    private val nodeB = "!bbbbbbbb"

    /** Пара устройств после полного сопряжения (A показал QR, B отсканировал и поздоровался). */
    private fun pairedDevices(): Pair<Device, Device> {
        val a = Device(nodeA); val b = Device(nodeB)
        a.radio.peer = b.radio; b.radio.peer = a.radio
        val invite = a.keys.createPendingInvite()
        // B отсканировал QR: создаёт контакт A и сохраняет секрет.
        val contactAonB = Contact("a-on-b", "Алиса", a.keys.pendingIdentity(invite.id)!!, ByteArray(32), null, KeyVerificationStatus.VERIFIED_BY_QR, 0, nodeId = nodeA)
        b.directory.list += contactAonB
        b.keys.saveForContact(contactAonB.localId, LoraRole.RESPONDER, invite.secret)
        assertTrue(runBlocking { b.repo.sendHello(contactAonB, "Борис") })
        assertTrue(a.radio.deliverTo(a.repo).isEmpty()) // «привет» не доходит до чата
        return a to b
    }

    private fun text(id: String, s: String) = AppMessage.Text(id, s).encode()

    @Test
    fun `hello creates a contact on the inviter and binds the secret`() {
        val (a, _) = pairedDevices()
        assertEquals(1, a.directory.list.size)
        val c = a.directory.list[0]
        assertEquals("Борис", c.alias)
        assertEquals(nodeB, c.nodeId)
        assertTrue(a.keys.hasPairing(c.localId))
        assertEquals(emptyList<String>(), a.keys.pendingIds())
    }

    @Test
    fun `text goes both ways and arrives under the pair identity`() = runBlocking {
        val (a, b) = pairedDevices()
        val contactBonA = a.directory.list[0]
        val contactAonB = b.directory.list[0]

        assertTrue(a.repo.sendEncryptedPacket(contactBonA, text(idA, "Привет, Борис!")))
        val got = b.radio.deliverTo(b.repo)
        assertEquals(1, got.size)
        assertArrayEquals(contactAonB.publicKey, got[0].first)
        assertEquals(AppMessage.Text(idA, "Привет, Борис!"), AppMessage.decode(got[0].second))

        assertTrue(b.repo.sendEncryptedPacket(contactAonB, AppMessage.DeliveredAck(idA).encode()))
        val back = a.radio.deliverTo(a.repo)
        assertArrayEquals(contactBonA.publicKey, back[0].first)
        assertEquals(AppMessage.DeliveredAck(idA), AppMessage.decode(back[0].second))
    }

    @Test
    fun `long text is fragmented and reassembled`() = runBlocking {
        val (a, b) = pairedDevices()
        val long = "Это длинное сообщение. ".repeat(10) // ~ 420 байт UTF-8: три фрагмента
        assertTrue(a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, long)))
        assertTrue("должно уйти несколько кадров", a.radio.sent.size > 2)
        assertTrue(a.radio.sent.all { it.second.size <= LoraLimits().maxFrameBytes })
        val got = b.radio.deliverTo(b.repo)
        assertEquals(1, got.size)
        assertEquals(AppMessage.Text(idA, long), AppMessage.decode(got[0].second))
    }

    @Test
    fun `fragment progress is reported on both sides`() = runBlocking {
        val (a, b) = pairedDevices()
        val sentLog = mutableListOf<String>()
        val gotLog = mutableListOf<String>()
        val j1 = launch(Dispatchers.Unconfined) { a.repo.diagnostics.collect { sentLog += it } }
        val j2 = launch(Dispatchers.Unconfined) { b.repo.diagnostics.collect { gotLog += it } }
        val long = "ж".repeat(200) // 400 Б: несколько кадров
        assertTrue(a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, long)))
        b.radio.deliverTo(b.repo)
        j1.cancel(); j2.cancel()
        val frames = a.radio.sent.size
        assertTrue(sentLog.joinToString("\n"), sentLog.any { it.contains("кадр 1/$frames отправлен") })
        assertTrue(sentLog.any { it.contains("кадр $frames/$frames отправлен") })
        assertTrue(gotLog.joinToString("\n"), gotLog.any { it.contains("собрано 1/$frames") })
        assertTrue(gotLog.any { it.contains("собрано $frames/$frames — сообщение готово") })
    }

    @Test
    fun `text beyond the fragment limit is refused as a permanent failure and nothing is sent`() = runBlocking {
        val (a, _) = pairedDevices()
        val tooLong = "я".repeat(LoraLimits().maxTextBytes) // в байтах UTF-8 вдвое больше лимита
        assertFalse(a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, tooLong)))
        assertTrue(a.radio.sent.isEmpty())
        assertEquals(true, a.repo.lastFailure?.permanent)
    }

    @Test
    fun `772 bytes of text go out as six frames and arrive assembled`() = runBlocking {
        val (a, b) = pairedDevices()
        val long = "я".repeat(386) // 772 Б
        assertTrue(a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, long)))
        assertEquals(6, a.radio.sent.size)
        assertTrue(a.radio.sent.all { it.second.size <= LoraLimits().maxFrameBytes })
        val got = b.radio.deliverTo(b.repo)
        assertEquals(AppMessage.Text(idA, long), AppMessage.decode(got.single().second))
    }

    @Test
    fun `fragments arriving out of order are assembled`() = runBlocking {
        val (a, b) = pairedDevices()
        val long = "ж".repeat(200)
        a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, long))
        val frames = a.radio.sent.map { it.second }
        b.radio.inbox.close(); b.radio.inbox = Channel(Channel.UNLIMITED)
        frames.reversed().forEach { b.radio.inject(nodeA, it) }
        val got = b.radio.deliverTo(b.repo)
        assertEquals(AppMessage.Text(idA, long), AppMessage.decode(got.single().second))
    }

    @Test
    fun `retransmitted duplicates produce one message`() = runBlocking {
        val (a, b) = pairedDevices()
        a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, "один раз"))
        val frame = a.radio.sent.single().second
        b.radio.inbox.close(); b.radio.inbox = Channel(Channel.UNLIMITED)
        repeat(3) { b.radio.inject(nodeA, frame) }
        assertEquals(1, b.radio.deliverTo(b.repo).size)
    }

    @Test
    fun `frame with a forged from is still decrypted but never rebinds the node`() = runBlocking {
        val (a, b) = pairedDevices()
        a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, "hi"))
        val frame = a.radio.sent.single().second
        b.radio.inbox.close(); b.radio.inbox = Channel(Channel.UNLIMITED)
        b.radio.inject("!deadbeef", frame)
        val got = b.radio.deliverTo(b.repo)
        assertEquals(1, got.size)
        assertEquals(nodeA, b.directory.list[0].nodeId)
    }

    @Test
    fun `hello from a new node rebinds the contact`() = runBlocking {
        val (a, b) = pairedDevices()
        // Борис сменил ноду: новый nodeId; здоровается заново тем же секретом.
        val newRadio = FakeRadio("!cccccccc"); newRadio.peer = a.radio
        val bNew = MeshtasticTransportRepository(newRadio, b.keys, b.directory, interFrameDelayMs = 0)
        assertTrue(bNew.sendHello(b.directory.list[0], "Борис"))
        assertTrue(a.radio.deliverTo(a.repo).isEmpty())
        assertEquals("!cccccccc", a.directory.list[0].nodeId)
        assertEquals(1, a.directory.list.size)
    }

    @Test
    fun `hello carrying our own node id is ignored and never rebinds the contact`() = runBlocking {
        val (a, b) = pairedDevices()
        // Эхо нашего же «привета» (или повтор): внутри nodeId НАШЕЙ ноды A. Контакт Бориса на A должен остаться на nodeB.
        val echoRadio = FakeRadio(nodeA); echoRadio.peer = a.radio
        val echoed = MeshtasticTransportRepository(echoRadio, b.keys, b.directory, interFrameDelayMs = 0)
        assertTrue(echoed.sendHello(b.directory.list[0], "Борис"))
        assertTrue(a.radio.deliverTo(a.repo).isEmpty())
        assertEquals(nodeB, a.directory.list[0].nodeId)
        assertEquals(1, a.directory.list.size)
    }

    @Test
    fun `garbage and foreign frames are dropped quietly`() = runBlocking {
        val (a, b) = pairedDevices()
        val stranger = Device("!dddddddd")
        val inv = stranger.keys.createPendingInvite()
        stranger.keys.promotePending(inv.id, "x")
        val foreign = stranger.keys.cipherFor("x")!!.seal(0, byteArrayOf(0) + ByteArray(20))
        b.radio.inbox.close(); b.radio.inbox = Channel(Channel.UNLIMITED)
        b.radio.inject(nodeA, ByteArray(10))
        b.radio.inject(nodeA, ByteArray(80) { 7 })
        b.radio.inject("!dddddddd", foreign)
        assertTrue(b.radio.deliverTo(b.repo).isEmpty())
        assertEquals(1, a.directory.list.size)
    }

    @Test
    fun `a non-hello first frame from a pending invite does not create a contact`() = runBlocking {
        val a = Device(nodeA); val b = Device(nodeB)
        val invite = a.keys.createPendingInvite()
        b.keys.saveForContact("a", LoraRole.RESPONDER, invite.secret)
        val frame = b.keys.cipherFor("a")!!.seal(0, byteArrayOf(0) + ByteArray(16) + "hi".toByteArray())
        a.radio.inject(nodeB, frame)
        assertTrue(a.radio.deliverTo(a.repo).isEmpty())
        assertTrue(a.directory.list.isEmpty())
        assertEquals(listOf(invite.id), a.keys.pendingIds())
    }

    @Test
    fun `unsupported and too long packets are refused without touching the radio`() = runBlocking {
        val (a, _) = pairedDevices()
        val c = a.directory.list[0]
        a.radio.sent.clear()
        assertFalse(a.repo.sendEncryptedPacket(c, AppMessage.ReadAck(listOf(idA)).encode()))
        assertFalse(a.repo.sendEncryptedPacket(c, AppMessage.FileChunk(idA, 0, byteArrayOf(1)).encode()))
        assertFalse(a.repo.sendEncryptedPacket(c, text(idA, "x".repeat(LoraLimits().maxTextBytes + 1))))
        assertTrue(a.radio.sent.isEmpty())
    }

    @Test
    fun `no radio, no node id or no pairing means false`() = runBlocking {
        val (a, _) = pairedDevices()
        val c = a.directory.list[0]
        assertFalse(a.repo.sendEncryptedPacket(c.copy(nodeId = null), text(idA, "x")))
        assertFalse(a.repo.sendEncryptedPacket(c.copy(localId = "unknown"), text(idA, "x")))
        a.radio.state.value = RadioState.Disconnected
        assertFalse(a.repo.sendEncryptedPacket(c, text(idA, "x")))
        assertFalse(a.repo.isAvailableFor(c))
        a.radio.state.value = RadioState.Ready(nodeA)
        assertTrue(a.repo.isAvailableFor(c))
        assertFalse(a.repo.isAvailableFor(c.copy(nodeId = null)))
    }

    @Test
    fun `a rejected frame makes the whole send fail`() = runBlocking {
        val (a, _) = pairedDevices()
        a.radio.result = RadioSendResult.TooLarge
        assertFalse(a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, "x")))
        a.radio.result = RadioSendResult.NotConnected
        assertFalse(a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, "x")))
    }

    @Test
    fun `hello without a connected node is not sent`() = runBlocking {
        val d = Device(nodeB, ready = false)
        val c = Contact("c", "A", ByteArray(32), ByteArray(32), null, KeyVerificationStatus.VERIFIED_BY_QR, 0, nodeId = nodeA)
        d.keys.saveForContact("c", LoraRole.RESPONDER, ByteArray(32) { 1 })
        assertFalse(d.repo.sendHello(c, "x"))
    }

    @Test
    fun `sent frames carry only ciphertext - no plaintext on the air`() = runBlocking {
        val (a, _) = pairedDevices()
        val secretText = "СЕКРЕТНЫЙ-ТЕКСТ"
        a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, secretText))
        val air = a.radio.sent.single().second
        assertFalse(String(air, Charsets.ISO_8859_1).contains(secretText))
        assertFalse(air.toString(Charsets.UTF_8).contains(secretText))
        assertEquals(0x40, air[0].toInt() and 0xFF)
        assertEquals(0, air[1].toInt())
    }

    @Test
    fun `contact lookup ignores contacts without a pairing`() = runBlocking {
        val (a, b) = pairedDevices()
        a.directory.list += Contact("lan-only", "LAN", ByteArray(32) { 9 }, ByteArray(32), null, KeyVerificationStatus.UNVERIFIED, 0)
        a.repo.sendEncryptedPacket(a.directory.list[0], text(idA, "hi"))
        assertEquals(1, b.radio.deliverTo(b.repo).size)
        assertNotNull(a.directory.list.find { it.localId == "lan-only" })
        assertNull(a.keys.cipherFor("lan-only"))
    }
}
