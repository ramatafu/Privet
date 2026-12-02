package com.ramka.domain.lora

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Состояние связи телефона с LoRa-нодой. */
sealed class RadioState {
    object Disconnected : RadioState()
    object Connecting : RadioState()
    /** Нода подключена и настроена; [ownNodeId] — её идентификатор вида `!a1b2c3d4`. */
    class Ready(val ownNodeId: String) : RadioState()
}

/** Пакет, принятый нодой из эфира. [fromNodeId] берётся из открытого заголовка Meshtastic и ПОДДЕЛЫВАЕТСЯ: доверять нельзя, только подсказка, чьим ключом пробовать расшифровку. */
class RadioPacket(val fromNodeId: String, val payload: ByteArray)

sealed class RadioSendResult {
    /** Нода приняла пакет в очередь на передачу. Это НЕ подтверждение доставки получателю. */
    object Accepted : RadioSendResult()
    object NotConnected : RadioSendResult()
    object TooLarge : RadioSendResult()
    class Failed(val reason: String) : RadioSendResult()
}

/**
 * Абстракция радио: BLE (позже USB-serial) к ноде Meshtastic. Реализация живёт в `:app` (использует protobuf Meshtastic),
 * весь остальной код LoRa от протокола ноды не зависит и тестируется на подменной реализации.
 */
interface RadioTransport {
    val state: StateFlow<RadioState>

    /** Пакеты порта PRIVATE_APP, принятые из эфира. */
    val incoming: Flow<RadioPacket>

    suspend fun send(toNodeId: String, payload: ByteArray): RadioSendResult
}
