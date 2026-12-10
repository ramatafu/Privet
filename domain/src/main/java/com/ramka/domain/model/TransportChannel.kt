package com.ramka.domain.model

/** Канал, которым Privet доставляет пакеты контакту. Приоритет выбора задаёт `CompositeTransportRepository`: локальная сеть, затем прямой BLE (телефон ↔ телефон), затем LoRa/Meshtastic. */
enum class TransportChannel { LOCAL_WIFI, LORA, BLE_DIRECT }
