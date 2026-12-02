package com.ramka.network.mesh

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Канал связи телефона с нодой на уровне сообщений `ToRadio`/`FromRadio` (BLE, позже USB-serial). Реализация транспорта (этап L5)
 * отвечает за соединение, сопряжение, чтение характеристик и разбиение на кадры; клиент [MeshtasticClient] о BLE ничего не знает.
 */
interface MeshLink {
    /** Есть ли живое соединение с нодой. Клиент начинает рукопожатие каждый раз, когда значение становится `true`. */
    val connected: StateFlow<Boolean>

    /** Целые сообщения `FromRadio` в порядке получения. Подписка происходит после `connected = true`. */
    val fromRadio: Flow<ByteArray>

    /** Записывает одно сообщение `ToRadio`. `false` — запись не удалась (разрыв, переполнение). */
    suspend fun write(toRadio: ByteArray): Boolean

    /** Просит разорвать соединение (например, нода не ответила на рукопожатие); слой выше переподключится. */
    suspend fun disconnect()
}
