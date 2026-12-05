package com.ramka.domain.usecase

import com.ramka.domain.model.MessageStatus
import com.ramka.domain.model.OutboxEntry
import com.ramka.domain.repository.MessageRepository
import com.ramka.domain.repository.OutboxRepository

/**
 * «Повторить» для сообщения со статусом FAILED (тап по ✗ в чате): возвращает его в очередь с нуля — статус SENDING, новая запись Outbox
 * с нулевым числом попыток, время «сейчас». Дальше всё как для нового сообщения. Сообщения в других статусах не трогает.
 */
class RetryMessageUseCase(
    private val messageRepository: MessageRepository,
    private val outboxRepository: OutboxRepository
) {
    /** @return `true`, если сообщение возвращено в очередь. */
    suspend operator fun invoke(messageLocalId: String, nowEpochMillis: Long = System.currentTimeMillis()): Boolean {
        val message = messageRepository.getMessage(messageLocalId) ?: return false
        if (message.status != MessageStatus.FAILED) return false
        messageRepository.updateStatus(messageLocalId, MessageStatus.SENDING)
        outboxRepository.enqueue(
            OutboxEntry(
                messageLocalId = messageLocalId,
                contactId = message.contactId,
                attemptCount = 0,
                nextAttemptAtEpochMillis = nowEpochMillis,
                createdAtEpochMillis = nowEpochMillis
            )
        )
        return true
    }
}
