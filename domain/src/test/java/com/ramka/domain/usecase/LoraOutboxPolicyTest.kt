package com.ramka.domain.usecase

import com.ramka.domain.model.AppMessage
import com.ramka.domain.model.Contact
import com.ramka.domain.model.DeliveryFailure
import com.ramka.domain.model.Message
import com.ramka.domain.model.MessageBody
import com.ramka.domain.model.MessageStatus
import com.ramka.domain.model.OutboxEntry
import com.ramka.domain.model.OutboxPolicy
import com.ramka.domain.model.OutboxPolicyResolver
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.repository.OutboxRepository
import com.ramka.domain.repository.TransportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Очередь исходящих для LoRa: порядок, 3 попытки по 5 с, FAILED, повтор. Без BLE и без Android: транспорт — заглушка. */
class LoraOutboxPolicyTest {

    private val t0 = 1_000_000L

    /** Outbox в памяти, ведёт себя как Room-реализация: due — по createdAt по возрастанию, причина неудачи сохраняется. */
    private class MemoryOutbox : OutboxRepository {
        val entries = LinkedHashMap<String, OutboxEntry>()
        override fun observePending(): Flow<List<OutboxEntry>> = MutableStateFlow(entries.values.toList())
        override suspend fun enqueue(entry: OutboxEntry) { entries[entry.messageLocalId] = entry }
        override suspend fun due(nowEpochMillis: Long) =
            entries.values.filter { it.nextAttemptAtEpochMillis <= nowEpochMillis }.sortedBy { it.createdAtEpochMillis }
        override suspend fun recordFailedAttempt(messageLocalId: String, attemptCount: Int, nextAttemptAtEpochMillis: Long) =
            recordFailedAttempt(messageLocalId, attemptCount, nextAttemptAtEpochMillis, null)
        override suspend fun recordFailedAttempt(messageLocalId: String, attemptCount: Int, nextAttemptAtEpochMillis: Long, lastError: String?) {
            entries[messageLocalId]?.let { entries[messageLocalId] = it.copy(attemptCount = attemptCount, nextAttemptAtEpochMillis = nextAttemptAtEpochMillis, lastError = lastError) }
        }
        override suspend fun remove(messageLocalId: String) { entries.remove(messageLocalId) }
    }

    private class OneContact(private val contact: Contact) : ContactRepository by StubContactRepository() {
        override suspend fun getContact(localId: String): Contact? = contact.takeIf { it.localId == localId }
    }

    /** «Нода»: пока [up] = false, отправка не удаётся; успешные тексты запоминаются по порядку. */
    private class ScriptedTransport(var up: Boolean) : TransportRepository {
        var attempts = 0
        val sentTexts = mutableListOf<String>()
        var permanent = false
        var lastFailure: DeliveryFailure? = null
        override suspend fun sendEncryptedPacket(contact: Contact, packet: ByteArray): Boolean {
            attempts++
            if (!up) {
                lastFailure = if (permanent) DeliveryFailure("текст длиннее лимита", permanent = true) else DeliveryFailure("нода не подключена")
                return false
            }
            (AppMessage.decode(packet) as? AppMessage.Text)?.let { sentTexts += it.text }
            lastFailure = null
            return true
        }
        override fun incomingPackets(): Flow<Pair<ByteArray, ByteArray>> = emptyFlow()
    }

    private class Rig(up: Boolean, policy: OutboxPolicy) {
        val peer: Contact = runBlocking { StubContactRepository().getOrCreateSelfContact().copy(localId = "c1", alias = "Б", isSelf = false) }
        val messages = StubMessageRepository()
        val outbox = MemoryOutbox()
        val transport = ScriptedTransport(up)
        val resolver = OutboxPolicyResolver { policy }
        private val attempt = AttemptDeliveryUseCase(OneContact(peer), transport)
        val send = SendMessageUseCase(OneContact(peer), messages, outbox, attempt, resolver) { transport.lastFailure }
        val process = ProcessOutboxUseCase(outbox, messages, attempt, policyResolver = resolver) { transport.lastFailure }
        fun status(id: String) = messages.all().first { it.localId == id }.status
    }

    @Test fun `five messages sent while the node is up leave in order and the queue is empty`() = runBlocking {
        val rig = Rig(up = true, policy = OutboxPolicy.Limited())
        val ids = (1..5).map { rig.send("c1", "сообщение $it", t0 + it).localId }
        assertEquals((1..5).map { "сообщение $it" }, rig.transport.sentTexts)
        assertTrue(ids.all { rig.status(it) == MessageStatus.SENT })
        assertTrue(rig.outbox.entries.isEmpty())
    }

    @Test fun `five queued messages are sent oldest first once the node comes up`() = runBlocking {
        val rig = Rig(up = false, policy = OutboxPolicy.Limited(maxAttempts = 10)) // много попыток: проверяем порядок, а не отказ
        (1..5).forEach { rig.send("c1", "m$it", t0 + it) }
        assertEquals(5, rig.outbox.entries.size)
        rig.transport.up = true
        rig.process.processDueLimited(t0 + 10_000)
        assertEquals((1..5).map { "m$it" }, rig.transport.sentTexts)
        assertTrue(rig.outbox.entries.isEmpty())
    }

    @Test fun `a failing message is tried three times five seconds apart and then fails`() = runBlocking {
        val rig = Rig(up = false, policy = OutboxPolicy.Limited(maxAttempts = 3, retryDelayMs = 5_000))
        val id = rig.send("c1", "привет", t0).localId // попытка 1
        assertEquals(1, rig.transport.attempts)
        assertEquals(1, rig.outbox.entries.getValue(id).attemptCount)
        assertEquals(t0 + 5_000, rig.outbox.entries.getValue(id).nextAttemptAtEpochMillis)

        rig.process.processDueLimited(t0 + 4_999) // ещё рано
        assertEquals(1, rig.transport.attempts)

        rig.process.processDueLimited(t0 + 5_000) // попытка 2
        assertEquals(2, rig.transport.attempts)
        assertEquals(MessageStatus.SENDING, rig.status(id))
        assertEquals(t0 + 10_000, rig.outbox.entries.getValue(id).nextAttemptAtEpochMillis)
        assertEquals("нода не подключена", rig.outbox.entries.getValue(id).lastError)

        rig.process.processDueLimited(t0 + 10_000) // попытка 3 — последняя
        assertEquals(3, rig.transport.attempts)
        assertEquals(MessageStatus.FAILED, rig.status(id))
        assertNull(rig.outbox.entries[id])

        rig.process.processDueLimited(t0 + 60_000) // дальше сама очередь не отправляет
        assertEquals(3, rig.transport.attempts)
    }

    @Test fun `a message that succeeds on the second attempt is sent and leaves the queue`() = runBlocking {
        val rig = Rig(up = false, policy = OutboxPolicy.Limited())
        val id = rig.send("c1", "дойдёт", t0).localId
        rig.transport.up = true
        rig.process.processDueLimited(t0 + 5_000)
        assertEquals(MessageStatus.SENT, rig.status(id))
        assertTrue(rig.outbox.entries.isEmpty())
        assertEquals(listOf("дойдёт"), rig.transport.sentTexts)
    }

    @Test fun `a forced retry on reconnect does not use up an attempt`() = runBlocking {
        val rig = Rig(up = false, policy = OutboxPolicy.Limited())
        val id = rig.send("c1", "x", t0).localId
        rig.process.processAll(t0 + 1)
        assertEquals(1, rig.outbox.entries.getValue(id).attemptCount)
    }

    @Test fun `the default backoff policy never gives up (LAN behaviour is unchanged)`() = runBlocking {
        val rig = Rig(up = false, policy = OutboxPolicy.Backoff)
        val id = rig.send("c1", "офлайн", t0).localId
        var now = t0
        repeat(6) {
            now = rig.outbox.entries.getValue(id).nextAttemptAtEpochMillis.coerceAtLeast(now)
            rig.process.processDue(now)
        }
        assertEquals(MessageStatus.SENDING, rig.status(id))
        assertNotNull(rig.outbox.entries[id])
        assertEquals(6, rig.outbox.entries.getValue(id).attemptCount)
    }

    @Test fun `processDueLimited leaves entries of other policies alone`() = runBlocking {
        val rig = Rig(up = false, policy = OutboxPolicy.Backoff)
        rig.send("c1", "lan", t0)
        val before = rig.transport.attempts
        rig.process.processDueLimited(t0 + 1_000_000)
        assertEquals(before, rig.transport.attempts)
    }

    @Test fun `retry returns a failed message to the queue from scratch`() = runBlocking {
        val rig = Rig(up = false, policy = OutboxPolicy.Limited(maxAttempts = 1))
        val id = rig.send("c1", "ещё раз", t0).localId // одна попытка: сразу FAILED
        assertEquals(MessageStatus.FAILED, rig.status(id))
        assertTrue(rig.outbox.entries.isEmpty())

        val retry = RetryMessageUseCase(rig.messages, rig.outbox)
        assertTrue(retry(id, t0 + 100))
        assertEquals(MessageStatus.SENDING, rig.status(id))
        val entry = rig.outbox.entries.getValue(id)
        assertEquals(0, entry.attemptCount)
        assertEquals(t0 + 100, entry.nextAttemptAtEpochMillis)

        assertFalse("повтор не нужен, если сообщение не FAILED", retry(id, t0 + 200))
    }

    @Test fun `a permanent failure fails the message at once without retries`() = runBlocking {
        val rig = Rig(up = false, policy = OutboxPolicy.Limited())
        rig.transport.permanent = true
        val id = rig.send("c1", "слишком длинный", t0).localId
        assertEquals(1, rig.transport.attempts)
        assertEquals(MessageStatus.FAILED, rig.status(id))
        assertTrue(rig.outbox.entries.isEmpty())
        rig.process.processDueLimited(t0 + 60_000)
        assertEquals(1, rig.transport.attempts)
    }

    @Test fun `a permanent failure found on a retry stops further attempts`() = runBlocking {
        val rig = Rig(up = false, policy = OutboxPolicy.Limited())
        val id = rig.send("c1", "x", t0).localId // обычная неудача: попытка 1
        rig.transport.permanent = true
        rig.process.processDueLimited(t0 + 5_000) // попытка 2: теперь неудача постоянная
        assertEquals(2, rig.transport.attempts)
        assertEquals(MessageStatus.FAILED, rig.status(id))
        assertNull(rig.outbox.entries[id])
    }
}
