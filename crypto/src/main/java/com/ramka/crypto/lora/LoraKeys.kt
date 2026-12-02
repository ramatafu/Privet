package com.ramka.crypto.lora

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.security.SecureRandom

/** Роль в паре: «инициатор» показал QR-приглашение, «ответчик» его отсканировал. От роли зависит, какой ключ для отправки. */
enum class LoraRole {
    INITIATOR, RESPONDER;

    val sendDirection: LoraDirection get() = if (this == INITIATOR) LoraDirection.INITIATOR_TO_RESPONDER else LoraDirection.RESPONDER_TO_INITIATOR
    val receiveDirection: LoraDirection get() = if (this == INITIATOR) LoraDirection.RESPONDER_TO_INITIATOR else LoraDirection.INITIATOR_TO_RESPONDER
}

enum class LoraDirection(internal val info: String) {
    INITIATOR_TO_RESPONDER("dir:init->resp"),
    RESPONDER_TO_INITIATOR("dir:resp->init")
}

/**
 * Ключи LoRa-канала (см. LORA_PROTOCOL.md §4). Из 256-битного секрета `s`, переданного через QR:
 *
 *   root          = HKDF-SHA256(ikm = s,    salt = "privet-lora-v1", info = "root")
 *   dirKey(dir)   = HKDF-SHA256(ikm = root, salt = "privet-lora-v1", info = dir)         // отдельный ключ на направление
 *   epochKey(e+1) = HKDF-SHA256(ikm = epochKey(e), salt = "privet-lora-v1", info = "ratchet")
 *
 * Разные ключи по направлениям исключают атаку отражением. Хэш-храповик (`ratchet`) односторонний: зная ключ эпохи e+1,
 * ключ эпохи e не восстановить (forward secrecy включается во второй версии протокола; в v1 используется эпоха 0).
 * Android Keystore ChaCha-ключи не поддерживает, поэтому секрет генерируется из [SecureRandom] и хранится в
 * [com.ramka.crypto.securestorage.SecureKeyStore] (его мастер-ключ AES-256-GCM лежит в Keystore и не экспортируется).
 */
object LoraKeys {

    const val SECRET_SIZE = 32
    const val KEY_SIZE = 32
    const val MAX_EPOCH = 255

    private val SALT = "privet-lora-v1".toByteArray(Charsets.US_ASCII)

    fun generateSecret(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(SECRET_SIZE).also { random.nextBytes(it) }

    fun deriveRootKey(secret: ByteArray): ByteArray {
        require(secret.size == SECRET_SIZE) { "Секрет должен быть 32 байта" }
        return hkdf(secret, SALT, "root".toByteArray(Charsets.US_ASCII), KEY_SIZE)
    }

    fun deriveDirectionKey(rootKey: ByteArray, direction: LoraDirection): ByteArray =
        hkdf(rootKey, SALT, direction.info.toByteArray(Charsets.US_ASCII), KEY_SIZE)

    /**
     * Производный 32-байтный идентификатор пары. Лежит в `Contact.publicKey` LoRa-контакта (поле обязательное, а X25519-ключа у такого
     * контакта нет); по нему входящий пакет сопоставляется с контактом. Знают только двое участников.
     */
    fun deriveIdentity(secret: ByteArray): ByteArray {
        val root = deriveRootKey(secret)
        val id = hkdf(root, SALT, "identity".toByteArray(Charsets.US_ASCII), KEY_SIZE)
        root.fill(0)
        return id
    }

    /** Следующий ключ в цепочке: односторонняя функция предыдущего. */
    fun ratchet(key: ByteArray): ByteArray = hkdf(key, SALT, "ratchet".toByteArray(Charsets.US_ASCII), KEY_SIZE)

    /** Ключ направления для эпохи [epoch] (0..255): эпоха 0 — сам ключ направления, дальше [epoch] шагов храповика. */
    fun epochKey(directionKey: ByteArray, epoch: Int): ByteArray {
        require(epoch in 0..MAX_EPOCH) { "epoch должна быть в 0..255" }
        var key = directionKey.copyOf()
        repeat(epoch) {
            val next = ratchet(key)
            key.fill(0)
            key = next
        }
        return key
    }

    /** HKDF-SHA256 (RFC 5869). */
    internal fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(ikm, salt, info))
        return ByteArray(length).also { generator.generateBytes(it, 0, length) }
    }
}
