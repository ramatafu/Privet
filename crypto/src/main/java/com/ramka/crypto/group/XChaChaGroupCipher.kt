package com.ramka.crypto.group

import com.ramka.crypto.lora.XChaCha20Poly1305
import com.ramka.domain.group.GroupCipher
import java.security.SecureRandom

/**
 * Шифр группы ([GroupCipher]) на XChaCha20-Poly1305 с ключом группы (32 байта). Случайный 192-битный nonce на каждое сообщение:
 * счётчика нет, поэтому он не нужен ни при перезапуске, ни у нескольких устройств-отправителей с одним ключом.
 * Новые примитивы не добавлены — используется уже проверенный [XChaCha20Poly1305] (вектора libsodium в его тестах).
 */
class XChaChaGroupCipher(private val random: SecureRandom = SecureRandom()) : GroupCipher {
    override fun newKey(): ByteArray = ByteArray(XChaCha20Poly1305.KEY_SIZE).also { random.nextBytes(it) }

    override fun seal(key: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray =
        XChaCha20Poly1305.sealWithRandomNonce(key, plaintext, aad, random)

    override fun open(key: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
        if (sealed.size < XChaCha20Poly1305.NONCE_SIZE + XChaCha20Poly1305.TAG_SIZE) return null
        val nonce = sealed.copyOfRange(0, XChaCha20Poly1305.NONCE_SIZE)
        return XChaCha20Poly1305.open(key, nonce, sealed.copyOfRange(XChaCha20Poly1305.NONCE_SIZE, sealed.size), aad)
    }
}
