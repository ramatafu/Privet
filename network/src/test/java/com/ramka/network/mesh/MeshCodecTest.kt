package com.ramka.network.mesh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Кодек сверяется с байтами официального protoc (MeshtasticVectors, тег v2.7.26). */
class MeshCodecTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun decode(v: String) = MeshCodec.decodeFromRadio(hex(v))

    // ---- кодирование: байт в байт как у protoc ----

    @Test fun `want_config_id matches protoc`() {
        assertArrayEquals(hex(MeshtasticVectors.TO_WANT_CONFIG), MeshCodec.encodeWantConfig(69420))
    }

    @Test fun `heartbeat matches protoc, with and without nonce`() {
        assertArrayEquals(hex(MeshtasticVectors.TO_HEARTBEAT), MeshCodec.encodeHeartbeat(7))
        assertArrayEquals(hex(MeshtasticVectors.TO_HEARTBEAT_EMPTY), MeshCodec.encodeHeartbeat(0))
    }

    @Test fun `disconnect matches protoc`() {
        assertArrayEquals(hex(MeshtasticVectors.TO_DISCONNECT), MeshCodec.encodeDisconnect())
    }

    @Test fun `private app packet matches protoc`() {
        val payload = ByteArray(60) { it.toByte() }
        val bytes = MeshCodec.encodePacket(0xA1B2C3D4.toInt(), 0x11223344, MeshPort.PRIVATE_APP, payload, wantAck = true, hopLimit = 3, channel = 0)
        assertArrayEquals(hex(MeshtasticVectors.TO_PACKET_PRIVATE), bytes)
    }

    @Test fun `minimal packet matches protoc`() {
        val bytes = MeshCodec.encodePacket(1, 1, MeshPort.PRIVATE_APP, byteArrayOf('x'.code.toByte()), wantAck = false, hopLimit = 0, channel = 0)
        assertArrayEquals(hex(MeshtasticVectors.TO_PACKET_MINIMAL), bytes)
    }

    @Test fun `a full-size 233 byte payload encodes within one BLE-sized message`() {
        val bytes = MeshCodec.encodePacket(0x01020304, 5, MeshPort.PRIVATE_APP, ByteArray(MESH_DATA_PAYLOAD_LEN), true, 3, 0)
        assertTrue(bytes.size < 260)
    }

    // ---- декодирование ----

    @Test fun `my_info`() {
        val m = decode(MeshtasticVectors.FROM_MY_INFO) as FromRadioMsg.MyInfo
        assertEquals(0xAAAAAAAA.toInt(), m.myNodeNum)
    }

    @Test fun `node_info with cyrillic names, key, float and unsigned last_heard`() {
        val m = decode(MeshtasticVectors.FROM_NODE_INFO) as FromRadioMsg.NodeInfo
        assertEquals(0xBBBBBBBB.toInt(), m.num)
        val user = requireNotNull(m.user) { "user отсутствует" }
        assertEquals("!bbbbbbbb", user.id)
        assertEquals("Борис (Heltec)", user.longName)
        assertEquals("БОР", user.shortName)
        assertEquals(43, user.hwModel)
        assertArrayEquals(ByteArray(32) { it.toByte() }, user.publicKey)
        assertEquals(1700000000L, m.lastHeardSec)
        assertEquals(5.5f, m.snr, 0f)
    }

    @Test fun `config_complete`() {
        assertEquals(69420, (decode(MeshtasticVectors.FROM_CONFIG_COMPLETE) as FromRadioMsg.ConfigComplete).id)
    }

    @Test fun `rebooted`() {
        assertTrue(decode(MeshtasticVectors.FROM_REBOOTED) === FromRadioMsg.Rebooted)
    }

    @Test fun `private app packet with signal info`() {
        val p = (decode(MeshtasticVectors.FROM_PACKET_PRIVATE) as FromRadioMsg.Packet).packet
        assertEquals(0xBBBBBBBB.toInt(), p.from)
        assertEquals(0xAAAAAAAA.toInt(), p.to)
        assertEquals(0x01020304, p.id)
        assertEquals(MeshPort.PRIVATE_APP, p.portnum)
        assertArrayEquals(ByteArray(100) { (100 + it).toByte() }, p.payload)
        assertEquals(-7.25f, p.rxSnr, 0f)
        assertEquals(-101, p.rxRssi)
    }

    @Test fun `broadcast and text packets are decoded as such`() {
        assertEquals(MESH_BROADCAST_NUM, (decode(MeshtasticVectors.FROM_PACKET_BROADCAST) as FromRadioMsg.Packet).packet.to)
        val text = (decode(MeshtasticVectors.FROM_PACKET_TEXT) as FromRadioMsg.Packet).packet
        assertEquals(MeshPort.TEXT_MESSAGE_APP, text.portnum)
        assertEquals("привет", String(text.payload, Charsets.UTF_8))
    }

    @Test fun `encrypted packet without decoded data is not reported`() {
        assertTrue(decode(MeshtasticVectors.FROM_PACKET_ENCRYPTED) === FromRadioMsg.Other)
    }

    @Test fun `nodeinfo packet payload decodes to a user`() {
        val p = (decode(MeshtasticVectors.FROM_PACKET_NODEINFO) as FromRadioMsg.Packet).packet
        assertEquals(MeshPort.NODEINFO_APP, p.portnum)
        val u = MeshCodec.decodeUser(p.payload)!!
        assertEquals("!cccccccc", u.id)
        assertEquals("Carol", u.longName)
        assertEquals("CRL", u.shortName)
        assertArrayEquals(ByteArray(32) { (32 + it).toByte() }, u.publicKey)
    }

    @Test fun `user with only some fields`() {
        val u = MeshCodec.decodeUser(hex(MeshtasticVectors.USER_MINIMAL))!!
        assertEquals("!dddddddd", u.id)
        assertEquals("Only long name", u.longName)
        assertNull(u.shortName)
        assertNull(u.publicKey)
    }

    @Test fun `queue status ok and full`() {
        val ok = decode(MeshtasticVectors.FROM_QUEUE_OK) as FromRadioMsg.QueueStatus
        assertEquals(0, ok.res); assertEquals(15, ok.free); assertEquals(16, ok.maxlen); assertEquals(0x11223344, ok.meshPacketId)
        val full = decode(MeshtasticVectors.FROM_QUEUE_FULL) as FromRadioMsg.QueueStatus
        assertEquals(8, full.res); assertEquals(0, full.free)
    }

    @Test fun `config, channel and metadata messages are skipped without errors`() {
        assertTrue(decode(MeshtasticVectors.FROM_CONFIG_SKIPPED) === FromRadioMsg.Other)
        assertTrue(decode(MeshtasticVectors.FROM_CHANNEL_SKIPPED) === FromRadioMsg.Other)
        assertTrue(decode(MeshtasticVectors.FROM_METADATA_SKIPPED) === FromRadioMsg.Other)
    }

    @Test fun `unknown fields of every wire type are skipped`() {
        // поле 100 varint, поле 101 fixed64, поле 102 bytes, поле 103 fixed32 — и после них известное config_complete_id = 5
        val unknown = ProtoWriter().apply {
            varint(100, 12345); /* fixed64 вручную: тег (101 shl 3 or 1) */
        }.toByteArray()
        val fixed64 = byteArrayOf(((101 shl 3) or 1).toByte().let { 0xA9.toByte() }, 0x06) + ByteArray(8) { 1 } // тег 101/wire 1 = 0x329 -> varint A9 06
        val bytesField = ProtoWriter().apply { bytes(102, byteArrayOf(1, 2, 3)); fixed32(103, 7); varint(7, 5) }.toByteArray()
        val m = MeshCodec.decodeFromRadio(unknown + fixed64 + bytesField) as FromRadioMsg.ConfigComplete
        assertEquals(5, m.id)
    }

    @Test fun `known field with an unexpected wire type is skipped, not misread`() {
        // config_complete_id (поле 7) пришло как length-delimited: игнорируем
        val bad = ProtoWriter().apply { bytes(7, byteArrayOf(1, 2)) }.toByteArray()
        assertTrue(MeshCodec.decodeFromRadio(bad) === FromRadioMsg.Other)
    }

    @Test fun `empty input is Other`() {
        assertTrue(MeshCodec.decodeFromRadio(byteArrayOf()) === FromRadioMsg.Other)
    }

    // ---- устойчивость ----

    @Test fun `every truncation of every vector is handled without exceptions`() {
        val all = listOf(
            MeshtasticVectors.FROM_MY_INFO, MeshtasticVectors.FROM_NODE_INFO, MeshtasticVectors.FROM_PACKET_PRIVATE,
            MeshtasticVectors.FROM_PACKET_NODEINFO, MeshtasticVectors.FROM_QUEUE_OK, MeshtasticVectors.FROM_CONFIG_SKIPPED
        )
        for (v in all) {
            val b = hex(v)
            for (n in 0 until b.size) MeshCodec.decodeFromRadio(b.copyOf(n)) // не должно бросать
        }
    }

    @Test fun `truncated messages are rejected, not half-parsed`() {
        val b = hex(MeshtasticVectors.FROM_PACKET_PRIVATE)
        assertNull(MeshCodec.decodeFromRadio(b.copyOf(b.size - 5)))
        assertNull(MeshCodec.decodeUser(hex(MeshtasticVectors.USER_FULL).copyOf(10)))
    }

    @Test fun `declared length beyond the buffer is rejected`() {
        assertNull(MeshCodec.decodeFromRadio(byteArrayOf(0x12, 0x7F, 1, 2, 3))) // поле 2, длина 127, данных 3
    }

    @Test fun `endless varint is rejected`() {
        assertNull(MeshCodec.decodeFromRadio(ByteArray(12) { 0xFF.toByte() }))
    }

    @Test fun `group wire types are rejected`() {
        assertNull(MeshCodec.decodeFromRadio(byteArrayOf(0x0B, 0x0C))) // поле 1, wire type 3 (start group)
    }

    @Test fun `random garbage never throws`() {
        val rnd = java.util.Random(42)
        repeat(2000) {
            val b = ByteArray(rnd.nextInt(80)).also { rnd.nextBytes(it) }
            MeshCodec.decodeFromRadio(b)
            MeshCodec.decodeUser(b)
        }
        assertNotNull(MeshCodec)
    }
}
