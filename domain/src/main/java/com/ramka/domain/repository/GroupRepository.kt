package com.ramka.domain.repository

import com.ramka.domain.group.GroupDelivery
import com.ramka.domain.group.GroupMessage
import com.ramka.domain.group.PendingGroupInvite
import com.ramka.domain.model.Group
import com.ramka.domain.model.MessageStatus
import kotlinx.coroutines.flow.Flow

/** Хранилище групп: группы и участники, сообщения, очередь доставки по участникам и ожидающие приглашения. Ключи сюда НЕ попадают. */
interface GroupRepository {
    fun observeGroups(): Flow<List<Group>>
    fun observeGroup(groupId: String): Flow<Group?>
    suspend fun getGroup(groupId: String): Group?

    /** Сохраняет группу целиком: саму группу, участников-контакты ([Group.contactMemberIds]/[Group.members]) и ростер. */
    suspend fun insertGroup(group: Group)
    suspend fun markJoined(groupId: String, memberId: String)

    /** Связывает участника группы с локальным контактом (канал отправки). Прежние связи этого участника и этого контакта заменяются. */
    suspend fun bindMember(groupId: String, contactId: String, memberId: String)
    suspend fun unbindMember(groupId: String, memberId: String)

    /** Удаляет группу со всем содержимым (сообщения, очередь, участники — каскадом). */
    suspend fun deleteGroup(groupId: String)

    fun observeMessages(groupId: String): Flow<List<GroupMessage>>
    suspend fun getMessage(id: String): GroupMessage?

    /** `false` — сообщение с таким id уже есть (дубликат ретрансляции или повтор отправки), запись не создана. */
    suspend fun insertMessage(message: GroupMessage): Boolean
    suspend fun updateMessageStatus(id: String, status: MessageStatus)

    /** «Удалить у меня»: убирает сообщение и его очередь отправки; остальные ничего не узнают. */
    suspend fun deleteMessage(id: String)

    suspend fun incrementUnread(groupId: String)
    suspend fun resetUnread(groupId: String)

    suspend fun upsertDelivery(delivery: GroupDelivery)
    suspend fun getDelivery(messageId: String, contactId: String): GroupDelivery?
    suspend fun deliveriesOf(messageId: String): List<GroupDelivery>
    /** Все доставки контакту в состоянии PENDING (в том числе ещё не «созревшие»). */
    suspend fun pendingDeliveriesTo(contactId: String): List<GroupDelivery>
    /** Доставки в состоянии PENDING или SENT (отправлено, подтверждения нет), срок которых наступил. У SENT без повтора срок — `Long.MAX_VALUE`. */
    suspend fun dueDeliveries(nowEpochMillis: Long): List<GroupDelivery>

    fun observeInvites(): Flow<List<PendingGroupInvite>>
    suspend fun getInvite(groupId: String): PendingGroupInvite?
    suspend fun putInvite(invite: PendingGroupInvite)
    suspend fun removeInvite(groupId: String)
}
