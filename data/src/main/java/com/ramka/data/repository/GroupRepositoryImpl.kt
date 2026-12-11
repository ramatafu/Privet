package com.ramka.data.repository

import com.ramka.domain.group.DeliveryKind
import com.ramka.domain.group.DeliveryState
import com.ramka.domain.group.GroupDelivery
import com.ramka.domain.group.GroupMessage
import com.ramka.domain.group.PendingGroupInvite
import com.ramka.domain.group.RosterEntry
import com.ramka.domain.model.Group
import com.ramka.domain.model.MessageStatus
import com.ramka.domain.repository.GroupRepository
import com.ramka.storage.db.GroupDao
import com.ramka.storage.db.GroupDeliveryEntity
import com.ramka.storage.db.GroupEntity
import com.ramka.storage.db.GroupInviteEntity
import com.ramka.storage.db.GroupMemberEntity
import com.ramka.storage.db.GroupMessageEntity
import com.ramka.storage.db.GroupRosterEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/** Room-реализация [GroupRepository]. Ключи групп сюда не попадают (см. [com.ramka.domain.group.GroupKeyStore]). */
class GroupRepositoryImpl(private val dao: GroupDao) : GroupRepository {

    override fun observeGroups(): Flow<List<Group>> =
        combine(dao.observeGroups(), dao.observeAllMembers(), dao.observeAllRoster(), dao.observeLastMessages()) { groups, members, roster, last ->
            val m = members.groupBy { it.groupId }; val r = roster.groupBy { it.groupId }; val l = last.groupBy { it.groupId }
            groups.map { g -> g.toDomain(m[g.groupId].orEmpty(), r[g.groupId].orEmpty(), l[g.groupId]?.maxByOrNull { it.timestamp }) }
        }

    override fun observeGroup(groupId: String): Flow<Group?> =
        combine(dao.observeGroup(groupId), dao.observeMembers(groupId), dao.observeRoster(groupId)) { g, members, roster ->
            g?.toDomain(members, roster, null)
        }

    override suspend fun getGroup(groupId: String): Group? =
        dao.getGroup(groupId)?.toDomain(dao.getMembers(groupId), dao.getRoster(groupId), null)

    override suspend fun insertGroup(group: Group) {
        dao.insertGroupFull(
            GroupEntity(
                group.groupId, group.name, ByteArray(0), group.keyEpoch, group.createdAtEpochMillis, group.isCreator,
                group.creatorContactId, group.selfMemberId, group.creatorMemberId, group.unreadCount
            ),
            group.members.map { GroupMemberEntity(group.groupId, it, group.contactMemberIds[it].orEmpty()) },
            group.roster.map { GroupRosterEntity(group.groupId, it.memberId, it.name, it.joined) }
        )
    }

    override suspend fun incrementUnread(groupId: String) = dao.incrementUnread(groupId)
    override suspend fun resetUnread(groupId: String) = dao.resetUnread(groupId)
    override suspend fun deleteMessage(id: String) = dao.deleteMessageLocally(id)
    override suspend fun markJoined(groupId: String, memberId: String) = dao.markJoined(groupId, memberId)
    override suspend fun bindMember(groupId: String, contactId: String, memberId: String) = dao.bindMember(groupId, contactId, memberId)
    override suspend fun unbindMember(groupId: String, memberId: String) = dao.unbindMember(groupId, memberId)
    override suspend fun deleteGroup(groupId: String) = dao.deleteGroup(groupId)

    override fun observeMessages(groupId: String): Flow<List<GroupMessage>> = dao.observeMessages(groupId).map { l -> l.map { it.toDomain() } }
    override suspend fun getMessage(id: String): GroupMessage? = dao.getMessage(id)?.toDomain()

    override suspend fun insertMessage(message: GroupMessage): Boolean = dao.insertMessage(
        GroupMessageEntity(message.id, message.groupId, message.senderMemberId, message.text, message.encryptedPayload, message.outgoing, message.status.name, message.timestamp)
    ) != -1L

    override suspend fun updateMessageStatus(id: String, status: MessageStatus) = dao.updateMessageStatus(id, status.name)

    override suspend fun upsertDelivery(delivery: GroupDelivery) = dao.upsertDelivery(delivery.toEntity())
    override suspend fun getDelivery(messageId: String, contactId: String) = dao.getDelivery(messageId, contactId)?.toDomain()
    override suspend fun deliveriesOf(messageId: String) = dao.deliveriesOf(messageId).map { it.toDomain() }
    override suspend fun pendingDeliveriesTo(contactId: String) = dao.pendingTo(contactId).map { it.toDomain() }
    override suspend fun dueDeliveries(nowEpochMillis: Long) = dao.due(nowEpochMillis).map { it.toDomain() }

    override fun observeInvites(): Flow<List<PendingGroupInvite>> = dao.observeInvites().map { l -> l.map { PendingGroupInvite(it.groupId, it.creatorContactId, it.groupName, it.receivedAt) } }
    override suspend fun getInvite(groupId: String) = dao.getInvite(groupId)?.let { PendingGroupInvite(it.groupId, it.creatorContactId, it.groupName, it.receivedAt) }
    override suspend fun putInvite(invite: PendingGroupInvite) = dao.putInvite(GroupInviteEntity(invite.groupId, invite.creatorContactId, invite.groupName, invite.receivedAt))
    override suspend fun removeInvite(groupId: String) = dao.removeInvite(groupId)

    private fun GroupEntity.toDomain(members: List<GroupMemberEntity>, roster: List<GroupRosterEntity>, last: GroupMessageEntity?) = Group(
        groupId, name, members.map { it.contactId }, groupKey, keyEpoch, createdAtEpochMillis, isCreator, creatorContactId, selfMemberId, creatorMemberId,
        members.filter { it.memberId.isNotEmpty() }.associate { it.contactId to it.memberId },
        roster.map { RosterEntry(it.memberId, it.name, it.joined) }, last?.toDomain(), unreadCount
    )

    private fun GroupMessageEntity.toDomain() = GroupMessage(
        id, groupId, senderMemberId, text, encryptedPayload, outgoing, runCatching { MessageStatus.valueOf(status) }.getOrDefault(MessageStatus.FAILED), timestamp
    )

    private fun GroupDelivery.toEntity() = GroupDeliveryEntity(messageId, contactId, groupId, kind.name, state.name, attempts, nextAttemptAt, lastError, hop, targeted)
    private fun GroupDeliveryEntity.toDomain() = GroupDelivery(
        messageId, contactId, groupId, DeliveryKind.valueOf(kind), DeliveryState.valueOf(state), attempts, nextAttemptAt, lastError, hop, targeted
    )
}
