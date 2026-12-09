package com.ramka.domain.group

import com.ramka.domain.model.MessageStatus

/** Сообщение группы. [encryptedPayload] — готовый шифрованный пакет (нужен для повторов и ретрансляции); [text] — открытый текст для показа (БД зашифрована SQLCipher, как и личные сообщения). */
class GroupMessage(
    val id: String,
    val groupId: String,
    val senderMemberId: String,
    val text: String,
    val encryptedPayload: ByteArray,
    val outgoing: Boolean,
    val status: MessageStatus,
    val timestamp: Long
) {
    override fun equals(other: Any?) = other is GroupMessage && id == other.id && status == other.status && text == other.text
    override fun hashCode() = id.hashCode()
}

enum class DeliveryKind { TEXT, INVITE, JOIN }

/** PENDING — ещё не ушло; SENT — ушло в транспорт; ACKED — получатель подтвердил; FAILED — исчерпаны попытки / постоянная ошибка. */
enum class DeliveryState { PENDING, SENT, ACKED, FAILED }

/** Доставка одного пакета одному контакту (очередь «по участникам»; личный Outbox не используется). */
data class GroupDelivery(
    val messageId: String,
    val contactId: String,
    val groupId: String,
    val kind: DeliveryKind,
    val state: DeliveryState,
    val attempts: Int,
    val nextAttemptAt: Long,
    val lastError: String? = null,
    /** Маршрутный заголовок для TEXT: 0 — автор отправляет сам; > 0 — пересылка. */
    val hop: Int = 0,
    /** Маска «кому уже отправляется» (см. [GroupPacket.Text.targeted]). */
    val targeted: Int = 0
)

/** Приглашение, ожидающее решения пользователя. Сам ключ и состав — в [GroupKeyStore.getInvite], здесь только то, что показать. */
data class PendingGroupInvite(val groupId: String, val creatorContactId: String, val groupName: String, val receivedAt: Long)
