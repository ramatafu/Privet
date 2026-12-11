package com.ramka.network.ble

import com.ramka.domain.group.DeliveryKind
import com.ramka.domain.group.DeliveryState
import com.ramka.domain.group.GroupCipher
import com.ramka.domain.group.GroupDelivery
import com.ramka.domain.group.GroupKeyStore
import com.ramka.domain.group.GroupMessage
import com.ramka.domain.group.GroupService
import com.ramka.domain.group.GroupWire
import com.ramka.domain.group.PendingGroupInvite
import com.ramka.domain.group.RosterEntry
import com.ramka.domain.model.AppMessage
import com.ramka.domain.model.Contact
import com.ramka.domain.model.Group
import com.ramka.domain.model.KeyVerificationStatus
import com.ramka.domain.model.Message
import com.ramka.domain.model.MessageDirection
import com.ramka.domain.model.MessageStatus
import com.ramka.domain.model.NetworkAddress
import com.ramka.domain.model.OutboxEntry
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.repository.GroupRepository
import com.ramka.domain.repository.MessageRepository
import com.ramka.domain.repository.OutboxRepository
import com.ramka.domain.usecase.AttemptDeliveryUseCase
import com.ramka.domain.usecase.HandleIncomingTextUseCase
import com.ramka.domain.usecase.ProcessOutboxUseCase
import com.ramka.domain.usecase.SendMessageUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// ---------- in-memory репозитории (копии тестовых двойников из :domain — тесты модулей друг другу не видны) ----------

class MemContacts : ContactRepository {
    val all = LinkedHashMap<String, Contact>()
    fun byKey(key: ByteArray) = all.values.firstOrNull { it.publicKey.contentEquals(key) }
    override fun observeContacts(): Flow<List<Contact>> = MutableStateFlow(all.values.toList())
    override suspend fun getContact(localId: String) = all[localId]
    override suspend fun addContact(contact: Contact) { all[contact.localId] = contact }
    override suspend fun getOrCreateSelfContact(): Contact = TODO()
    override suspend fun updateAlias(localId: String, alias: String) {}
    override suspend fun updateNodeId(localId: String, nodeId: String?) {}
    override suspend fun updatePhotoUri(localId: String, photoUri: String?) {}
    override suspend fun updateLastKnownAddress(localId: String, address: NetworkAddress) {}
    override suspend fun markKeyChanged(localId: String, newPublicKey: ByteArray) {}
    override suspend fun removeContact(localId: String) { all.remove(localId) }
    override suspend fun incrementUnreadCount(localId: String) {}
    override suspend fun resetUnreadCount(localId: String) {}
}

class MemMessages : MessageRepository {
    val store = java.util.concurrent.CopyOnWriteArrayList<Message>()
    override fun observeMessages(contactId: String): Flow<List<Message>> = MutableStateFlow(store.filter { it.contactId == contactId })
    override suspend fun getMessage(localId: String) = store.firstOrNull { it.localId == localId }
    override suspend fun saveOutgoing(message: Message) { store += message }
    override suspend fun saveIncoming(message: Message) { synchronized(store) { store += message } }
    override suspend fun updateStatus(localId: String, status: MessageStatus) { synchronized(store) { val i = store.indexOfFirst { it.localId == localId }; if (i >= 0) store[i] = store[i].copy(status = status) } }
    override suspend fun markReadAckSent(localId: String) {}
    override suspend fun deleteMessage(localId: String) { store.removeAll { it.localId == localId } }
    override suspend fun deleteAllForContact(contactId: String) { store.removeAll { it.contactId == contactId } }
    override suspend fun pendingForContact(contactId: String) = store.filter { it.contactId == contactId && it.status == MessageStatus.SENDING }
    override suspend fun incomingWithoutReadAck(contactId: String) = store.filter { it.contactId == contactId && it.direction == MessageDirection.INCOMING && !it.readAckSent }
    override suspend fun findIncomingByRemoteId(contactId: String, remoteMessageId: String) =
        store.firstOrNull { it.contactId == contactId && it.direction == MessageDirection.INCOMING && it.remoteMessageId == remoteMessageId }
    override suspend fun updateFileProgress(localId: String, progress: Int) {}
    override suspend fun updateFileUri(localId: String, uri: String) {}
    override suspend fun failInterruptedFileTransfers() {}
}

class MemOutbox : OutboxRepository {
    val entries = java.util.concurrent.CopyOnWriteArrayList<OutboxEntry>()
    override fun observePending(): Flow<List<OutboxEntry>> = MutableStateFlow(entries.toList())
    override suspend fun enqueue(entry: OutboxEntry) { synchronized(entries) { entries.removeAll { it.messageLocalId == entry.messageLocalId }; entries += entry } }
    override suspend fun due(nowEpochMillis: Long) = entries.filter { it.nextAttemptAtEpochMillis <= nowEpochMillis }
    override suspend fun recordFailedAttempt(messageLocalId: String, attemptCount: Int, nextAttemptAtEpochMillis: Long) {
        synchronized(entries) {
            val i = entries.indexOfFirst { it.messageLocalId == messageLocalId }
            if (i >= 0) entries[i] = entries[i].copy(attemptCount = attemptCount, nextAttemptAtEpochMillis = nextAttemptAtEpochMillis)
        }
    }
    override suspend fun remove(messageLocalId: String) { synchronized(entries) { entries.removeAll { it.messageLocalId == messageLocalId } } }
}

class MemGroupKeys : GroupKeyStore {
    val keys = HashMap<String, ByteArray>(); val invites = HashMap<String, ByteArray>()
    override fun putKey(groupId: String, epoch: Int, key: ByteArray) { keys["$groupId/$epoch"] = key.copyOf() }
    override fun getKey(groupId: String, epoch: Int) = keys["$groupId/$epoch"]?.copyOf()
    override fun removeKeys(groupId: String) { keys.keys.removeAll { it.startsWith("$groupId/") } }
    override fun putInvite(groupId: String, packet: ByteArray) { invites[groupId] = packet.copyOf() }
    override fun getInvite(groupId: String) = invites[groupId]?.copyOf()
    override fun removeInvite(groupId: String) { invites.remove(groupId) }
}

class MemGroups : GroupRepository {
    val groups = MutableStateFlow<Map<String, Group>>(emptyMap())
    val messages = MutableStateFlow<List<GroupMessage>>(emptyList())
    val deliveries = MutableStateFlow<List<GroupDelivery>>(emptyList())
    val invites = MutableStateFlow<Map<String, PendingGroupInvite>>(emptyMap())
    private fun Group.with(links: Map<String, String> = contactMemberIds, roster: List<RosterEntry> = this.roster, unread: Int = unreadCount) =
        Group(groupId, name, links.keys.toList(), groupKey, keyEpoch, createdAtEpochMillis, isCreator, creatorContactId, selfMemberId, creatorMemberId, links, roster, null, unread)
    override fun observeGroups() = groups.map { it.values.toList() }
    override fun observeGroup(groupId: String) = groups.map { it[groupId] }
    override suspend fun getGroup(groupId: String) = groups.value[groupId]
    override suspend fun insertGroup(group: Group) { groups.value = groups.value + (group.groupId to group) }
    override suspend fun markJoined(groupId: String, memberId: String) { val g = groups.value[groupId] ?: return; groups.value = groups.value + (groupId to g.with(roster = g.roster.map { if (it.memberId == memberId) it.copy(joined = true) else it })) }
    override suspend fun bindMember(groupId: String, contactId: String, memberId: String) { val g = groups.value[groupId] ?: return; groups.value = groups.value + (groupId to g.with(g.contactMemberIds.filter { it.key != contactId && it.value != memberId } + (contactId to memberId))) }
    override suspend fun unbindMember(groupId: String, memberId: String) { val g = groups.value[groupId] ?: return; groups.value = groups.value + (groupId to g.with(g.contactMemberIds.filter { it.value != memberId })) }
    override suspend fun deleteGroup(groupId: String) { groups.value = groups.value - groupId; messages.value = messages.value.filter { it.groupId != groupId }; deliveries.value = deliveries.value.filter { it.groupId != groupId } }
    override fun observeMessages(groupId: String) = messages.map { l -> l.filter { it.groupId == groupId }.sortedBy { it.timestamp } }
    override suspend fun getMessage(id: String) = messages.value.firstOrNull { it.id == id }
    override suspend fun insertMessage(message: GroupMessage): Boolean = synchronized(this) { if (messages.value.any { it.id == message.id }) false else { messages.value = messages.value + message; true } }
    override suspend fun updateMessageStatus(id: String, status: MessageStatus) { messages.value = messages.value.map { if (it.id == id) GroupMessage(it.id, it.groupId, it.senderMemberId, it.text, it.encryptedPayload, it.outgoing, status, it.timestamp) else it } }
    override suspend fun deleteMessage(id: String) { messages.value = messages.value.filter { it.id != id }; deliveries.value = deliveries.value.filter { it.messageId != id } }
    override suspend fun incrementUnread(groupId: String) { val g = groups.value[groupId] ?: return; groups.value = groups.value + (groupId to g.with(unread = g.unreadCount + 1)) }
    override suspend fun resetUnread(groupId: String) { val g = groups.value[groupId] ?: return; groups.value = groups.value + (groupId to g.with(unread = 0)) }
    override suspend fun upsertDelivery(delivery: GroupDelivery) { synchronized(this) { deliveries.value = deliveries.value.filterNot { it.messageId == delivery.messageId && it.contactId == delivery.contactId } + delivery } }
    override suspend fun getDelivery(messageId: String, contactId: String) = deliveries.value.firstOrNull { it.messageId == messageId && it.contactId == contactId }
    override suspend fun deliveriesOf(messageId: String) = deliveries.value.filter { it.messageId == messageId }
    override suspend fun pendingDeliveriesTo(contactId: String) = deliveries.value.filter { it.contactId == contactId && it.state == DeliveryState.PENDING }
    override suspend fun dueDeliveries(nowEpochMillis: Long) = deliveries.value.filter { (it.state == DeliveryState.PENDING || it.state == DeliveryState.SENT) && it.nextAttemptAt <= nowEpochMillis }
    override fun observeInvites() = invites.map { it.values.toList() }
    override suspend fun getInvite(groupId: String) = invites.value[groupId]
    override suspend fun putInvite(invite: PendingGroupInvite) { invites.value = invites.value + (invite.groupId to invite) }
    override suspend fun removeInvite(groupId: String) { invites.value = invites.value - groupId }
}

class AesGroupCipher : GroupCipher {
    private val rnd = SecureRandom()
    override fun newKey() = ByteArray(32).also { rnd.nextBytes(it) }
    override fun seal(key: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val nonce = ByteArray(24).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce.copyOf(12))); c.updateAAD(aad)
        return nonce + c.doFinal(plaintext)
    }
    override fun open(key: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed.copyOf(12))); c.updateAAD(aad)
        c.doFinal(sealed, 24, sealed.size - 24)
    } catch (e: Exception) { null }
}

/**
 * Полный «телефон» для интеграционных тестов: прямое BLE ([Phone]) + настоящие use case личных сообщений (SendMessage, ProcessOutbox, HandleIncomingText)
 * и GroupService на in-memory репозиториях. Склейка приёма повторяет `IncomingMessageProcessor` (текст → сохранить → DeliveredAck; ack → статус).
 */
class Node(val name: String, val air: FakeBleAir, val scope: CoroutineScope, chunk: Int = 200, maxConnections: Int = 2, sightingTtlMs: Long = 30_000L, autoScanMs: Long = 0L) {
    val phone = Phone(name, air, scope, chunk, maxConnections = maxConnections, sightingTtlMs = sightingTtlMs, autoScanMs = autoScanMs)
    val contacts = MemContacts(); val messages = MemMessages(); val outbox = MemOutbox()
    val groupRepo = MemGroups(); val groupKeys = MemGroupKeys()
    val transport = BleDirectTransportRepository(phone.link)
    val attempt = AttemptDeliveryUseCase(contacts, transport)
    val send = SendMessageUseCase(contacts, messages, outbox, attempt)
    val process = ProcessOutboxUseCase(outbox, messages, attempt)
    private val handleText = HandleIncomingTextUseCase(messages, contacts)
    val groups = GroupService(groupRepo, contacts, groupKeys, AesGroupCipher(), send = { cid, payload -> attempt(cid, payload) }, assistRelay = { phone.link.enabled.value }, ackTimeoutMs = { 1_000L })
    val groupTexts get() = groupRepo.messages.value.map { it.text }
    fun cid(other: Node) = "$name>${other.name}"

    init {
        // как ConnectionRestoredResender: связь появилась → повторить всё накопленное (личные и групповые)
        val onReachable: (ByteArray) -> Unit = { key ->
            scope.launch {
                process.processAll(System.currentTimeMillis())
                contacts.byKey(key)?.let { groups.onContactReachable(it.localId) }
            }
        }
        phone.peerCallback = onReachable; phone.seenCallback = onReachable
        // как GroupDeliveryPump в приложении (там раз в 5 с): регулярная «заправка» очереди — повторы без подтверждения и по сроку
        scope.launch { while (true) { delay(250); try { groups.processDue() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { } } }
        transport.incomingPackets().onEach { (sender, packet) -> onPacket(sender, packet) }.launchIn(scope)
    }

    private suspend fun onPacket(sender: ByteArray, packet: ByteArray) {
        val contact = contacts.byKey(sender) ?: return
        when (val m = AppMessage.decode(packet)) {
            is AppMessage.Text -> {
                val ack = suspend { scope.launch { delay(ACK_DELAY_MS); attempt(contact.localId, AppMessage.DeliveredAck(m.messageId).encode()) }; Unit }
                if (GroupWire.isGroupText(m.text)) groups.handleIncoming(contact.localId, m) { ack() }
                else handleText(contact.localId, m, System.currentTimeMillis()) { id -> scope.launch { delay(ACK_DELAY_MS); attempt(contact.localId, AppMessage.DeliveredAck(id).encode()) }; Unit }
            }
            is AppMessage.DeliveredAck -> { messages.updateStatus(m.messageLocalId, MessageStatus.DELIVERED); groups.onDeliveredAck(contact.localId, m.messageLocalId) }
            else -> Unit
        }
    }

    /** Считать [other] контактом (как после обмена QR): запись в репозитории и ключи для BLE. */
    suspend fun know(other: Node) {
        contacts.addContact(Contact(cid(other), other.name, other.phone.identity.x25519Public, other.phone.identity.ed25519Public, null, KeyVerificationStatus.VERIFIED_BY_QR, 0))
        phone.know(other.phone)
    }

    fun status(id: String) = messages.store.firstOrNull { it.localId == id }?.status
    fun incomingTexts(): List<String> = messages.store.filter { it.direction == MessageDirection.INCOMING }.mapNotNull { (it.body as? com.ramka.domain.model.MessageBody.Text)?.text }
}

/** Как `DelayedAckSender` в приложении: подтверждение уходит с небольшой задержкой (в бою — случайной, против анализа трафика). */
private const val ACK_DELAY_MS = 60L
