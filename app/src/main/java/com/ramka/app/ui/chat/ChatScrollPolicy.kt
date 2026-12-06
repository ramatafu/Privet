package com.ramka.app.ui.chat

/**
 * Что делать с прокруткой чата, когда пришло новое сообщение (L7). Чистая логика без Compose — проверяется тестами.
 *  - своё сообщение или пользователь уже внизу → прокрутить вниз;
 *  - пользователь читает историю выше → не дёргать список, показать «Новое сообщение ↓».
 */
object ChatScrollPolicy {
    enum class Action { SCROLL_TO_BOTTOM, SHOW_NEW_MESSAGE_INDICATOR }

    fun onNewMessage(isOutgoing: Boolean, userAtBottom: Boolean): Action =
        if (isOutgoing || userAtBottom) Action.SCROLL_TO_BOTTOM else Action.SHOW_NEW_MESSAGE_INDICATOR
}
