package com.ramka.crypto.group

import com.ramka.crypto.keys.KeyValueStore
import com.ramka.domain.group.GroupKeyStore

/**
 * Ключи групп и ожидающие приглашения в [KeyValueStore] — на устройстве это `SecureKeyStore` (EncryptedSharedPreferences, мастер-ключ в
 * Android Keystore), как секреты LoRa-пар. В базу данных ключи не попадают. Значения никогда не логируются.
 */
class SecureGroupKeyStore(private val store: KeyValueStore) : GroupKeyStore {

    override fun putKey(groupId: String, epoch: Int, key: ByteArray) {
        store.putBytes(keyName(groupId, epoch), key)
        val epochs = (epochsOf(groupId) + epoch.toByte()).distinct().toByteArray()
        store.putBytes(epochsName(groupId), epochs)
    }

    override fun getKey(groupId: String, epoch: Int): ByteArray? = store.getBytes(keyName(groupId, epoch))?.takeIf { it.isNotEmpty() }

    override fun removeKeys(groupId: String) {
        epochsOf(groupId).forEach { store.remove(keyName(groupId, it.toInt() and 0xFF)) }
        store.remove(epochsName(groupId))
    }

    override fun putInvite(groupId: String, packet: ByteArray) = store.putBytes(inviteName(groupId), packet)
    override fun getInvite(groupId: String): ByteArray? = store.getBytes(inviteName(groupId))?.takeIf { it.isNotEmpty() }
    override fun removeInvite(groupId: String) = store.remove(inviteName(groupId))

    private fun epochsOf(groupId: String): List<Byte> = store.getBytes(epochsName(groupId))?.toList().orEmpty()
    private fun keyName(groupId: String, epoch: Int) = "group_key_${groupId}_$epoch"
    private fun epochsName(groupId: String) = "group_epochs_$groupId"
    private fun inviteName(groupId: String) = "group_invite_$groupId"
}
