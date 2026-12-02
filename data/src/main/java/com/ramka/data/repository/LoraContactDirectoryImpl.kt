package com.ramka.data.repository

import com.ramka.domain.lora.LoraContactDirectory
import com.ramka.domain.model.Contact
import com.ramka.domain.model.KeyVerificationStatus
import com.ramka.domain.repository.ContactRepository
import kotlinx.coroutines.flow.first
import java.util.UUID

/** [LoraContactDirectory] поверх [ContactRepository]. */
class LoraContactDirectoryImpl(
    private val contactRepository: ContactRepository,
    private val nowEpochDay: () -> Long = { System.currentTimeMillis() / 86_400_000L }
) : LoraContactDirectory {

    override suspend fun contacts(): List<Contact> =
        contactRepository.observeContacts().first().filter { !it.isSelf }

    override suspend fun bindNode(contactId: String, nodeId: String) {
        contactRepository.updateNodeId(contactId, nodeId)
    }

    override suspend fun createContactFromHello(name: String, nodeId: String, identity: ByteArray): Contact {
        val contact = Contact(
            localId = UUID.randomUUID().toString(),
            alias = name.trim().ifEmpty { "Новый контакт" },
            publicKey = identity.copyOf(),
            // У LoRa-контакта нет Ed25519-ключа: подлинность даёт общий секрет. Поле обязательное, поэтому нули.
            signingPublicKey = ByteArray(32),
            lastKnownAddress = null,
            verification = KeyVerificationStatus.VERIFIED_BY_QR,
            addedAtEpochDay = nowEpochDay(),
            nodeId = nodeId
        )
        contactRepository.addContact(contact)
        return contact
    }
}
