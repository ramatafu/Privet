package com.ramka.data.repository

import com.ramka.domain.model.Group
import com.ramka.domain.repository.GroupRepository
import com.ramka.storage.db.GroupDao
import com.ramka.storage.db.GroupEntity
import com.ramka.storage.db.GroupMemberEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import java.util.UUID

class GroupRepositoryImpl(
    private val dao: GroupDao,
    private val now: () -> Long = { System.currentTimeMillis() }
) : GroupRepository {

    override fun observeGroups(): Flow<List<Group>> =
        combine(dao.observeGroups(), dao.observeAllMembers()) { groups, members ->
            val byGroup = members.groupBy { it.groupId }
            groups.map { g -> g.toDomain(byGroup[g.groupId].orEmpty().map { it.contactId }) }
        }

    override fun observeGroup(groupId: String): Flow<Group?> =
        combine(dao.observeGroup(groupId), dao.observeMembers(groupId)) { g, members ->
            g?.toDomain(members.map { it.contactId })
        }

    override suspend fun createGroup(name: String, memberIds: List<String>): Group {
        val id = UUID.randomUUID().toString()
        val members = memberIds.distinct()
        val entity = GroupEntity(id, name.trim().ifEmpty { "Группа" }, ByteArray(0), 0, now())
        dao.insertGroupWithMembers(entity, members.map { GroupMemberEntity(id, it) })
        return entity.toDomain(members)
    }

    override suspend fun deleteGroup(groupId: String) = dao.deleteGroup(groupId)

    private fun GroupEntity.toDomain(members: List<String>) =
        Group(groupId, name, members, groupKey, keyEpoch, createdAtEpochMillis)
}
