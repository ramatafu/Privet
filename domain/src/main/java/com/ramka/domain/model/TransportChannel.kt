package com.ramka.domain.model

/** Канал, которым Privet доставляет пакеты контакту. Порядок = приоритет: быстрая локальная сеть, затем LoRa/Meshtastic. */
enum class TransportChannel { LOCAL_WIFI, LORA }
