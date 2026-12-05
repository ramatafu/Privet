package com.ramka.app.ble

import kotlinx.coroutines.delay

/** До [maxAttempts] попыток с паузой [delayMs] между ними (по умолчанию 3 попытки через 5 секунд). */
class ReconnectPolicy(val maxAttempts: Int = 3, val delayMs: Long = 5_000L) {
    init { require(maxAttempts >= 1) }

    /**
     * Выполняет [attempt] до первого успеха. Если [giveUp] после неудачи вернул `true` (нужны действия пользователя — например,
     * неверный PIN), повторов нет. Возвращает `true` при успехе.
     */
    suspend fun run(
        onAttempt: (number: Int) -> Unit = {},
        giveUp: () -> Boolean = { false },
        attempt: suspend () -> Boolean
    ): Boolean {
        for (number in 1..maxAttempts) {
            onAttempt(number)
            if (attempt()) return true
            if (giveUp() || number == maxAttempts) return false
            delay(delayMs)
        }
        return false
    }
}
