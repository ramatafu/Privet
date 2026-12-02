package com.ramka.app.connection

/** Тип активного соединения для индикатора на логотипе. */
enum class ConnectionState { P2P, LORA, OFFLINE }

/** Вид текущей сети устройства. */
enum class NetworkKind {
    NONE,
    LOCAL,
    OTHER
}

/**
 * Состояние индикатора связи (цвет логотипа).
 *
 * 1. Wi-Fi/Ethernet И обнаружен пир в LAN → P2P (зелёный)
 * 2. Нода Meshtastic подключена и готова → LORA (оранжевый). Интернет и Wi-Fi для неё не нужны.
 * 3. Иначе → OFFLINE (серый)
 */
fun resolveConnectionState(
    network: NetworkKind,
    peersDiscoveredInLan: Boolean,
    loraReady: Boolean = false
): ConnectionState = when {
    network == NetworkKind.LOCAL && peersDiscoveredInLan -> ConnectionState.P2P
    loraReady -> ConnectionState.LORA
    else -> ConnectionState.OFFLINE
}
