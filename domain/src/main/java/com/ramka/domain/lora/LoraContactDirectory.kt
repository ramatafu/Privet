package com.ramka.domain.lora

import com.ramka.domain.model.Contact

/**
 * Что LoRa-транспорту нужно знать о контактах. Реализация (`:data`) опирается на `ContactRepository`; транспорт от БД не зависит.
 */
interface LoraContactDirectory {
    /** Контакты, с которыми возможна LoRa-пара (кроме «Избранного»). */
    suspend fun contacts(): List<Contact>

    /** Запоминает новый nodeId контакта (замена ноды). Вызывается только по достоверному «привет» из шифртекста. */
    suspend fun bindNode(contactId: String, nodeId: String)

    /** Создаёт контакт для собеседника, отсканировавшего наш QR. [identity] — `Contact.publicKey` (см. `LoraKeys.deriveIdentity`). */
    suspend fun createContactFromHello(name: String, nodeId: String, identity: ByteArray): Contact
}
