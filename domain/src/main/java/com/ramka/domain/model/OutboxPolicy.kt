package com.ramka.domain.model

/**
 * Правила повторов для записи Outbox (L6).
 *  - [Backoff] — прежнее поведение (LAN): повторы без ограничения числа, задержка 30 с … 1 ч ([com.ramka.domain.util.RetryBackoff]).
 *  - [Limited] — LoRa: не более [maxAttempts] попыток с интервалом [retryDelayMs]; после последней неудачной сообщение получает статус
 *    FAILED, и дальше его отправит только пользователь («повторить»). Эфир медленный и общий: бесконечные повторы по нему вредны.
 */
sealed class OutboxPolicy {
    object Backoff : OutboxPolicy()
    data class Limited(val maxAttempts: Int = 3, val retryDelayMs: Long = 5_000L) : OutboxPolicy() {
        init { require(maxAttempts >= 1) }
    }
}

/** Какую политику применять к сообщениям этого контакта. */
fun interface OutboxPolicyResolver {
    suspend fun policyFor(contactId: String): OutboxPolicy

    companion object {
        /** Везде прежнее поведение. */
        val BACKOFF = OutboxPolicyResolver { OutboxPolicy.Backoff }
    }
}
