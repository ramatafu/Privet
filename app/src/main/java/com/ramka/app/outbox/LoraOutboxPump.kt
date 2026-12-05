package com.ramka.app.outbox

import com.ramka.domain.repository.OutboxRepository
import com.ramka.domain.usecase.ProcessOutboxUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Рабочий процесс очереди для LoRa-сообщений (L6): повторы с интервалом в секундах, а не раз в 15 минут (WorkManager) и не только по
 * триггерам. Следит за таблицей Outbox: берёт ближайшее время следующей попытки среди записей с ограничением попыток, ждёт его и вызывает
 * [ProcessOutboxUseCase.processDueLimited]. Любое изменение очереди (новое сообщение, неудачная попытка, «повторить») перезапускает ожидание.
 * При запуске приложения записи, оставшиеся в PENDING/SENDING, подхватываются первым же чтением очереди.
 * Записи LAN (прежний backoff) не затрагивает.
 */
class LoraOutboxPump(
    private val outbox: OutboxRepository,
    private val process: ProcessOutboxUseCase,
    private val isLimited: suspend (contactId: String) -> Boolean,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(scope: CoroutineScope) {
        scope.launch {
            outbox.observePending().collectLatest { entries ->
                val next = entries.filter { isLimited(it.contactId) }.minOfOrNull { it.nextAttemptAtEpochMillis } ?: return@collectLatest
                val wait = next - now()
                if (wait > 0) delay(wait)
                process.processDueLimited(now())
            }
        }
    }
}
