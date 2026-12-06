package com.ramka.data.repository

import com.ramka.domain.model.Contact
import com.ramka.domain.model.NetworkAddress
import com.ramka.domain.model.TransportChannel
import com.ramka.domain.repository.TransportRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.merge

/**
 * Выбирает транспорт для контакта. Порядок (при неудаче — следующий):
 * 1. локальная сеть (LAN/mDNS) — если у контакта есть LAN-адрес;
 * 2. LoRa/Meshtastic — если [lora] задан И у контакта есть `nodeId` (LoRa-пара). Контакт только для LAN (есть адрес, нет `nodeId`) по LoRa не пробуется:
 *    пара и ключи там появляются отдельно (QR LoRa), а лишняя попытка лишь затирала бы причину настоящей неудачи LAN.
 *
 * `false` оставляет сообщение в Outbox, дальше работает backoff. Приём: потоки LAN и LoRa объединяются; сбой потока одного канала не
 * обрывает приём по другому.
 *
 * @param onChannelUsed сообщает, каким каналом ушёл пакет (null — не ушёл никак); нужен для индикации в чате.
 */
class CompositeTransportRepository(
    private val lan: TransportRepository,
    private val lora: TransportRepository? = null,
    private val onChannelUsed: (contactId: String, channel: TransportChannel?) -> Unit = { _, _ -> }
) : TransportRepository {

    override suspend fun sendEncryptedPacket(contact: Contact, packet: ByteArray): Boolean {
        if (contact.lastKnownAddress is NetworkAddress.Lan && lan.trySend(contact, packet)) {
            return used(contact, TransportChannel.LOCAL_WIFI)
        }
        if (lora != null && contact.nodeId != null && lora.trySend(contact, packet)) {
            return used(contact, TransportChannel.LORA)
        }
        onChannelUsed(contact.localId, null)
        return false
    }

    private fun used(contact: Contact, channel: TransportChannel): Boolean {
        onChannelUsed(contact.localId, channel)
        return true
    }

    /** Транспорт не должен бросать исключений; если всё же бросил — это «не вышло», а не падение приложения. */
    private suspend fun TransportRepository.trySend(contact: Contact, packet: ByteArray): Boolean =
        try {
            sendEncryptedPacket(contact, packet)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }

    override fun incomingPackets(): Flow<Pair<ByteArray, ByteArray>> {
        val direct = lan.incomingPackets()
        val radio = lora ?: return direct
        // Сбой одного канала приёма (например, LAN не смог открыть порт) не должен останавливать другой.
        return merge(direct.catch { }, radio.incomingPackets().catch { })
    }
}
