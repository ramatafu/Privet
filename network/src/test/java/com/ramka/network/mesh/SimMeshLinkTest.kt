package com.ramka.network.mesh

import com.ramka.domain.lora.RadioSendResult
import com.ramka.domain.lora.RadioState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
}
