package com.ramka.domain.model

import com.ramka.domain.group.GroupMessage
import com.ramka.domain.group.RosterEntry

/**
 * Группа (L8). Участников видят все, но доставка идёт «звездой» через СОЗДАТЕЛЯ: у LoRa-контактов нет общего идентификатора между
 * устройствами (`Contact.publicKey` у пары — производный от этой пары), поэтому единственный общий адресат у всех участников — тот,
 * кто их пригласил. Участник шлёт сообщения создателю, создатель пересылает остальным (шифртекст не меняется, расшифровывает его
 * только ключ группы). Создатель — ретранслятор, а не администратор: прав над другими у него нет.
 *
 * @param members localId КОНТАКТОВ, которым это устройство шлёт пакеты группы: у создателя — все участники, у остальных — один создатель
 * @param groupKey не используется: ключ хранится в `SecureKeyStore` (см. [com.ramka.domain.group.GroupKeyStore]); поле оставлено для совместимости и всегда пустое
 * @param keyEpoch эпоха ключа (сейчас всегда 0: ротация при исключении участников не реализована)
 * @param isCreator это устройство создало группу
 * @param creatorContactId контакт создателя (для не-создателя), иначе null
 * @param selfMemberId идентификатор этого устройства внутри группы (выдаёт создатель)
 * @param creatorMemberId идентификатор создателя внутри группы
 * @param contactMemberIds только у создателя: какой контакт какому участнику группы соответствует
 * @param roster все участники группы с короткими именами и признаком «принял приглашение»
 * @param lastMessage последнее сообщение группы
 * @param unreadCount непрочитанные входящие: бейдж в общем списке чатов, как у личных (сбрасывается при открытии чата)
 */
class Group(
    val groupId: String,
    val name: String,
    val members: List<String>,
    val groupKey: ByteArray,
    val keyEpoch: Int,
    val createdAtEpochMillis: Long = 0L,
    val isCreator: Boolean = true,
    val creatorContactId: String? = null,
    val selfMemberId: String = "",
    val creatorMemberId: String = "",
    val contactMemberIds: Map<String, String> = emptyMap(),
    val roster: List<RosterEntry> = emptyList(),
    val lastMessage: GroupMessage? = null,
    val unreadCount: Int = 0
) {
    override fun equals(other: Any?): Boolean =
        other is Group && groupId == other.groupId && name == other.name && members == other.members &&
            keyEpoch == other.keyEpoch && createdAtEpochMillis == other.createdAtEpochMillis && isCreator == other.isCreator &&
            creatorContactId == other.creatorContactId && selfMemberId == other.selfMemberId && roster == other.roster &&
            lastMessage == other.lastMessage && unreadCount == other.unreadCount

    override fun hashCode(): Int = groupId.hashCode()
}
