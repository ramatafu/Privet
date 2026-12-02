package com.ramka.app.outbox

import android.util.Log
import com.ramka.domain.usecase.AutoResendFailedFilesUseCase
import com.ramka.domain.usecase.ProcessOutboxUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Автоповтор неотправленного при появлении связи, без участия пользователя и без уведомлений:
 *  - текстовые сообщения: все записи Outbox сразу, не дожидаясь backoff ([ProcessOutboxUseCase.processAll]);
 *  - файлы и голосовые в статусе FAILED до 5 МБ: не больше 3 автопопыток ([AutoResendFailedFilesUseCase]).
 *
 * Событие: найден LAN-пир ([onConnectionAvailable]).
 * Работает в скоупе приложения, поэтому и в фоне (пока жив процесс: фоновая доставка, сервис). Статусы в чате
 * меняются сами через Flow из БД.
 */
@Singleton
class ConnectionRestoredResender @Inject constructor(
    private val processOutbox: ProcessOutboxUseCase,
    private val resendFiles: AutoResendFailedFilesUseCase
) {
    @Volatile private var scope: CoroutineScope? = null
    private val lastRunMillis = AtomicLong(0L)

    fun start(appScope: CoroutineScope) {
        scope = appScope
    }

    /** Появился другой канал (найден пир в LAN). Слишком частые сигналы (mDNS повторяет находки) отбрасываются. */
    fun onConnectionAvailable() {
        val s = scope ?: return
        val now = System.currentTimeMillis()
        val last = lastRunMillis.get()
        if (now - last < MIN_INTERVAL_MS || !lastRunMillis.compareAndSet(last, now)) return
        s.launch { resendAll() }
    }

    private suspend fun resendAll() {
        lastRunMillis.set(System.currentTimeMillis())
        try {
            processOutbox.processAll(System.currentTimeMillis())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ramka", "Автоповтор очереди не удался: ${e.javaClass.simpleName}")
        }
        try {
            resendFiles()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ramka", "Автоповтор файлов не удался: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val MIN_INTERVAL_MS = 5_000L
    }
}
