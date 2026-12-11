package com.ramka.domain.group

/**
 * Ключ группы в `ActiveChatTracker` (там ключ — строка, у личных чатов это `contactId`): префикс исключает пересечение с идентификаторами контактов.
 * Нужен, чтобы не показывать уведомление и не копить непрочитанные, пока чат группы открыт.
 */
object GroupChatKey {
    fun of(groupId: String) = "group:$groupId"
}
