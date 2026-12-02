package com.ramka.domain.util

import com.ramka.domain.model.Contact
import com.ramka.domain.model.TransportChannel

/**
 * Какой канал сейчас доступен для контакта — для индикации «активного канала» в чате. Порядок тот же, что у реальной
 * отправки ([com.ramka.data.repository.CompositeTransportRepository]): локальная сеть → LoRa. Сама отправка этим классом не управляется.
 *
 * @return null, если не доступен ни один канал.
 */
class ChannelSelector(
    private val isLocalNetworkAvailable: suspend (Contact) -> Boolean,
    private val isLoraAvailable: suspend (Contact) -> Boolean = { false }
) {
    suspend fun selectChannel(contact: Contact): TransportChannel? = when {
        isLocalNetworkAvailable(contact) -> TransportChannel.LOCAL_WIFI
        isLoraAvailable(contact) -> TransportChannel.LORA
        else -> null
    }
}
