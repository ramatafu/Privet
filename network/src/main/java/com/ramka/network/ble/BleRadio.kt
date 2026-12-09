package com.ramka.network.ble

import kotlinx.coroutines.flow.Flow

/** UUID GATT-сервиса Privet и его характеристик. Свои (случайные 128-битные), не Meshtastic и не зарезервированные SIG 16-битные. */
object PrivetBle {
    const val SERVICE_UUID = "959f89d8-ec10-4ef5-b73c-8643d5121311"
    /** Клиент → сервер: запись (write). */
    const val RX_UUID = "1f41b3b6-c752-4dcc-b3be-38e5f25103bc"
    /** Сервер → клиент: уведомления (notify). */
    const val TX_UUID = "beb8395f-b8f8-4861-a30f-390fe95b2487"

    /** Полезная нагрузка одного кадра GATT: ~200 Б, как у LoRa; меньше, если MTU договорился меньшим. */
    const val TARGET_CHUNK = 200
    /** Накладные ATT на запись/уведомление: MTU − 3. */
    const val ATT_OVERHEAD = 3
}

/** Устройство, замеченное при сканировании: [deviceId] — адрес для подключения (на Android может меняться), [tag] — тег из рекламы ([BleTag]). */
data class BleSighting(val deviceId: String, val tag: ByteArray, val rssi: Int = 0) {
    override fun equals(other: Any?) = other is BleSighting && deviceId == other.deviceId && tag.contentEquals(other.tag)
    override fun hashCode() = deviceId.hashCode()
}

/**
 * Одно установленное BLE-соединение с собеседником в любой роли (клиент: запись в RX и подписка на TX; сервер: уведомления в TX и приём записей
 * в RX). Для верхнего уровня это упорядоченный канал кадров размером до [maxChunk] байт. Реализация (Android GATT) — в `:app`, в тестах — мок.
 */
interface BlePipe {
    /** Адрес собеседника — только для журнала и поиска дубликатов. */
    val remoteId: String
    /** Максимальный размер одного кадра, который можно отправить за раз. */
    val maxChunk: Int
    /** Кадры от собеседника по порядку. Поток завершается при обрыве. */
    val incoming: Flow<ByteArray>
    /** Отправляет кадр и ждёт, пока он ушёл (flow control); `false` — соединение потеряно. */
    suspend fun send(chunk: ByteArray): Boolean
    val isOpen: Boolean
    fun close()
}

/** Радио телефона: реклама, сканирование, подключение. Android-реализация — `AndroidBleRadio` в `:app`. */
interface BleRadio {
    /** Включён ли Bluetooth и есть ли разрешения; `null` — всё в порядке, иначе понятная причина. */
    fun unavailableReason(): String?

    /** Начинает (или обновляет) рекламу сервиса Privet с тегом и именем; входящие подключения приходят в [incomingConnections]. */
    fun startAdvertising(tag: ByteArray, name: String): Boolean
    fun stopAdvertising()

    /** Подключения, инициированные собеседниками (мы — GATT-сервер). Поток активен, пока идёт реклама. */
    val incomingConnections: Flow<BlePipe>

    /** Сканирование сервиса Privet; поток активен, пока на него подписаны. */
    fun scan(): Flow<BleSighting>

    /** Подключается как клиент; `null` — не вышло (вне зоны, отказ, не нашли сервис). */
    suspend fun connect(deviceId: String): BlePipe?
}
