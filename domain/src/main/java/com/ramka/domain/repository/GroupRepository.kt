package com.ramka.domain.repository

import com.ramka.domain.model.Group
import kotlinx.coroutines.flow.Flow

interface GroupRepository {
    fun observeGroups(): Flow<List<Group>>
    fun observeGroup(groupId: String): Flow<Group?>

    /** Сохраняет группу-заглушку (пустой ключ, эпоха 0) с участниками [memberIds]. */
    suspend fun createGroup(name: String, memberIds: List<String>): Group
    suspend fun deleteGroup(groupId: String)
}
