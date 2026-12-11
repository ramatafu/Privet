package com.ramka.app.ui.groups

import com.ramka.domain.model.MessageBody
import com.ramka.domain.model.MessageDirection
import com.ramka.domain.model.MessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Пузыри группы: свои без имени, чужие с именем и аватаром; статусы и порядок как в личном чате. */
class GroupMessageBubbleTest {
    private val names = GroupChatPresenter.senderNames(group(), listOf(contact("c-creator", "Дима")), { it.alias })

    @Test fun `own message has no sender name and no sender avatar`() {
        val row = GroupChatPresenter.rows(listOf(gm("1", SELF, "привет", true, 10)), names).single()
        assertTrue(row.isOutgoing); assertNull(row.senderName); assertNull(row.senderAvatarName)
    }

    @Test fun `foreign message shows the sender name above and the same name for the avatar`() {
        val row = GroupChatPresenter.rows(listOf(gm("1", BOB, "здарова", false, 10)), names).single()
        assertFalse(row.isOutgoing); assertEquals("Боб", row.senderName); assertEquals("Боб", row.senderAvatarName)
    }

    @Test fun `a member linked to my own contact is shown by the name I gave that contact`() {
        val g = group(links = mapOf("c-creator" to CREATOR, "c-bob" to BOB))
        val n = GroupChatPresenter.senderNames(g, listOf(contact("c-creator", "Дима"), contact("c-bob", "Боб Иванов")), { it.alias })
        assertEquals("Боб Иванов", n[BOB]); assertEquals("Дима", n[CREATOR])
    }

    @Test fun `the creator is shown by my contact for him, me as You, unknown ones as Participant`() {
        assertEquals("Дима", names[CREATOR]); assertEquals("Вы", names[SELF]); assertEquals("Кэрол", names[CAROL])
        val row = GroupChatPresenter.rows(listOf(gm("1", "55555555-5555-5555-5555-555555555555", "x", false, 1)), names).single()
        assertEquals("Участник", row.senderName)
    }

    @Test fun `for the creator the roster name of the creator is not used and others use roster names`() {
        val g = group(isCreator = true, links = mapOf("c-bob" to BOB))
        val n = GroupChatPresenter.senderNames(g, listOf(contact("c-bob", "Боб")), { it.alias })
        assertEquals("Вы", n[SELF]); assertEquals("Боб", n[BOB]); assertEquals("Кэрол", n[CAROL])
    }

    @Test fun `blank roster name falls back to Participant`() {
        val g = group(roster = listOf(com.ramka.domain.group.RosterEntry(SELF, "я"), com.ramka.domain.group.RosterEntry(BOB, "  ")))
        assertEquals("Участник", GroupChatPresenter.senderNames(g, emptyList(), { it.alias })[BOB])
    }

    @Test fun `display message carries direction, text, status and time so the same bubble can draw it`() {
        val m = GroupChatPresenter.toDisplayMessage(gm("m1", SELF, "текст", true, 1234, MessageStatus.SENDING))
        assertEquals(MessageDirection.OUTGOING, m.direction); assertEquals(MessageBody.Text("текст"), m.body)
        assertEquals(MessageStatus.SENDING, m.status); assertEquals(1234L, m.localCreatedAtEpochMillis); assertEquals("m1", m.localId)
        assertEquals(GROUP_ID, m.contactId)
    }

    @Test fun `delivery statuses of own messages are passed through unchanged`() {
        MessageStatus.values().forEach { s ->
            assertEquals(s, GroupChatPresenter.rows(listOf(gm("1", SELF, "x", true, 1, s)), names).single().message.status)
        }
    }

    @Test fun `a group is never the Favorites chat, so the status ticks are shown`() {
        assertNotEquals(com.ramka.domain.model.ContactConstants.SELF_CONTACT_ID, GroupChatPresenter.toDisplayMessage(gm("1", SELF, "x", true, 1)).contactId)
    }

    @Test fun `messages are ordered by time and keep their own flags`() {
        val rows = GroupChatPresenter.rows(listOf(gm("b", BOB, "второе", false, 20), gm("a", SELF, "первое", true, 10), gm("c", BOB, "третье", false, 30)), names)
        assertEquals(listOf("первое", "второе", "третье"), rows.map { (it.message.body as MessageBody.Text).text })
        assertEquals(listOf(true, false, false), rows.map { it.isOutgoing })
        assertEquals(listOf<String?>(null, "Боб", "Боб"), rows.map { it.senderName })
    }
}
