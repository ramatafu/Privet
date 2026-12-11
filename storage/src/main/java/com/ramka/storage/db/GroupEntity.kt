package com.ramka.storage.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/**
 * Группа (миграции 8 -> 9, 10 -> 11). Ключ группы НЕ хранится в БД: он лежит в `SecureKeyStore` (Android Keystore), колонка [groupKey]
 * осталась от каркаса L4.5 и всегда пустая. БД целиком зашифрована SQLCipher.
 */
@Entity(tableName = "groups")
data class GroupEntity(
    @PrimaryKey val groupId: String,
    val name: String,
    val groupKey: ByteArray,
    val keyEpoch: Int,
    val createdAtEpochMillis: Long,
    /** Это устройство создало группу (ретранслятор). */
    val isCreator: Boolean,
    /** Контакт создателя у участника; у создателя — null. */
    val creatorContactId: String?,
    /** Идентификатор этого устройства внутри группы. */
    val selfMemberId: String,
    val creatorMemberId: String,
    /** Непрочитанные входящие сообщения группы (миграция 11 -> 12); сбрасывается при открытии чата, как `contacts.unreadCount`. */
    val unreadCount: Int = 0
)

/**
 * Связь «участник группы ↔ ваш контакт»: пакеты группы это устройство шлёт напрямую именно этим контактам. У создателя связаны все
 * приглашённые, у участника сначала только создатель; остальные добавляются автоматически (первое прямое сообщение) или вручную.
 * Один контакт — один участник. Удаление группы или контакта убирает связь (CASCADE).
 */
@Entity(
    tableName = "group_members",
    primaryKeys = ["groupId", "contactId"],
    foreignKeys = [
        ForeignKey(entity = GroupEntity::class, parentColumns = ["groupId"], childColumns = ["groupId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = ContactEntity::class, parentColumns = ["localId"], childColumns = ["contactId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("contactId")]
)
data class GroupMemberEntity(val groupId: String, val contactId: String, val memberId: String)

/** Все участники группы для показа: идентификатор внутри группы, короткое имя, принял ли приглашение. */
@Entity(
    tableName = "group_roster",
    primaryKeys = ["groupId", "memberId"],
    foreignKeys = [ForeignKey(entity = GroupEntity::class, parentColumns = ["groupId"], childColumns = ["groupId"], onDelete = ForeignKey.CASCADE)]
)
data class GroupRosterEntity(val groupId: String, val memberId: String, val name: String, val joined: Boolean)

/** Сообщение группы. [encryptedPayload] — шифрованный пакет (для повторов и ретрансляции), [text] — для показа. */
@Entity(
    tableName = "group_messages",
    foreignKeys = [ForeignKey(entity = GroupEntity::class, parentColumns = ["groupId"], childColumns = ["groupId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("groupId")]
)
data class GroupMessageEntity(
    @PrimaryKey val id: String,
    val groupId: String,
    val senderMemberId: String,
    val text: String,
    val encryptedPayload: ByteArray,
    val outgoing: Boolean,
    /** Имя `MessageStatus`. */
    val status: String,
    val timestamp: Long
)

/** Очередь доставки группового пакета одному контакту (личный Outbox не затрагивается). */
@Entity(
    tableName = "group_deliveries",
    primaryKeys = ["messageId", "contactId"],
    foreignKeys = [
        ForeignKey(entity = GroupEntity::class, parentColumns = ["groupId"], childColumns = ["groupId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = ContactEntity::class, parentColumns = ["localId"], childColumns = ["contactId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("groupId"), Index("contactId")]
)
data class GroupDeliveryEntity(
    val messageId: String,
    val contactId: String,
    val groupId: String,
    /** Имя `DeliveryKind`. */
    val kind: String,
    /** Имя `DeliveryState`. */
    val state: String,
    val attempts: Int,
    val nextAttemptAt: Long,
    val lastError: String?,
    /** Маршрутный заголовок TEXT: 0 — автор шлёт сам, > 0 — пересылка. */
    val hop: Int,
    /** Маска «кому уже отправляется» по индексам ростера. */
    val targeted: Int
)

/** Ожидающее приглашение: только то, что показать. Ключ и состав — в `SecureKeyStore`. */
@Entity(tableName = "group_invites")
data class GroupInviteEntity(@PrimaryKey val groupId: String, val creatorContactId: String, val groupName: String, val receivedAt: Long)

@Dao
interface GroupDao {
    @Query("SELECT * FROM `groups` ORDER BY name COLLATE NOCASE")
    fun observeGroups(): Flow<List<GroupEntity>>

    @Query("SELECT * FROM `groups` WHERE groupId = :groupId")
    fun observeGroup(groupId: String): Flow<GroupEntity?>

    @Query("SELECT * FROM `groups` WHERE groupId = :groupId")
    suspend fun getGroup(groupId: String): GroupEntity?

    @Query("SELECT * FROM group_members")
    fun observeAllMembers(): Flow<List<GroupMemberEntity>>

    @Query("SELECT * FROM group_members WHERE groupId = :groupId")
    fun observeMembers(groupId: String): Flow<List<GroupMemberEntity>>

    @Query("SELECT * FROM group_members WHERE groupId = :groupId")
    suspend fun getMembers(groupId: String): List<GroupMemberEntity>

    @Query("SELECT * FROM group_roster")
    fun observeAllRoster(): Flow<List<GroupRosterEntity>>

    @Query("SELECT * FROM group_roster WHERE groupId = :groupId")
    fun observeRoster(groupId: String): Flow<List<GroupRosterEntity>>

    @Query("SELECT * FROM group_roster WHERE groupId = :groupId")
    suspend fun getRoster(groupId: String): List<GroupRosterEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertGroup(group: GroupEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMembers(members: List<GroupMemberEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRoster(roster: List<GroupRosterEntity>)

    @Transaction
    suspend fun insertGroupFull(group: GroupEntity, members: List<GroupMemberEntity>, roster: List<GroupRosterEntity>) {
        insertGroup(group)
        insertMembers(members)
        insertRoster(roster)
    }

    @Query("UPDATE group_roster SET joined = 1 WHERE groupId = :groupId AND memberId = :memberId")
    suspend fun markJoined(groupId: String, memberId: String)

    @Query("DELETE FROM group_members WHERE groupId = :groupId AND (memberId = :memberId OR contactId = :contactId)")
    suspend fun removeLinks(groupId: String, memberId: String, contactId: String)

    @Query("DELETE FROM group_members WHERE groupId = :groupId AND memberId = :memberId")
    suspend fun unbindMember(groupId: String, memberId: String)

    /** Заменяет прежние связи и этого участника, и этого контакта (один контакт — один участник). */
    @Transaction
    suspend fun bindMember(groupId: String, contactId: String, memberId: String) {
        removeLinks(groupId, memberId, contactId)
        insertMembers(listOf(GroupMemberEntity(groupId, contactId, memberId)))
    }

    @Query("UPDATE `groups` SET unreadCount = unreadCount + 1 WHERE groupId = :groupId")
    suspend fun incrementUnread(groupId: String)

    @Query("UPDATE `groups` SET unreadCount = 0 WHERE groupId = :groupId AND unreadCount != 0")
    suspend fun resetUnread(groupId: String)

    @Query("DELETE FROM `groups` WHERE groupId = :groupId")
    suspend fun deleteGroup(groupId: String)

    // --- сообщения ---

    @Query("SELECT * FROM group_messages WHERE groupId = :groupId ORDER BY timestamp ASC")
    fun observeMessages(groupId: String): Flow<List<GroupMessageEntity>>

    /** Последнее сообщение каждой группы — для списка групп. */
    @Query("SELECT * FROM group_messages m WHERE m.timestamp = (SELECT MAX(timestamp) FROM group_messages WHERE groupId = m.groupId)")
    fun observeLastMessages(): Flow<List<GroupMessageEntity>>

    @Query("SELECT * FROM group_messages WHERE id = :id")
    suspend fun getMessage(id: String): GroupMessageEntity?

    /** -1, если сообщение с таким id уже есть. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessage(message: GroupMessageEntity): Long

    @Query("DELETE FROM group_messages WHERE id = :id")
    suspend fun deleteMessageRow(id: String)

    @Query("DELETE FROM group_deliveries WHERE messageId = :id")
    suspend fun deleteDeliveriesOf(id: String)

    /** «Удалить у меня»: сообщение и его очередь отправки (как в личном чате). Остальные участники ничего не узнают. */
    @Transaction
    suspend fun deleteMessageLocally(id: String) {
        deleteDeliveriesOf(id)
        deleteMessageRow(id)
    }

    @Query("UPDATE group_messages SET status = :status WHERE id = :id")
    suspend fun updateMessageStatus(id: String, status: String)

    // --- очередь доставки ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDelivery(delivery: GroupDeliveryEntity)

    @Query("SELECT * FROM group_deliveries WHERE messageId = :messageId AND contactId = :contactId")
    suspend fun getDelivery(messageId: String, contactId: String): GroupDeliveryEntity?

    @Query("SELECT * FROM group_deliveries WHERE messageId = :messageId")
    suspend fun deliveriesOf(messageId: String): List<GroupDeliveryEntity>

    @Query("SELECT * FROM group_deliveries WHERE state = 'PENDING' AND contactId = :contactId")
    suspend fun pendingTo(contactId: String): List<GroupDeliveryEntity>

    @Query("SELECT * FROM group_deliveries WHERE state IN ('PENDING', 'SENT') AND nextAttemptAt <= :now ORDER BY nextAttemptAt ASC")
    suspend fun due(now: Long): List<GroupDeliveryEntity>

    // --- приглашения ---

    @Query("SELECT * FROM group_invites ORDER BY receivedAt DESC")
    fun observeInvites(): Flow<List<GroupInviteEntity>>

    @Query("SELECT * FROM group_invites WHERE groupId = :groupId")
    suspend fun getInvite(groupId: String): GroupInviteEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun putInvite(invite: GroupInviteEntity)

    @Query("DELETE FROM group_invites WHERE groupId = :groupId")
    suspend fun removeInvite(groupId: String)
}
