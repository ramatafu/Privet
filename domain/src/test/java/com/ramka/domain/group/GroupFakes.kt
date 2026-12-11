package com.ramka.domain.group

import com.ramka.domain.model.AppMessage
import com.ramka.domain.model.Contact
import com.ramka.domain.model.Group
import com.ramka.domain.model.KeyVerificationStatus
import com.ramka.domain.model.MessageStatus
import com.ramka.domain.model.NetworkAddress
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.repository.GroupRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Тестовый шифр (AES-GCM из JDK) в том же формате `nonce(24) ‖ шифртекст ‖ тег(16)`: логику групп проверяем без BouncyCastle. Настоящий XChaCha — в GroupCryptoTest. */
class TestCipher : GroupCipher {
    private val rnd = SecureRandom()
    override fun newKey() = ByteArray(32).also { rnd.nextBytes(it) }
    override fun seal(key: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val nonce = ByteArray(24).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce.copyOf(12)))
        c.updateAAD(aad)
        return nonce + c.doFinal(plaintext)
    }
    override fun open(key: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed.copyOf(12)))
        c.updateAAD(aad)
        c.doFinal(sealed, 24, sealed.size - 24)
    } catch (e: Exception) { null }
}

class InMemoryGroupKeyStore : GroupKeyStore {
    val keys = HashMap<String, ByteArray>(); val invites = HashMap<String, ByteArray>()
    override fun putKey(groupId: String, epoch: Int, key: ByteArray) { keys["$groupId/$epoch"] = key.copyOf() }
    override fun getKey(groupId: String, epoch: Int) = keys["$groupId/$epoch"]?.copyOf()
    override fun removeKeys(groupId: String) { keys.keys.removeAll { it.startsWith("$groupId/") } }
    override fun putInvite(groupId: String, packet: ByteArray) { invites[groupId] = packet.copyOf() }
    override fun getInvite(groupId: String) = invites[groupId]?.copyOf()
    override fun removeInvite(groupId: String) { invites.remove(groupId) }
}

class InMemoryGroupRepository : GroupRepository {
    val groups = MutableStateFlow<Map<String, Group>>(emptyMap())
    val messages = MutableStateFlow<List<GroupMessage>>(emptyList())
    val deliveries = MutableStateFlow<List<GroupDelivery>>(emptyList())
    val invites = MutableStateFlow<Map<String, PendingGroupInvite>>(emptyMap())

    override fun observeGroups(): Flow<List<Group>> = groups.map { it.values.toList() }
    override fun observeGroup(groupId: String): Flow<Group?> = groups.map { it[groupId] }
    override suspend fun getGroup(groupId: String) = groups.value[groupId]
    override suspend fun insertGroup(group: Group) { groups.value = groups.value + (group.groupId to group) }
    private fun Group.with(links: Map<String, String> = contactMemberIds, roster: List<RosterEntry> = this.roster, unread: Int = unreadCount) =
        Group(groupId, name, links.keys.toList(), groupKey, keyEpoch, createdAtEpochMillis, isCreator, creatorContactId, selfMemberId, creatorMemberId, links, roster, null, unread)

    override suspend fun markJoined(groupId: String, memberId: String) {
        val g = groups.value[groupId] ?: return
        groups.value = groups.value + (groupId to g.with(roster = g.roster.map { if (it.memberId == memberId) it.copy(joined = true) else it }))
    }
    override suspend fun bindMember(groupId: String, contactId: String, memberId: String) {
        val g = groups.value[groupId] ?: return
        groups.value = groups.value + (groupId to g.with(g.contactMemberIds.filter { it.key != contactId && it.value != memberId } + (contactId to memberId)))
    }
    override suspend fun unbindMember(groupId: String, memberId: String) {
        val g = groups.value[groupId] ?: return
        groups.value = groups.value + (groupId to g.with(g.contactMemberIds.filter { it.value != memberId }))
    }
    override suspend fun deleteGroup(groupId: String) {
        groups.value = groups.value - groupId
        messages.value = messages.value.filter { it.groupId != groupId }
        deliveries.value = deliveries.value.filter { it.groupId != groupId }
    }
    override fun observeMessages(groupId: String) = messages.map { l -> l.filter { it.groupId == groupId }.sortedBy { it.timestamp } }
    override suspend fun getMessage(id: String) = messages.value.firstOrNull { it.id == id }
    override suspend fun insertMessage(message: GroupMessage): Boolean {
        if (messages.value.any { it.id == message.id }) return false
        messages.value = messages.value + message; return true
    }
    override suspend fun updateMessageStatus(id: String, status: MessageStatus) {
        messages.value = messages.value.map { if (it.id == id) GroupMessage(it.id, it.groupId, it.senderMemberId, it.text, it.encryptedPayload, it.outgoing, status, it.timestamp) else it }
    }
    override suspend fun deleteMessage(id: String) {
        messages.value = messages.value.filter { it.id != id }; deliveries.value = deliveries.value.filter { it.messageId != id }
    }
    override suspend fun incrementUnread(groupId: String) { val g = groups.value[groupId] ?: return; groups.value = groups.value + (groupId to g.with(unread = g.unreadCount + 1)) }
    override suspend fun resetUnread(groupId: String) { val g = groups.value[groupId] ?: return; groups.value = groups.value + (groupId to g.with(unread = 0)) }
    override suspend fun upsertDelivery(delivery: GroupDelivery) {
        deliveries.value = deliveries.value.filterNot { it.messageId == delivery.messageId && it.contactId == delivery.contactId } + delivery
    }
    override suspend fun getDelivery(messageId: String, contactId: String) = deliveries.value.firstOrNull { it.messageId == messageId && it.contactId == contactId }
    override suspend fun deliveriesOf(messageId: String) = deliveries.value.filter { it.messageId == messageId }
    override suspend fun pendingDeliveriesTo(contactId: String) = deliveries.value.filter { it.contactId == contactId && it.state == DeliveryState.PENDING }
    override suspend fun dueDeliveries(nowEpochMillis: Long) = deliveries.value.filter { (it.state == DeliveryState.PENDING || it.state == DeliveryState.SENT) && it.nextAttemptAt <= nowEpochMillis }
    override fun observeInvites() = invites.map { it.values.toList() }
    override suspend fun getInvite(groupId: String) = invites.value[groupId]
    override suspend fun putInvite(invite: PendingGroupInvite) { invites.value = invites.value + (invite.groupId to invite) }
    override suspend fun removeInvite(groupId: String) { invites.value = invites.value - groupId }
}

class FakeContacts : ContactRepository {
    val all = LinkedHashMap<String, Contact>()
    fun add(id: String, alias: String, self: Boolean = false) { all[id] = Contact(id, alias, ByteArray(32), ByteArray(32), null, KeyVerificationStatus.UNVERIFIED, 0, isSelf = self) }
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

/**
 * Несколько «устройств» в одной сети без реального транспорта: каждое со своей БД, ключами и контактами. Контакты именуются парой
 * («у A контакт B» = id `A>B`), как в жизни — у каждого устройства свой локальный id для одного и того же человека.
 */
class GroupNet(names: List<String>, val assist: Boolean = false, val ackTimeout: Long = 0L, val policy: (String) -> com.ramka.domain.model.OutboxPolicy = { com.ramka.domain.model.OutboxPolicy.Backoff }) {
    /** «Вне зоны»: пары устройств, которые не слышат друг друга, хотя оба онлайн (дальность BLE). */
    val blocked = HashSet<Pair<String, String>>()
    /** Получатель принимает пакет, но подтверждение не доходит (соединение закрыли, не прочитав). */
    @Volatile var dropAcks = false
    var clock = 1_000_000L
    val online = names.associateWith { true }.toMutableMap()
    /** Все пакеты, ушедшие по сети (получатель, байты AppMessage) — для проверок «ключ не в открытом виде». */
    val wire = ArrayList<Triple<String, String, ByteArray>>()

    inner class Device(val name: String) {
        val repo = InMemoryGroupRepository(); val keys = InMemoryGroupKeyStore(); val contacts = FakeContacts()
        /** Принятые пользователем в личные чаты сообщения: групповой пакет сюда попадать не должен. */
        val personal = ArrayList<String>()
        lateinit var service: GroupService
        fun cid(other: String) = "$name>$other"
    }

    val devices = names.associateWith { Device(it) }
    operator fun get(name: String) = devices.getValue(name)

    init {
        for ((n, d) in devices) {
            for (o in names) if (o != n) d.contacts.add(d.cid(o), o)
            d.service = GroupService(
                d.repo, d.contacts, d.keys, TestCipher(),
                send = { contactId, payload -> deliver(n, contactId, payload) },
                policy = { cid -> policy(cid) }, now = { clock }, assistRelay = { assist }, ackTimeoutMs = { ackTimeout }
            )
        }
    }

    private suspend fun deliver(from: String, contactId: String, payload: ByteArray): Boolean {
        val to = contactId.substringAfter('>')
        if (online[to] != true || online[from] != true || (from to to) in blocked || (to to from) in blocked) return false
        wire += Triple(from, to, payload)
        val text = AppMessage.decode(payload) as AppMessage.Text
        val target = this[to]
        val consumed = target.service.handleIncoming(target.cid(from), text) {
            if (!dropAcks) this[from].service.onDeliveredAck(this[from].cid(to), text.messageId)
        }
        if (!consumed) target.personal += text.text
        return true
    }

    /** Связать участников группы со своими контактами по имени (в тестах имя контакта = имя устройства = имя в ростере). */
    suspend fun bindAll(groupId: String) {
        for (d in devices.values) {
            val g = d.repo.getGroup(groupId) ?: continue
            for (r in g.roster) {
                if (r.memberId == g.selfMemberId || r.memberId in g.contactMemberIds.values) continue
                val c = d.contacts.all.values.firstOrNull { it.alias == r.name } ?: continue
                d.service.bindMember(groupId, r.memberId, c.localId)
            }
        }
    }

    /** Выдержать время и заправить очереди всех устройств (имитация периодической «заправки» в приложении). */
    suspend fun tick(ms: Long = 60_000) { clock += ms; devices.values.forEach { it.service.processDue() } }
}
