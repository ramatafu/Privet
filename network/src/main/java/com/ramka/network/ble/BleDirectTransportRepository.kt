package com.ramka.network.ble

import com.ramka.domain.model.Contact
import com.ramka.domain.repository.TransportRepository
import kotlinx.coroutines.flow.Flow

/**
 * [TransportRepository] поверх [DirectBleLink]: прямое BLE между телефонами как ещё один канал доставки личных сообщений (и групповых пакетов,
 * они идут тем же путём). Контакт — тот, чей статический ключ известен по QR; пакет отправляется по открытому защищённому соединению, а если
 * его нет, но контакт замечен рядом — после подключения. `false` — доставить сейчас нельзя: пакет остаётся в Outbox и уйдёт при появлении связи.
 */
class BleDirectTransportRepository(private val link: DirectBleLink) : TransportRepository {

    override suspend fun sendEncryptedPacket(contact: Contact, packet: ByteArray): Boolean {
        if (contact.isSelf || contact.publicKey.size != KEY_SIZE) return false
        return link.send(contact.publicKey, packet)
    }

    /** `(статический ключ отправителя, пакет)` — как у LAN; приложение сопоставляет ключ с контактом. */
    override fun incomingPackets(): Flow<Pair<ByteArray, ByteArray>> = link.incoming

    private companion object { const val KEY_SIZE = 32 }
}
