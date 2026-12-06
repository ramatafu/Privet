package com.ramka.app.ui.chat

import com.ramka.app.ui.chat.ChatScrollPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatScrollPolicyTest {
    @Test fun `incoming message while at the bottom scrolls down`() =
        assertEquals(Action.SCROLL_TO_BOTTOM, ChatScrollPolicy.onNewMessage(isOutgoing = false, userAtBottom = true))

    @Test fun `incoming message while reading history shows the indicator`() =
        assertEquals(Action.SHOW_NEW_MESSAGE_INDICATOR, ChatScrollPolicy.onNewMessage(isOutgoing = false, userAtBottom = false))

    @Test fun `own message always scrolls down`() {
        assertEquals(Action.SCROLL_TO_BOTTOM, ChatScrollPolicy.onNewMessage(isOutgoing = true, userAtBottom = false))
        assertEquals(Action.SCROLL_TO_BOTTOM, ChatScrollPolicy.onNewMessage(isOutgoing = true, userAtBottom = true))
    }
}
