package com.ramka.storage.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** Группа (миграция 8 -> 9). `groupKey` до этапа L8 — пустой BLOB (заглушка). БД целиком зашифрована SQLCipher. */
@Entity(tableName = "groups")
data class GroupEntity(
    @PrimaryKey val groupId: String,
    val name: String,
    val groupKey: ByteArray,
    val keyEpoch: Int,
    val createdAtEpochMillis: Long
)

/** Связь «группа — участник». Удаление группы или контакта убирает связь (CASCADE). */
@Entity(
    tableName = "group_members",
    primaryKeys = ["groupId", "contactId"],
    foreignKeys = [
        ForeignKey(entity = GroupEntity::class, parentColumns = ["groupId"], childColumns = ["groupId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = ContactEntity::class, parentColumns = ["localId"], childColumns = ["contactId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("contactId")]
)
data class GroupMemberEntity(val groupId: String, val contactId: String)

@Dao
interface GroupDao {
    @Query("SELECT * FROM `groups` ORDER BY name COLLATE NOCASE")
    fun observeGroups(): Flow<List<GroupEntity>>

    @Query("SELECT * FROM `groups` WHERE groupId = :groupId")
    fun observeGroup(groupId: String): Flow<GroupEntity?>

    @Query("SELECT * FROM group_members")
    fun observeAllMembers(): Flow<List<GroupMemberEntity>>

    @Query("SELECT * FROM group_members WHERE groupId = :groupId")
    fun observeMembers(groupId: String): Flow<List<GroupMemberEntity>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertGroup(group: GroupEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMembers(members: List<GroupMemberEntity>)

    @Transaction
    suspend fun insertGroupWithMembers(group: GroupEntity, members: List<GroupMemberEntity>) {
        insertGroup(group)
        insertMembers(members)
    }

    @Query("DELETE FROM `groups` WHERE groupId = :groupId")
    suspend fun deleteGroup(groupId: String)
}
