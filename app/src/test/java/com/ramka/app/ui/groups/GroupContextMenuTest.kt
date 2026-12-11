package com.ramka.app.ui.groups

import com.ramka.app.ui.chat.MessageAction
import com.ramka.app.ui.chat.menuActionsFor
import com.ramka.domain.model.MessageStatus
import org.junit.Assert.assertEquals
import org.junit.Test

/** Меню сообщения в группе — то же, что в личном чате: своё «Копировать» + «Удалить» (у себя), чужое — только «Копировать». */
class GroupContextMenuTest {
    private fun actions(outgoing: Boolean, status: MessageStatus = MessageStatus.DELIVERED) =
        menuActionsFor(GroupChatPresenter.toDisplayMessage(gm("1", if (outgoing) SELF else BOB, "текст", outgoing, 1, status)))

    @Test fun `own message - copy and delete`() = assertEquals(listOf(MessageAction.Copy, MessageAction.Delete), actions(outgoing = true))

    @Test fun `foreign message - copy only`() = assertEquals(listOf(MessageAction.Copy), actions(outgoing = false))

    @Test fun `own message can be deleted in every delivery status, also a failed one`() {
        MessageStatus.values().forEach { assertEquals(listOf(MessageAction.Copy, MessageAction.Delete), actions(true, it)) }
    }

    @Test fun `group menu equals the personal chat menu for the same message`() {
        listOf(true, false).forEach { out ->
            val m = GroupChatPresenter.toDisplayMessage(gm("1", SELF, "x", out, 1))
            assertEquals(menuActionsFor(m), menuActionsFor(m.copy(contactId = "some-contact")))
        }
    }

    @Test fun `no forward or info entries, as in the personal chat`() {
        listOf(true, false).forEach { out ->
            assertEquals(false, actions(out).any { it == MessageAction.Forward || it == MessageAction.Info })
        }
    }
}
