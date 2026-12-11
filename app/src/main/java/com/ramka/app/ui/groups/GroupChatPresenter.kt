package com.ramka.app.ui.groups

import com.ramka.domain.group.GroupMessage
import com.ramka.domain.model.Contact
import com.ramka.domain.model.Group
import com.ramka.domain.model.Message
import com.ramka.domain.model.MessageBody
import com.ramka.domain.model.MessageDirection
import com.ramka.domain.model.TransportChannel

/**
 * Чистая (без Android и Compose) подготовка данных для чата группы, чтобы он выглядел как личный чат и это можно было проверить тестами.
 * Сам экран ([GroupScreen]) только рисует результат теми же композаблами, что и личный чат (`MessageBubble`, `MessageInputBar`, `ContextMenu`…).
 */
object GroupChatPresenter {

    /** Первая буква названия в верхнем регистре — ровно то, что рисует `ContactAvatar` (там та же формула); `null` — пустое название. */
    fun avatarLetter(name: String): String? = name.trim().firstOrNull()?.uppercaseChar()?.toString()

    class Header(val title: String, val avatarLetter: String?)

    fun header(group: Group) = Header(group.name, avatarLetter(group.name))

    /** Число участников группы вместе с вами; в ростере всегда есть вы, поэтому не меньше 1. */
    fun memberCount(group: Group): Int = group.roster.size.coerceAtLeast(1)

    /** «Группа: N участников.» — единственная добавка к обычному тексту о шифровании. Склонение по-русски: 1 участник, 2–4 участника, 5+ участников. */
    fun bannerExtraLine(group: Group): String {
        val n = memberCount(group)
        val word = when {
            n % 100 in 11..14 -> "участников"
            n % 10 == 1 -> "участник"
            n % 10 in 2..4 -> "участника"
            else -> "участников"
        }
        return "Группа: $n $word."
    }

    /**
     * Имена отправителей по идентификатору участника. Приоритет: «Вы» (это устройство) → имя вашего контакта, с которым участник связан (так он назван
     * и в личном чате) → для создателя у не-создателя его контакт → имя из приглашения (псевдоним создателя) → «Участник».
     */
    fun senderNames(group: Group, contacts: List<Contact>, nameOf: (Contact) -> String): Map<String, String> {
        val byContact = contacts.associateBy { it.localId }
        val linked = group.contactMemberIds.mapNotNull { (contactId, memberId) -> byContact[contactId]?.let { memberId to nameOf(it) } }.toMap()
        val creator = group.creatorContactId?.let { byContact[it] }?.let(nameOf)
        return group.roster.associate { r ->
            r.memberId to when {
                r.memberId == group.selfMemberId -> "Вы"
                linked.containsKey(r.memberId) -> linked.getValue(r.memberId)
                r.memberId == group.creatorMemberId && !group.isCreator && creator != null -> creator
                r.name.isNotBlank() -> r.name
                else -> "Участник"
            }
        }
    }

    /**
     * Сообщение группы в виде обычного [Message]: так им рисуется тот же пузырь, статусы, ссылки и контекстное меню, что и в личном чате.
     * Идентификатор контакта — идентификатор группы (не «Избранное», поэтому галочки статуса у своих сообщений показываются).
     */
    fun toDisplayMessage(m: GroupMessage): Message = Message(
        localId = m.id,
        contactId = m.groupId,
        direction = if (m.outgoing) MessageDirection.OUTGOING else MessageDirection.INCOMING,
        body = MessageBody.Text(m.text),
        status = m.status,
        localCreatedAtEpochMillis = m.timestamp
    )

    /**
     * Строка ленты. [senderName] и [senderAvatarName] есть только у ЧУЖИХ сообщений (имя над пузырём, кружок рядом); у своих — `null`, как в личном чате.
     * Порядок — по времени (как в личном чате).
     */
    class BubbleRow(val message: Message, val senderName: String?, val senderAvatarName: String?) {
        val isOutgoing: Boolean get() = message.direction == MessageDirection.OUTGOING
    }

    fun rows(messages: List<GroupMessage>, names: Map<String, String>): List<BubbleRow> =
        messages.sortedBy { it.timestamp }.map { m ->
            val display = toDisplayMessage(m)
            if (m.outgoing) BubbleRow(display, null, null)
            else (names[m.senderMemberId] ?: "Участник").let { BubbleRow(display, it, it) }
        }

    /**
     * Значок канала в шапке: канал, которым реально ушли сообщения большинству участников ([actual] — по контактам), при равенстве — более приоритетный
     * (локальная сеть → Bluetooth напрямую → LoRa). Пока ничего не отправлялось — предполагаемый ([predicted], как у личного чата); `null` — значка нет.
     */
    fun channel(memberContactIds: List<String>, actual: Map<String, TransportChannel>, predicted: TransportChannel?): TransportChannel? {
        val used = memberContactIds.mapNotNull { actual[it] }
        if (used.isEmpty()) return predicted
        val priority = listOf(TransportChannel.LOCAL_WIFI, TransportChannel.BLE_DIRECT, TransportChannel.LORA)
        return used.groupingBy { it }.eachCount().entries
            .sortedWith(compareByDescending<Map.Entry<TransportChannel, Int>> { it.value }.thenBy { priority.indexOf(it.key) })
            .first().key
    }

    // ---------- общий список чатов ----------

    /** Строка общего списка: личный чат или группа. Внешний вид — как у личных чатов (аватар, имя, значок канала, бейдж непрочитанных). */
    sealed class ChatEntry {
        abstract val key: String
        abstract val title: String
        abstract val unread: Int
        abstract val isFavorite: Boolean

        class Personal(val contact: Contact, override val title: String) : ChatEntry() {
            override val key get() = "contact_" + contact.localId
            override val unread get() = contact.unreadCount
            override val isFavorite get() = contact.isSelf
        }

        class Chat(val group: Group) : ChatEntry() {
            override val key get() = "group_" + group.groupId
            override val title get() = group.name
            override val unread get() = group.unreadCount
            override val isFavorite get() = false
        }
    }

    /**
     * Группы и личные чаты в одном списке по тому же правилу, что уже действует для личных: «Избранное» первым, затем чаты с непрочитанными,
     * внутри — по алфавиту без учёта регистра. Равные по названию сохраняют прежний порядок (личные остаются там, где были).
     */
    fun mergeChats(contacts: List<Contact>, groups: List<Group>, nameOf: (Contact) -> String): List<ChatEntry> {
        val entries: List<ChatEntry> = contacts.map { ChatEntry.Personal(it, nameOf(it)) } + groups.map { ChatEntry.Chat(it) }
        return entries.sortedWith(
            compareBy<ChatEntry> { if (it.isFavorite) 0 else 1 }
                .thenBy { if (it.unread > 0) 0 else 1 }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
        )
    }
}
