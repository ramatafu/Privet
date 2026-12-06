package com.ramka.network.local

import com.ramka.crypto.keys.KeyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket

/** Сервер LAN сообщает, что слушает, а неудача открыть порт не молчит: повторы, события, состояние Failed. */
class SecureLanChannelServerStateTest {

    private fun keys() = KeyManager(TestKeyValueStore())

    @Test fun `server reports Listening and logs the port, then Stopped`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val channel = SecureLanChannel(keys(), port) { null }
        val events = mutableListOf<String>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope.launch { channel.events.collect { events += it } }
        val job = channel.incomingMessages(scope).onEach { }.launchIn(scope)

        withTimeout(5_000) { channel.serverState.first { it is LanServerState.Listening } }
        assertEquals(LanServerState.Listening(port), channel.serverState.value)
        assertEquals(port, channel.listenPort)
        job.cancel()
        withTimeout(5_000) { channel.serverState.first { it is LanServerState.Stopped } }
        scope.cancel()
        assertTrue(events.joinToString("\n"), events.any { it.contains("сервер запущен на порту $port") })
    }

    @Test fun `a busy port is retried, reported in the log and ends as Failed`() = runBlocking {
        ServerSocket(0).use { blocker ->
            val port = blocker.localPort
            val channel = SecureLanChannel(keys(), port, bindRetries = 3, bindRetryDelayMillis = 10) { null }
            val events = mutableListOf<String>()
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            scope.launch { channel.events.collect { events += it } }

            val failure = runCatching { withTimeout(5_000) { channel.incomingMessages(scope).first() } }.exceptionOrNull()
            assertTrue("ожидали ошибку открытия порта", failure != null)
            assertTrue(channel.serverState.value is LanServerState.Failed)
            kotlinx.coroutines.delay(100) // дать собрать события
            scope.cancel()
            assertEquals(events.joinToString("\n"), 3, events.count { it.contains("не удалось открыть порт $port") })
        }
    }
}
