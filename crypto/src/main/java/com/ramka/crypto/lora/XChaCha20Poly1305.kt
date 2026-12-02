package com.ramka.crypto.lora

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.SecureRandom

/**
 * XChaCha20-Poly1305 (AEAD, 24-байтный nonce) — стандартная конструкция из draft-irtf-cfrg-xchacha, как в libsodium
 * (`crypto_aead_xchacha20poly1305_ietf`):
 *
 *   subkey = HChaCha20(key, nonce[0..16))
 *   ciphertext‖tag = ChaCha20-Poly1305(subkey, nonce12 = 0x00000000 ‖ nonce[16..24), aad, plaintext)
 *
 * В Bouncy Castle готового XChaCha нет, поэтому здесь добавлена только маленькая функция HChaCha20 (ядро ChaCha без
 * финального сложения, ~25 строк); сам AEAD — проверенный `ChaCha20Poly1305` из BC, тот же, что в [com.ramka.crypto.ratchet.MessageCipher].
 * Корректность HChaCha20 и всей композиции проверена сверкой с эталонными векторами libsodium (см. XChaCha20Poly1305Test).
 *
 * Зачем XChaCha, а не ChaCha20-Poly1305 с счётчиком: nonce здесь СЛУЧАЙНЫЙ (192 бита), коллизии пренебрежимо маловероятны, поэтому
 * не нужен счётчик, переживающий падение процесса, откат бэкапа и два устройства (повтор nonce с ChaCha20-Poly1305 раскрывает ключ).
 * Цена — 24 байта nonce на каждый кадр (см. LORA_PROTOCOL.md).
 */
object XChaCha20Poly1305 {

    const val KEY_SIZE = 32
    const val NONCE_SIZE = 24
    const val TAG_SIZE = 16

    /** Шифрует с явным nonce (для тестов и векторов). Возвращает `ciphertext ‖ tag`. Для боевого кода — [sealWithRandomNonce]. */
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        require(key.size == KEY_SIZE) { "Ожидается ключ длиной 32 байта" }
        require(nonce.size == NONCE_SIZE) { "Ожидается nonce длиной 24 байта" }
        val subkey = hChaCha20(key, nonce.copyOfRange(0, 16))
        try {
            val cipher = ChaCha20Poly1305()
            cipher.init(true, AEADParameters(KeyParameter(subkey), TAG_SIZE * 8, innerNonce(nonce), aad))
            val out = ByteArray(cipher.getOutputSize(plaintext.size))
            val len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
            val total = len + cipher.doFinal(out, len)
            return if (total == out.size) out else out.copyOf(total)
        } finally {
            subkey.fill(0)
        }
    }

    /** Генерирует случайный nonce и возвращает `nonce ‖ ciphertext ‖ tag`. */
    fun sealWithRandomNonce(key: ByteArray, plaintext: ByteArray, aad: ByteArray, random: SecureRandom = SecureRandom()): ByteArray {
        val nonce = ByteArray(NONCE_SIZE).also { random.nextBytes(it) }
        return nonce + seal(key, nonce, plaintext, aad)
    }

    /** Расшифровывает `ciphertext ‖ tag`. null — тег не сошёлся (подделка, не тот ключ/nonce/aad) или вход слишком короткий. */
    fun open(key: ByteArray, nonce: ByteArray, ciphertextAndTag: ByteArray, aad: ByteArray): ByteArray? {
        if (key.size != KEY_SIZE || nonce.size != NONCE_SIZE || ciphertextAndTag.size < TAG_SIZE) return null
        val subkey = hChaCha20(key, nonce.copyOfRange(0, 16))
        try {
            val cipher = ChaCha20Poly1305()
            cipher.init(false, AEADParameters(KeyParameter(subkey), TAG_SIZE * 8, innerNonce(nonce), aad))
            val out = ByteArray(cipher.getOutputSize(ciphertextAndTag.size))
            val len = cipher.processBytes(ciphertextAndTag, 0, ciphertextAndTag.size, out, 0)
            val total = len + cipher.doFinal(out, len)
            return if (total == out.size) out else out.copyOf(total)
        } catch (e: InvalidCipherTextException) {
            return null
        } finally {
            subkey.fill(0)
        }
    }

    /** Расшифровывает `nonce ‖ ciphertext ‖ tag` (формат [sealWithRandomNonce]). */
    fun openWithNonce(key: ByteArray, nonceCiphertextTag: ByteArray, aad: ByteArray): ByteArray? {
        if (nonceCiphertextTag.size < NONCE_SIZE + TAG_SIZE) return null
        return open(
            key,
            nonceCiphertextTag.copyOfRange(0, NONCE_SIZE),
            nonceCiphertextTag.copyOfRange(NONCE_SIZE, nonceCiphertextTag.size),
            aad
        )
    }

    /** 12-байтный nonce внутреннего ChaCha20-Poly1305: 4 нулевых байта и последние 8 байт 24-байтного nonce. */
    private fun innerNonce(nonce: ByteArray): ByteArray {
        val n = ByteArray(12)
        System.arraycopy(nonce, 16, n, 4, 8)
        return n
    }

    /** HChaCha20: 20 раундов ChaCha над (константы, ключ, 16 байт nonce); результат — слова 0..3 и 12..15 без финального сложения. */
    internal fun hChaCha20(key: ByteArray, nonce16: ByteArray): ByteArray {
        require(key.size == KEY_SIZE && nonce16.size == 16)
        val s = IntArray(16)
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574 // "expand 32-byte k"
        for (i in 0 until 8) s[4 + i] = leInt(key, i * 4)
        for (i in 0 until 4) s[12 + i] = leInt(nonce16, i * 4)
        repeat(10) {
            quarterRound(s, 0, 4, 8, 12); quarterRound(s, 1, 5, 9, 13)
            quarterRound(s, 2, 6, 10, 14); quarterRound(s, 3, 7, 11, 15)
            quarterRound(s, 0, 5, 10, 15); quarterRound(s, 1, 6, 11, 12)
            quarterRound(s, 2, 7, 8, 13); quarterRound(s, 3, 4, 9, 14)
        }
        val out = ByteArray(32)
        for (i in 0 until 4) putLeInt(out, i * 4, s[i])
        for (i in 0 until 4) putLeInt(out, 16 + i * 4, s[12 + i])
        s.fill(0)
        return out
    }

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 16)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 12)
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 8)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 7)
    }

    private fun leInt(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun putLeInt(b: ByteArray, o: Int, v: Int) {
        b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte(); b[o + 2] = (v ushr 16).toByte(); b[o + 3] = (v ushr 24).toByte()
    }
}
