package com.ramka.app.ui.groups

import com.ramka.domain.group.GroupMessage
import com.ramka.domain.group.RosterEntry
import com.ramka.domain.model.Contact
import com.ramka.domain.model.Group
import com.ramka.domain.model.KeyVerificationStatus
import com.ramka.domain.model.MessageStatus

internal const val SELF = "11111111-1111-1111-1111-111111111111"
internal const val CREATOR = "22222222-2222-2222-2222-222222222222"
internal const val BOB = "33333333-3333-3333-3333-333333333333"
internal const val CAROL = "44444444-4444-4444-4444-444444444444"
internal const val GROUP_ID = "99999999-9999-9999-9999-999999999999"

internal fun contact(id: String, alias: String, unread: Int = 0, self: Boolean = false) =
    Contact(id, alias, ByteArray(32), ByteArray(32), null, KeyVerificationStatus.UNVERIFIED, 0, unreadCount = unread, isSelf = self)

/** Группа глазами участника: я — [SELF], создатель — [CREATOR] (контакт `c-creator`), ещё двое. */
internal fun group(
    name: String = "Отряд", isCreator: Boolean = false, unread: Int = 0,
    links: Map<String, String> = mapOf("c-creator" to CREATOR),
    roster: List<RosterEntry> = listOf(RosterEntry(CREATOR, "Создатель", true), RosterEntry(SELF, "Я", true), RosterEntry(BOB, "Боб", true), RosterEntry(CAROL, "Кэрол", false))
) = Group(
    GROUP_ID, name, links.keys.toList(), ByteArray(0), 0, 1_700_000_000_000L, isCreator, if (isCreator) null else "c-creator", SELF, CREATOR, links, roster, null, unread
)

internal fun gm(id: String, sender: String, text: String, outgoing: Boolean, t: Long, status: MessageStatus = MessageStatus.DELIVERED) =
    GroupMessage(id, GROUP_ID, sender, text, ByteArray(0), outgoing, status, t)
