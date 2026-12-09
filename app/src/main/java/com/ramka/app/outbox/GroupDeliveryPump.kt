package com.ramka.app.outbox

import android.util.Log
import com.ramka.domain.group.GroupService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Периодическая «заправка» очереди доставки групп: раз в [intervalMs] отправляет всё, срок чего наступил (повторы LoRa — каждые 5 с,
 * LAN — по backoff). Личный Outbox и [LoraOutboxPump] не затрагиваются. Пока процесс жив; после перезапуска очередь подхватывается первым циклом.
 */
class GroupDeliveryPump(private val service: GroupService, private val intervalMs: Long = 5_000L) {
    fun start(scope: CoroutineScope) {
        scope.launch {
            while (true) {
                try {
                    service.processDue()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("ramka", "Группы: сбой заправки очереди: ${e.javaClass.simpleName}")
                }
                delay(intervalMs)
            }
        }
    }
}
