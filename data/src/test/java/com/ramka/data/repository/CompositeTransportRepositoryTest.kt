package com.ramka.data.repository

import com.ramka.domain.model.Contact
import com.ramka.domain.model.KeyVerificationStatus
import com.ramka.domain.model.NetworkAddress
import com.ramka.domain.model.TransportChannel
import com.ramka.domain.repository.TransportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositeTransportRepositoryTest {

    private class FakeTransport(
        var result: Boolean,
        var throwOnSend: Boolean = false,
        val incoming: Flow<Pair<ByteArray, ByteArray>> = flowOf()
    ) : TransportRepository {
        var calls = 0

        override suspend fun sendEncryptedPacket(contact: Contact, packet: ByteArray): Boolean {
            calls++
            if (throwOnSend) throw IllegalStateException("транспорт сломан")
            return result
        }

        override fun incomingPackets(): Flow<Pair<ByteArray, ByteArray>> = incoming
    }

    /** По умолчанию контакт «двухканальный»: есть nodeId (LoRa-пара). Для контакта только LAN передаём `nodeId = null`. */
    private fun contact(address: NetworkAddress?, nodeId: String? = "!aaaaaaaa") = Contact(
        localId = "c1", alias = "a", publicKey = ByteArray(32), signingPublicKey = ByteArray(32),
        lastKnownAddress = address, verification = KeyVerificationStatus.UNVERIFIED, addedAtEpochDay = 0, nodeId = nodeId
    )

    private val lanAddress = NetworkAddress.Lan("192.168.1.5", 48765)

    private fun send(c: CompositeTransportRepository, contact: Contact): Boolean =
        runBlocking { c.sendEncryptedPacket(contact, byteArrayOf(1)) }

    @Test
    fun `LAN сработал — канал сообщён`() {
        val lan = FakeTransport(true)
        val used = mutableListOf<TransportChannel?>()
        val c = CompositeTransportRepository(lan, onChannelUsed = { _, ch -> used += ch })
        assertTrue(send(c, contact(lanAddress)))
        assertEquals(1, lan.calls)
        assertEquals(listOf<TransportChannel?>(TransportChannel.LOCAL_WIFI), used)
    }

    @Test
    fun `нет LAN-адреса — LAN не пробуется, итог false`() {
        val lan = FakeTransport(true)
        val used = mutableListOf<TransportChannel?>()
        val c = CompositeTransportRepository(lan, onChannelUsed = { _, ch -> used += ch })
        assertFalse(send(c, contact(null)))
        assertEquals(0, lan.calls)
        assertEquals(listOf<TransportChannel?>(null), used)
    }

    @Test
    fun `исключение транспорта — это неудача, а не падение`() {
        val c = CompositeTransportRepository(FakeTransport(true, throwOnSend = true))
        assertFalse(send(c, contact(lanAddress)))
    }

    @Test
    fun `LAN не вышел — уходит по LoRa и канал сообщён`() {
        val lan = FakeTransport(false)
        val lora = FakeTransport(true)
        val used = mutableListOf<TransportChannel?>()
        val c = CompositeTransportRepository(lan, lora) { _, ch -> used += ch }
        assertTrue(send(c, contact(lanAddress)))
        assertEquals(1, lan.calls)
        assertEquals(1, lora.calls)
        assertEquals(listOf<TransportChannel?>(TransportChannel.LORA), used)
    }

    @Test
    fun `контакт только для LAN не пробуется по LoRa даже при неудаче LAN`() {
        val lan = FakeTransport(false)
        val lora = FakeTransport(true)
        val used = mutableListOf<TransportChannel?>()
        val c = CompositeTransportRepository(lan, lora) { _, ch -> used += ch }
        assertFalse(send(c, contact(lanAddress, nodeId = null)))
        assertEquals(1, lan.calls)
        assertEquals(0, lora.calls)
        assertEquals(listOf<TransportChannel?>(null), used)
    }

    @Test
    fun `контакт без LAN-адреса и без nodeId никуда не отправляется`() {
        val lan = FakeTransport(true)
        val lora = FakeTransport(true)
        assertFalse(send(CompositeTransportRepository(lan, lora), contact(null, nodeId = null)))
        assertEquals(0, lan.calls)
        assertEquals(0, lora.calls)
    }

    @Test
    fun `без LAN-адреса сразу LoRa, LAN не трогаем`() {
        val lan = FakeTransport(true)
        val lora = FakeTransport(true)
        val c = CompositeTransportRepository(lan, lora)
        assertTrue(send(c, contact(null)))
        assertEquals(0, lan.calls)
        assertEquals(1, lora.calls)
    }

    @Test
    fun `LAN сработал — LoRa не тратим`() {
        val lora = FakeTransport(true)
        assertTrue(send(CompositeTransportRepository(FakeTransport(true), lora), contact(lanAddress)))
        assertEquals(0, lora.calls)
    }

    @Test
    fun `оба канала недоступны или бросают — false`() {
        val c = CompositeTransportRepository(FakeTransport(false), FakeTransport(true, throwOnSend = true))
        assertFalse(send(c, contact(lanAddress)))
    }

    @Test
    fun `входящие объединяют LAN и LoRa, сбой LoRa не рвёт LAN`() = runBlocking {
        val lanPacket = byteArrayOf(1) to byteArrayOf(10)
        val loraPacket = byteArrayOf(2) to byteArrayOf(20)
        val both = CompositeTransportRepository(FakeTransport(false, incoming = flowOf(lanPacket)), FakeTransport(false, incoming = flowOf(loraPacket)))
        assertEquals(setOf(10, 20), both.incomingPackets().toList().map { it.second[0].toInt() }.toSet())

        val broken = CompositeTransportRepository(
            FakeTransport(false, incoming = flowOf(lanPacket)),
            FakeTransport(false, incoming = kotlinx.coroutines.flow.flow { throw IllegalStateException("радио упало") })
        )
        assertEquals(listOf(10), broken.incomingPackets().toList().map { it.second[0].toInt() })
    }

    @Test
    fun `входящие берутся из LAN-слушателя`() = runBlocking {
        val packet = byteArrayOf(1) to byteArrayOf(10)
        val c = CompositeTransportRepository(FakeTransport(false, incoming = flowOf(packet)))
        val received = c.incomingPackets().toList()
        assertEquals(1, received.size)
        assertEquals(10, received[0].second[0].toInt())
    }
}
