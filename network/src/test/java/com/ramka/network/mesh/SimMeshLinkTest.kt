package com.ramka.network.mesh

import com.ramka.crypto.lora.LoraCipher
import com.ramka.crypto.lora.LoraFrame
import com.ramka.crypto.lora.LoraRole
import com.ramka.domain.lora.LoraEnvelope
import com.ramka.domain.lora.RadioSendResult
import com.ramka.domain.lora.RadioState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Полный цикл MeshtasticClient ↔ SimMeshLink без железа. */
class SimMeshLinkTest {

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun setup(echo: Boolean = true): Triple<SimMeshLink, MeshtasticClient, CoroutineScope> {
        val sc = scope()
        val link = SimMeshLink(sc, echo = echo, echoDelayMs = 20)
        val client = MeshtasticClient(link, sc, MeshtasticConfig(heartbeatIntervalMs = 0)).also { it.start() }
        return Triple(link, client, sc)
    }

    private suspend fun MeshtasticClient.awaitReady(): RadioState.Ready =
        withTimeout(5_000) { state.first { it is RadioState.Ready } } as RadioState.Ready

    @Test fun `handshake brings client to Ready with node id and peer from NodeDB`() = runBlocking {
        val (link, client, sc) = setup()
        link.connect()
        val ready = client.awaitReady()
        assertEquals(link.ownNodeId, ready.ownNodeId)
        val peer = link.peers.first()
        assertEquals("Борис (sim)", client.nodes.value[peer.nodeId]?.longName)
        sc.cancel()
    }

    @Test fun `packet to a node is accepted and echoed back from that node`() = runBlocking {
        val (link, client, sc) = setup()
        link.connect()
        client.awaitReady()
        val target = "!deadbeef" // любой nodeId, например из QR
        val payload = ByteArray(40) { it.toByte() }
        assertTrue(client.send(target, payload) is RadioSendResult.Accepted)
        val back = withTimeout(5_000) { client.incoming.first() }
        assertEquals(target, back.fromNodeId)
        assertArrayEquals(payload, back.payload)
        sc.cancel()
    }

    @Test fun `echo can be turned off and injected packets still arrive`() = runBlocking {
        val (link, client, sc) = setup(echo = false)
        link.connect()
        client.awaitReady()
        client.send(link.peers.first().nodeId, byteArrayOf(1, 2, 3))
        link.injectFrom(link.peers.first().num, byteArrayOf(9, 9))
        val p = withTimeout(5_000) { client.incoming.first() }
        assertArrayEquals(byteArrayOf(9, 9), p.payload) // эха нет: первым пришло только внедрённое
        sc.cancel()
    }

    @Test fun `link drop returns client to Disconnected and reconnect gives Ready again`() = runBlocking {
        val (link, client, sc) = setup()
        link.connect()
        client.awaitReady()
        link.disconnectLink()
        withTimeout(5_000) { client.state.first { it is RadioState.Disconnected } }
        link.connect()
        client.awaitReady()
        sc.cancel()
    }

    private val secret = ByteArray(32) { (it * 7).toByte() }

    @Test fun `echo is decryptable when the resolver supplies the counterpart key (no registerPairing)`() = runBlocking {
        val (link, client, sc) = setup()
        link.pairingResolver = { id -> if (id == "!deadbeef") LoraCipher(secret, LoraRole.RESPONDER) else null }
        link.connect()
        client.awaitReady()
        val app = LoraCipher(secret, LoraRole.INITIATOR)
        val text = "привет".toByteArray()
        assertTrue(client.send("!deadbeef", app.seal(LoraFrame.TYPE_SINGLE, text)) is RadioSendResult.Accepted)
        val back = withTimeout(5_000) { client.incoming.first() }
        assertEquals("!deadbeef", back.fromNodeId)
        val opened = requireNotNull(app.open(back.payload)) { "эхо не открылось ключом приложения" }
        assertArrayEquals(text, opened.plaintext)
        sc.cancel()
    }

    @Test fun `without a pair the echo is raw bytes and the app cipher cannot open it`() = runBlocking {
        val (link, client, sc) = setup()
        link.connect()
        client.awaitReady()
        val app = LoraCipher(secret, LoraRole.INITIATOR)
        client.send("!deadbeef", app.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(1)))
        val back = withTimeout(5_000) { client.incoming.first() }
        assertNull(app.open(back.payload)) // направления ключей разные: собственный кадр обратно не откроется
        sc.cancel()
    }

    @Test fun `events explain why there is no echo`() = runBlocking {
        val (link, client, sc) = setup()
        val seen = mutableListOf<String>()
        val collector = kotlinx.coroutines.GlobalScope.launch(Dispatchers.Unconfined) { link.events.collect { seen += it } }
        link.connect()
        client.awaitReady()
        client.send("!deadbeef", byteArrayOf(1, 2, 3))
        withTimeout(5_000) { client.incoming.first() }
        collector.cancel()
        assertTrue(seen.joinToString("\n"), seen.any { it.contains("пары для !deadbeef нет") })
        sc.cancel()
    }

    @Test fun `hello from the app is accepted and never echoed back`() = runBlocking {
        val (link, client, sc) = setup()
        link.pairingResolver = { id -> if (id == "!deadbeef") LoraCipher(secret, LoraRole.INITIATOR) else null }
        link.connect()
        client.awaitReady()
        val app = LoraCipher(secret, LoraRole.RESPONDER) // приложение отсканировало QR симулятора
        val hello = LoraEnvelope().encodeHello(link.ownNodeId, "Privet")
        assertTrue(client.send("!deadbeef", app.seal(hello.type, hello.inner)) is RadioSendResult.Accepted)
        assertNull(withTimeoutOrNull(700) { client.incoming.first() }) // эха «привета» нет
        sc.cancel()
    }

    @Test fun `packet addressed to our own node is echoed from the first simulated peer`() = runBlocking {
        val (link, client, sc) = setup()
        link.pairingResolver = { id -> if (id == link.ownNodeId) LoraCipher(secret, LoraRole.RESPONDER) else null }
        link.connect()
        client.awaitReady()
        val app = LoraCipher(secret, LoraRole.INITIATOR)
        client.send(link.ownNodeId, app.seal(LoraFrame.TYPE_SINGLE, byteArrayOf(5, 6)))
        val back = withTimeout(5_000) { client.incoming.first() }
        assertEquals(link.peers.first().nodeId, back.fromNodeId)
        assertArrayEquals(byteArrayOf(5, 6), requireNotNull(app.open(back.payload)).plaintext)
        sc.cancel()
    }
}
