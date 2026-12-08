package com.ramka.app.ui.chat

import com.ramka.domain.model.Message
import com.ramka.domain.model.MessageBody
import com.ramka.domain.model.MessageDirection
import com.ramka.domain.model.MessageStatus
import org.junit.Assert.assertEquals
import org.junit.Test

/** Меню сообщения (L7): входящие — только «Копировать»; свои — «Копировать» и «Удалить»; файлы — без копирования. */
class MenuActionsTest {

    private fun message(direction: MessageDirection, body: MessageBody, status: MessageStatus = MessageStatus.DELIVERED) =
        Message("m1", "c1", direction, body, status, localCreatedAtEpochMillis = 0)

    private val text = MessageBody.Text("привет")
    private val file = MessageBody.File("a.jpg", 10, "image/jpeg")

    @Test fun `incoming text offers only copy`() =
        assertEquals(listOf(MessageAction.Copy), menuActionsFor(message(MessageDirection.INCOMING, text)))

    @Test fun `outgoing text offers copy and delete`() =
        assertEquals(listOf(MessageAction.Copy, MessageAction.Delete), menuActionsFor(message(MessageDirection.OUTGOING, text)))

    @Test fun `outgoing failed text can still be deleted`() =
        assertEquals(
            listOf(MessageAction.Copy, MessageAction.Delete),
            menuActionsFor(message(MessageDirection.OUTGOING, text, MessageStatus.FAILED))
        )

    @Test fun `incoming file offers nothing`() =
        assertEquals(emptyList<MessageAction>(), menuActionsFor(message(MessageDirection.INCOMING, file)))

    @Test fun `outgoing file can be deleted but not copied`() =
        assertEquals(listOf(MessageAction.Delete), menuActionsFor(message(MessageDirection.OUTGOING, file, MessageStatus.SENT)))

    @Test fun `a file that is still being sent cannot be deleted`() =
        assertEquals(emptyList<MessageAction>(), menuActionsFor(message(MessageDirection.OUTGOING, file, MessageStatus.SENDING)))

    @Test fun `forward and info are never offered`() {
        val all = listOf(
            message(MessageDirection.INCOMING, text), message(MessageDirection.OUTGOING, text),
            message(MessageDirection.OUTGOING, file, MessageStatus.SENT)
        ).flatMap { menuActionsFor(it) }
        assertEquals(false, all.contains(MessageAction.Forward))
        assertEquals(false, all.contains(MessageAction.Info))
    }
}
