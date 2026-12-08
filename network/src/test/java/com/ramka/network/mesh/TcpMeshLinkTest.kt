package com.ramka.network.mesh

import com.ramka.domain.lora.RadioState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * [TcpMeshLink] без железа: «нода» — [MockNode], настоящий TCP-сервер на петле (127.0.0.1) со стримовым обрамлением Meshtastic.
 * Паузы переподключения сокращены до десятков миллисекунд; сама политика (3 попытки × 5 с) проверяется по числу попыток.
 */
class TcpMeshLinkTest {

    /** Мок-нода: принимает соединения, декодирует кадры `ToRadio`, на `want_config_id` отдаёт выгрузку (опционально). */
    private class MockNode(private val ownNum: Int = 0xF6F96698.toInt(), private val longName: String = "Darlene") : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val accepts = AtomicInteger(0)
        val received = LinkedBlockingQueue<ByteArray>()
        @Volatile var autoHandshake = true
        @Volatile private var client: Socket? = null

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (e: IOException) { return@thread }
                    client = s
                    accepts.incrementAndGet()
                    thread(isDaemon = true) { serve(s) }
                }
            }
        }

        private fun serve(s: Socket) {
            try {
                val input = s.getInputStream().buffered()
                while (true) {
                    val frame = StreamFraming.readFrame(input) ?: return
                    received.put(frame)
                    if (autoHandshake) {
                        val r = ProtoReader(frame)
                        while (r.hasMore()) {
                            val tag = r.readTag(); val wire = tag and 7
                            if (tag ushr 3 == 3 && wire == 0) sendHandshake(r.readVarint().toInt()) else r.skip(wire)
                        }
                    }
                }
            } catch (e: IOException) { /* клиент закрыл */ }
        }

        private fun sendHandshake(nonce: Int) {
            send(ProtoWriter().apply { message(3, ProtoWriter().apply { varint(1, ownNum.toLong() and 0xFFFFFFFFL) }.toByteArray()) }.toByteArray())
            val user = ProtoWriter().apply {
                bytes(1, "!%08x".format(ownNum).toByteArray()); bytes(2, longName.toByteArray()); bytes(3, "DRL".toByteArray())
            }.toByteArray()
            val node = ProtoWriter().apply { varint(1, ownNum.toLong() and 0xFFFFFFFFL); message(2, user) }.toByteArray()
            send(ProtoWriter().apply { message(4, node) }.toByteArray())
            send(ProtoWriter().apply { varint(7, nonce.toLong() and 0xFFFFFFFFL) }.toByteArray())
        }

        fun send(payload: ByteArray) = sendRaw(StreamFraming.encode(payload))

        fun sendRaw(bytes: ByteArray) {
            val s = client ?: return
            synchronized(s) { s.getOutputStream().apply { write(bytes); flush() } }
        }

        /** Нода закрывает соединение (перезагрузка, пропало питание). */
        fun dropClient() { client?.close() }

        /** Нода больше не принимает соединений. */
        fun stopListening() { server.close() }

        fun nextReceived(timeoutMs: Long = 3_000): ByteArray? = received.poll(timeoutMs, TimeUnit.MILLISECONDS)

        override fun close() { runCatching { client?.close() }; runCatching { server.close() } }
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private fun fast(attempts: Int = 3) = TcpReconnectPolicy(maxAttempts = attempts, delayMs = 40)

    private suspend fun <T> awaitFlow(block: suspend () -> T): T = withTimeout(5_000) { block() }

    private suspend fun TcpMeshLink.awaitConnected(value: Boolean = true) = awaitFlow { connected.first { it == value } }
    private suspend fun TcpMeshLink.awaitState(s: TcpState) = awaitFlow { state.first { it == s } }

    /** Счётчик `accepts` растёт в потоке ноды чуть позже, чем клиент видит «подключено»: ждём, а не сравниваем сразу. */
    private suspend fun MockNode.awaitAccepts(n: Int) = awaitFlow { while (accepts.get() < n) delay(10) }

    private fun bytesOf(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun `connects to node and moves state to CONNECTED`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            val link = TcpMeshLink(sc, policy = fast())
            assertEquals(TcpState.DISCONNECTED, link.state.value)
            link.connect("127.0.0.1", node.port)
            link.awaitConnected()
            assertEquals(TcpState.CONNECTED, link.state.value)
            assertEquals("127.0.0.1:${node.port}", link.target.value)
            assertNull(link.error.value)
            link.disconnectUser(); sc.cancel()
        }
    }

    @Test fun `write sends ToRadio as one framed message`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            node.autoHandshake = false
            val link = TcpMeshLink(sc, policy = fast())
            link.connect("127.0.0.1", node.port); link.awaitConnected()
            val toRadio = bytesOf(MeshtasticVectors.TO_PACKET_PRIVATE)
            assertTrue(link.write(toRadio))
            assertArrayEquals(toRadio, node.nextReceived())
            link.disconnectUser(); sc.cancel()
        }
    }

    @Test fun `FromRadio frames arrive whole and in order, node log text between them is ignored`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            node.autoHandshake = false
            val link = TcpMeshLink(sc, policy = fast())
            link.connect("127.0.0.1", node.port); link.awaitConnected()
            val a = bytesOf(MeshtasticVectors.FROM_MY_INFO)
            val b = bytesOf(MeshtasticVectors.FROM_PACKET_TEXT)
            // два кадра подряд одной записью и журнал ноды между ними: кадры не должны слипнуться или потеряться
            node.sendRaw(StreamFraming.encode(a) + "DEBUG | boot ok\r\n".toByteArray() + StreamFraming.encode(b))
            val got = awaitFlow { link.fromRadio.let { f -> val out = mutableListOf<ByteArray>(); f.first { out += it; out.size == 2 }; out } }
            assertArrayEquals(a, got[0]); assertArrayEquals(b, got[1])
            link.disconnectUser(); sc.cancel()
        }
    }

    @Test fun `handshake with MeshtasticClient gives Ready and the node name`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            val link = TcpMeshLink(sc, policy = fast())
            val client = MeshtasticClient(link, sc, MeshtasticConfig(heartbeatIntervalMs = 0)).also { it.start() }
            link.connect("127.0.0.1", node.port)
            val ready = awaitFlow { client.state.first { it is RadioState.Ready } } as RadioState.Ready
            assertEquals("!f6f96698", ready.ownNodeId)
            assertEquals("Darlene", awaitFlow { client.nodes.first { it.containsKey("!f6f96698") } }["!f6f96698"]?.longName)
            link.disconnectUser(); sc.cancel()
        }
    }

    @Test fun `node drop makes connected false and the link reconnects by itself`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            val link = TcpMeshLink(sc, policy = fast())
            link.connect("127.0.0.1", node.port); link.awaitConnected()
            node.awaitAccepts(1)
            node.dropClient()
            link.awaitConnected(false)
            link.awaitConnected(true)
            node.awaitAccepts(2)
            assertEquals(TcpState.CONNECTED, link.state.value)
            assertNull(link.error.value)
            link.disconnectUser(); sc.cancel()
        }
    }

    @Test fun `session after reconnect is usable and the client repeats the handshake`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            val link = TcpMeshLink(sc, policy = fast())
            val client = MeshtasticClient(link, sc, MeshtasticConfig(heartbeatIntervalMs = 0)).also { it.start() }
            link.connect("127.0.0.1", node.port)
            awaitFlow { client.state.first { it is RadioState.Ready } }
            node.dropClient()
            awaitFlow { client.state.first { it == RadioState.Disconnected } }
            awaitFlow { client.state.first { it is RadioState.Ready } }
            node.awaitAccepts(2)
            link.disconnectUser(); sc.cancel()
        }
    }

    @Test fun `three failed attempts then CONNECT_FAILED`() = runBlocking {
        val sc = scope()
        val calls = AtomicInteger(0)
        val link = TcpMeshLink(sc, connector = { _, _, _ -> calls.incrementAndGet(); throw IOException("refused") }, policy = fast())
        link.connect("192.168.1.50", 4403)
        link.awaitState(TcpState.DISCONNECTED).also { awaitFlow { link.error.first { it != null } } }
        assertEquals(3, calls.get())
        assertEquals(TcpError.CONNECT_FAILED, link.error.value)
        assertFalse(link.connected.value)
        sc.cancel()
    }

    @Test fun `node gone for good after a drop gives CONNECTION_LOST after three attempts`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            val calls = AtomicInteger(0)
            val real = TcpConnector { h, p, t -> calls.incrementAndGet(); Socket().also { s -> try { s.connect(java.net.InetSocketAddress(h, p), t) } catch (e: IOException) { s.close(); throw e } } }
            val link = TcpMeshLink(sc, connector = real, policy = fast())
            link.connect("127.0.0.1", node.port); link.awaitConnected()
            assertEquals(1, calls.get())
            node.awaitAccepts(1) // иначе нода могла ещё не запомнить сокет и dropClient() закрыл бы «ничего»
            node.stopListening(); node.dropClient()
            awaitFlow { link.error.first { it == TcpError.CONNECTION_LOST } }
            assertEquals(TcpState.DISCONNECTED, link.state.value)
            assertFalse(link.connected.value)
            assertEquals(1 + 3, calls.get())
            sc.cancel()
        }
    }

    @Test fun `node that comes back during the attempts is reconnected without error`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            val failFirst = AtomicInteger(2)
            val real = TcpConnector { h, p, t ->
                if (failFirst.getAndDecrement() > 0) throw IOException("не готова")
                Socket().also { s -> try { s.connect(java.net.InetSocketAddress(h, p), t) } catch (e: IOException) { s.close(); throw e } }
            }
            val link = TcpMeshLink(sc, connector = real, policy = fast())
            link.connect("127.0.0.1", node.port)
            link.awaitConnected()
            assertNull(link.error.value)
            link.disconnectUser(); sc.cancel()
        }
    }

    @Test fun `non-local and malformed addresses are refused without any connection attempt`() = runBlocking {
        val sc = scope()
        val calls = AtomicInteger(0)
        val link = TcpMeshLink(sc, connector = { _, _, _ -> calls.incrementAndGet(); throw IOException() }, policy = fast())
        link.connect("8.8.8.8", 4403)
        assertEquals(TcpError.NOT_LOCAL, link.error.value)
        link.connect("meshtastic.local", 4403)
        assertEquals(TcpError.BAD_ADDRESS, link.error.value)
        link.connect("", 4403)
        assertEquals(TcpError.BAD_ADDRESS, link.error.value)
        link.connect("192.168.1.50", 0)
        assertEquals(TcpError.BAD_ADDRESS, link.error.value)
        delay(100)
        assertEquals(0, calls.get())
        assertEquals(TcpState.DISCONNECTED, link.state.value)
        sc.cancel()
    }

    @Test fun `user disconnect closes the socket and does not reconnect`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            val link = TcpMeshLink(sc, policy = fast())
            link.connect("127.0.0.1", node.port); link.awaitConnected()
            link.disconnectUser()
            assertFalse(link.connected.value)
            assertEquals(TcpState.DISCONNECTED, link.state.value)
            delay(300)
            node.awaitAccepts(1)
            assertEquals(1, node.accepts.get())
            assertFalse(link.write(byteArrayOf(1)))
            sc.cancel()
        }
    }

    @Test fun `disconnect requested by the client leads to a reconnect`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            val link = TcpMeshLink(sc, policy = fast())
            link.connect("127.0.0.1", node.port); link.awaitConnected()
            link.disconnect()
            link.awaitConnected(false); link.awaitConnected(true)
            node.awaitAccepts(2)
            link.disconnectUser(); sc.cancel()
        }
    }

    @Test fun `write fails when there is no connection`() = runBlocking {
        val sc = scope()
        val link = TcpMeshLink(sc, policy = fast())
        assertFalse(link.write(byteArrayOf(1, 2, 3)))
        sc.cancel()
    }

    @Test fun `ToRadio over the frame limit is refused and the connection stays up`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            node.autoHandshake = false
            val link = TcpMeshLink(sc, policy = fast())
            link.connect("127.0.0.1", node.port); link.awaitConnected()
            assertFalse(link.write(ByteArray(StreamFraming.MAX_PAYLOAD + 1)))
            assertTrue(link.connected.value)
            assertTrue(link.write(byteArrayOf(1)))
            sc.cancel()
        }
    }

    @Test fun `connecting to another node restarts the session`() = runBlocking {
        val sc = scope(); MockNode().use { a -> MockNode().use { b ->
            val link = TcpMeshLink(sc, policy = fast())
            link.connect("127.0.0.1", a.port); link.awaitConnected()
            link.connect("127.0.0.1", b.port)
            link.awaitConnected(false); link.awaitConnected(true)
            assertEquals("127.0.0.1:${b.port}", link.target.value)
            b.awaitAccepts(1)
            link.disconnectUser(); sc.cancel()
        } }
    }

    @Test fun `journal records progress and a given password is never written to it`() = runBlocking {
        val sc = scope(); MockNode().use { node ->
            val link = TcpMeshLink(sc, policy = fast())
            val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
            val collector = link.events.onEach { lines += it }.launchIn(sc)
            delay(50)
            link.connect("127.0.0.1", node.port, password = "hunter2-secret")
            link.awaitConnected()
            delay(100)
            assertTrue(lines.any { it.startsWith("tcp: подключено") })
            assertTrue(lines.any { it.contains("пароль указан") })
            assertTrue(lines.none { it.contains("hunter2") })
            collector.cancel()
            link.disconnectUser(); sc.cancel()
        }
    }
}
