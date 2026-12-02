package com.ramka.network.mesh

import com.ramka.domain.lora.RadioPacket
import com.ramka.domain.lora.RadioSendResult
import com.ramka.domain.lora.RadioState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class MeshtasticClientTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** Подменная связь: запоминает записанное и позволяет «ноде» отвечать через [onWrite]. */
    private class FakeLink : MeshLink {
        val up = MutableStateFlow(false)
        override val connected: StateFlow<Boolean> get() = up
        val rx = Channel<ByteArray>(Channel.UNLIMITED)
        override val fromRadio: Flow<ByteArray> = rx.receiveAsFlow()
        val written = CopyOnWriteArrayList<ByteArray>()
        val disconnects = AtomicInteger()
        @Volatile var writeOk = true
        @Volatile var onWrite: (ByteArray) -> Unit = {}

        override suspend fun write(toRadio: ByteArray): Boolean {
            if (!writeOk) return false
            written += toRadio
            onWrite(toRadio)
            return true
        }

        override suspend fun disconnect() { disconnects.incrementAndGet() }

        fun push(vararg frames: ByteArray) { frames.forEach { rx.trySend(it) } }
    }

    private val OWN = 0xAAAAAAAA.toInt()
    private val BORIS = "!bbbbbbbb"

    private fun frameConfigComplete(id: Int) = ProtoWriter().apply { varint(7, id.toLong() and 0xFFFFFFFFL) }.toByteArray()

    /** FromRadio с принятым пакетом, который собирается руками (для случаев, которых нет среди векторов protoc). */
    private fun framePacket(from: Int, to: Int, port: Int, payload: ByteArray): ByteArray {
        val data = ProtoWriter().apply { varint(1, port.toLong()); bytes(2, payload) }.toByteArray()
        val pkt = ProtoWriter().apply { fixed32(1, from); fixed32(2, to); message(4, data); fixed32(6, 77) }.toByteArray()
        return ProtoWriter().apply { message(2, pkt) }.toByteArray()
    }

    private fun isWantConfig(b: ByteArray): Boolean = (b.isNotEmpty() && (b[0].toInt() and 0xFF) == 0x18)

    /** Нода по умолчанию: на want_config отвечает выгрузкой (my_info, ChannelInfo, node_info, config_complete с тем же id). */
    private fun FakeLink.standardNode() {
        onWrite = { w ->
            if (isWantConfig(w)) {
                val r = ProtoReader(w); r.readTag()
                val nonce = r.readVarint().toInt() // нода отвечает тем же числом, что прислал клиент (в каждом сеансе оно новое)
                push(
                    hex(MeshtasticVectors.FROM_MY_INFO), hex(MeshtasticVectors.FROM_CHANNEL_SKIPPED),
                    hex(MeshtasticVectors.FROM_CONFIG_SKIPPED), hex(MeshtasticVectors.FROM_NODE_INFO),
                    hex(MeshtasticVectors.FROM_METADATA_SKIPPED), frameConfigComplete(nonce)
                )
            }
        }
    }

    /** Первое обращение к random — nonce рукопожатия (69420), дальше — 0x11223344 (id пакетов). */
    private fun randoms(): () -> Int { val n = AtomicInteger(); return { if (n.getAndIncrement() == 0) 69420 else 0x11223344 } }

    private fun <T> withClient(
        link: FakeLink = FakeLink(),
        config: MeshtasticConfig = MeshtasticConfig(heartbeatIntervalMs = 0, queueStatusTimeoutMs = 100, configTimeoutMs = 1_000),
        random: () -> Int = randoms(),
        block: suspend (MeshtasticClient, FakeLink) -> T
    ): T = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = MeshtasticClient(link, scope, config, random)
        client.start()
        try {
            block(client, link)
        } finally {
            client.stop()
            scope.cancel()
        }
    }

    private suspend fun MeshtasticClient.awaitReady() { withTimeout(3_000) { state.first { it is RadioState.Ready } } }
    private suspend fun MeshtasticClient.awaitState(pred: (RadioState) -> Boolean) { withTimeout(3_000) { state.first(pred) } }

    private suspend fun MeshtasticClient.connectedReady(link: FakeLink) {
        link.standardNode(); link.up.value = true; awaitReady()
    }

    // ---- рукопожатие ----

    @Test fun `handshake sends want_config_id first and becomes ready with own node id`() = withClient { client, link ->
        link.standardNode()
        assertTrue(client.state.value is RadioState.Disconnected)
        link.up.value = true
        client.awaitReady()
        assertEquals("!aaaaaaaa", (client.state.value as RadioState.Ready).ownNodeId)
        assertArrayEquals(hex(MeshtasticVectors.TO_WANT_CONFIG), link.written[0])
    }

    @Test fun `node database is learned during the config download`() = withClient { client, link ->
        client.connectedReady(link)
        val boris = client.nodes.value[BORIS]
        assertNotNull(boris)
        assertEquals("Борис (Heltec)", boris!!.longName)
        assertEquals("БОР", boris.shortName)
        assertEquals(1700000000L, boris.lastHeardEpochSec)
    }

    @Test fun `config_complete with another id does not make the client ready`() = withClient { client, link ->
        link.onWrite = { w -> if (isWantConfig(w)) link.push(hex(MeshtasticVectors.FROM_MY_INFO), frameConfigComplete(1234)) }
        link.up.value = true
        delay(300)
        assertTrue(client.state.value is RadioState.Connecting)
        link.push(frameConfigComplete(69420))
        client.awaitReady()
    }

    @Test fun `no config_complete within the timeout drops the connection`() = withClient(
        config = MeshtasticConfig(heartbeatIntervalMs = 0, configTimeoutMs = 150)
    ) { client, link ->
        link.up.value = true
        client.awaitState { it is RadioState.Connecting }
        withTimeout(2_000) { while (link.disconnects.get() == 0) delay(10) }
        client.awaitState { it is RadioState.Disconnected }
    }

    @Test fun `config_complete without my_info is not ready`() = withClient(
        config = MeshtasticConfig(heartbeatIntervalMs = 0, configTimeoutMs = 200)
    ) { client, link ->
        link.onWrite = { w -> if (isWantConfig(w)) link.push(frameConfigComplete(69420)) }
        link.up.value = true
        withTimeout(2_000) { while (link.disconnects.get() == 0) delay(10) }
        assertFalse(client.state.value is RadioState.Ready)
    }

    @Test fun `failed write of want_config drops the connection`() = withClient { client, link ->
        link.writeOk = false
        link.up.value = true
        withTimeout(2_000) { while (link.disconnects.get() == 0) delay(10) }
        assertFalse(client.state.value is RadioState.Ready)
    }

    @Test fun `link loss goes to Disconnected and reconnect repeats the handshake keeping known nodes`() = withClient { client, link ->
        client.connectedReady(link)
        link.up.value = false
        client.awaitState { it is RadioState.Disconnected }
        assertTrue(client.nodes.value.containsKey(BORIS))
        link.up.value = true
        client.awaitReady()
        assertEquals(2, link.written.count { isWantConfig(it) })
    }

    @Test fun `stop resets the state`() = withClient { client, link ->
        client.connectedReady(link)
        client.stop()
        assertTrue(client.state.value is RadioState.Disconnected)
    }

    @Test fun `heartbeat is sent periodically once ready`() = withClient(
        config = MeshtasticConfig(heartbeatIntervalMs = 40, configTimeoutMs = 1_000)
    ) { client, link ->
        client.connectedReady(link)
        withTimeout(2_000) { while (link.written.count { it.contentEquals(hex(MeshtasticVectors.TO_HEARTBEAT_EMPTY)) } < 2) delay(10) }
    }

    // ---- отправка ----

    @Test fun `send before ready is NotConnected`() = withClient { client, _ ->
        assertTrue(client.send("!a1b2c3d4", byteArrayOf(1)) is RadioSendResult.NotConnected)
    }

    @Test fun `oversized payload and bad node id are refused`() = withClient { client, link ->
        client.connectedReady(link)
        val before = link.written.size
        assertTrue(client.send("!a1b2c3d4", ByteArray(MESH_DATA_PAYLOAD_LEN + 1)) is RadioSendResult.TooLarge)
        assertTrue(client.send("garbage", byteArrayOf(1)) is RadioSendResult.Failed)
        assertEquals(before, link.written.size)
    }

    @Test fun `send writes exactly the protoc encoding of a PRIVATE_APP packet`() = withClient { client, link ->
        client.connectedReady(link)
        val r = client.send("!a1b2c3d4", ByteArray(60) { it.toByte() })
        assertTrue(r is RadioSendResult.Accepted) // отчёта об очереди нет — принимаем по таймауту
        assertArrayEquals(hex(MeshtasticVectors.TO_PACKET_PRIVATE), link.written.last())
    }

    @Test fun `a full 233 byte payload is accepted`() = withClient { client, link ->
        client.connectedReady(link)
        assertTrue(client.send("!a1b2c3d4", ByteArray(MESH_DATA_PAYLOAD_LEN)) is RadioSendResult.Accepted)
    }

    @Test fun `queue status ok returns quickly, not after the timeout`() = withClient(
        config = MeshtasticConfig(heartbeatIntervalMs = 0, queueStatusTimeoutMs = 5_000, configTimeoutMs = 1_000)
    ) { client, link ->
        client.connectedReady(link)
        val standard = link.onWrite
        link.onWrite = { w -> standard(w); if (!isWantConfig(w)) link.push(hex(MeshtasticVectors.FROM_QUEUE_OK)) }
        val t0 = System.currentTimeMillis()
        assertTrue(client.send("!a1b2c3d4", byteArrayOf(1)) is RadioSendResult.Accepted)
        assertTrue("ответ ноды должен прервать ожидание", System.currentTimeMillis() - t0 < 2_000)
    }

    @Test fun `queue full is a failure`() = withClient(
        config = MeshtasticConfig(heartbeatIntervalMs = 0, queueStatusTimeoutMs = 5_000, configTimeoutMs = 1_000)
    ) { client, link ->
        client.connectedReady(link)
        link.onWrite = { w -> if (!isWantConfig(w)) link.push(hex(MeshtasticVectors.FROM_QUEUE_FULL)) }
        val r = client.send("!a1b2c3d4", byteArrayOf(1))
        assertTrue(r is RadioSendResult.Failed)
        assertTrue((r as RadioSendResult.Failed).reason.contains("8"))
    }

    @Test fun `queue status for another packet is ignored`() = withClient { client, link ->
        client.connectedReady(link)
        link.onWrite = { w -> if (!isWantConfig(w)) link.push(ProtoWriter().apply { message(11, ProtoWriter().apply { varint(1, 8); varint(4, 999) }.toByteArray()) }.toByteArray()) }
        assertTrue(client.send("!a1b2c3d4", byteArrayOf(1)) is RadioSendResult.Accepted)
    }

    @Test fun `write failure is a failure`() = withClient { client, link ->
        client.connectedReady(link)
        link.writeOk = false
        assertTrue(client.send("!a1b2c3d4", byteArrayOf(1)) is RadioSendResult.Failed)
    }

    @Test fun `losing the link while waiting for queue status gives NotConnected`() = withClient(
        config = MeshtasticConfig(heartbeatIntervalMs = 0, queueStatusTimeoutMs = 5_000, configTimeoutMs = 1_000)
    ) { client, link ->
        client.connectedReady(link)
        link.onWrite = { w -> if (!isWantConfig(w)) link.up.value = false }
        assertTrue(client.send("!a1b2c3d4", byteArrayOf(1)) is RadioSendResult.NotConnected)
    }

    // ---- приём ----

    private suspend fun MeshtasticClient.nextPacket(ms: Long = 2_000): RadioPacket = withTimeout(ms) { incoming.first() }
    private suspend fun MeshtasticClient.noPacket(ms: Long = 300): Boolean = withTimeoutOrNull(ms) { incoming.first() } == null

    @Test fun `a PRIVATE_APP packet addressed to this node is delivered with the sender node id`() = withClient { client, link ->
        client.connectedReady(link)
        link.push(hex(MeshtasticVectors.FROM_PACKET_PRIVATE))
        val p = client.nextPacket()
        assertEquals(BORIS, p.fromNodeId)
        assertArrayEquals(ByteArray(100) { (100 + it).toByte() }, p.payload)
    }

    @Test fun `broadcast, text, encrypted, foreign and own packets are not delivered`() = withClient { client, link ->
        client.connectedReady(link)
        link.push(
            hex(MeshtasticVectors.FROM_PACKET_BROADCAST), hex(MeshtasticVectors.FROM_PACKET_TEXT), hex(MeshtasticVectors.FROM_PACKET_ENCRYPTED),
            framePacket(0xBBBBBBBB.toInt(), 0xCCCCCCCC.toInt(), MeshPort.PRIVATE_APP, byteArrayOf(1)), // чужой получатель
            framePacket(OWN, OWN, MeshPort.PRIVATE_APP, byteArrayOf(2)) // эхо собственной отправки
        )
        assertTrue(client.noPacket())
        link.push(framePacket(0xBBBBBBBB.toInt(), OWN, MeshPort.PRIVATE_APP, byteArrayOf(9)))
        assertArrayEquals(byteArrayOf(9), client.nextPacket().payload)
    }

    @Test fun `packets arriving before my_info are dropped`() = withClient { client, link ->
        link.onWrite = { w ->
            if (isWantConfig(w)) link.push(
                framePacket(0xBBBBBBBB.toInt(), OWN, MeshPort.PRIVATE_APP, byteArrayOf(1)),
                hex(MeshtasticVectors.FROM_MY_INFO), frameConfigComplete(69420)
            )
        }
        link.up.value = true
        client.awaitReady()
        assertTrue(client.noPacket())
    }

    @Test fun `NODEINFO packets update the node list and keep known names`() = withClient { client, link ->
        client.connectedReady(link)
        link.push(hex(MeshtasticVectors.FROM_PACKET_NODEINFO))
        withTimeout(2_000) { client.nodes.first { it.containsKey("!cccccccc") } }
        val carol = client.nodes.value["!cccccccc"]!!
        assertEquals("Carol", carol.longName)
        assertEquals("CRL", carol.shortName)
        // повторное сообщение без имён не стирает известные
        val emptyUser = framePacket(0xBBBBBBBB.toInt(), MESH_BROADCAST_NUM, MeshPort.NODEINFO_APP, ProtoWriter().apply { bytes(1, "!bbbbbbbb".toByteArray()) }.toByteArray())
        link.push(emptyUser)
        delay(200)
        assertEquals("Борис (Heltec)", client.nodes.value[BORIS]!!.longName)
    }

    @Test fun `garbage frames are ignored and the client keeps working`() = withClient { client, link ->
        client.connectedReady(link)
        link.push(byteArrayOf(0x12, 0x7F, 1), ByteArray(20) { 0xFF.toByte() }, byteArrayOf())
        link.push(hex(MeshtasticVectors.FROM_PACKET_PRIVATE))
        assertEquals(BORIS, client.nextPacket().fromNodeId)
        assertTrue(client.state.value is RadioState.Ready)
    }

    @Test fun `a custom port can be configured`() = withClient(
        config = MeshtasticConfig(portnum = MeshPort.TEXT_MESSAGE_APP, heartbeatIntervalMs = 0, queueStatusTimeoutMs = 100, configTimeoutMs = 1_000)
    ) { client, link ->
        client.connectedReady(link)
        link.push(hex(MeshtasticVectors.FROM_PACKET_PRIVATE))
        assertTrue(client.noPacket())
        link.push(hex(MeshtasticVectors.FROM_PACKET_TEXT))
        assertEquals("привет", String(client.nextPacket().payload, Charsets.UTF_8))
    }

    @Test fun `default port is PRIVATE_APP`() {
        assertEquals(256, MeshtasticConfig().portnum)
    }

    @Test fun `start is idempotent`() = withClient { client, link ->
        client.start(); client.start()
        client.connectedReady(link)
        assertEquals(1, link.written.count { isWantConfig(it) })
    }
}
