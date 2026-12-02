package com.ramka.crypto.lora

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * Эталонные векторы получены из libsodium (`crypto_aead_xchacha20poly1305_ietf_encrypt`, через PyNaCl):
 * совпадение шифртекста байт в байт подтверждает и HChaCha20, и всю композицию.
 */
class XChaCha20Poly1305Test {

    private class V(val key: String, val nonce: String, val plaintext: String, val aad: String, val ciphertextAndTag: String)

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val VECTORS = listOf(
            V("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f", "000102030405060708090a0b0c0d0e0f1011121314151617", "", "", "2d351a65cd1abe591f22dc1269c82d90"),
            V("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f", "000102030405060708090a0b0c0d0e0f1011121314151617", "68656c6c6f", "616164", "f6a76313ff01d07fdd1e9418968d4e6ec0a979104b"),
            V("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f", "404142434445464748494a4b4c4d4e4f5051525354555657", "d09fd180d0b8d0b2d0b5d1822c20d0bcd0b8d1802120d0add182d0be20d182d0b5d181d182", "0200", "2193a2748b4824e82ba7a651da8e4de9e2ffa3ee24644c411b3825b262848f18b5ed91aca9daf1e55f198cb3c40ae3f7dcc6df91d2"),
            V("52f22665a60c12d289185d950ee8813609166f6b113d178d6c0fd3901ff239a1", "a095f20f9395650cf9380b8edb224a6b248a1e924e8fd0ae", "2e1a9492a3305f188cb610900f9e347fae886dc6507795ec745c4c3fcb2eb2c73e14934c867ee057ba72499bfa121e836b2ac15726ee7d6b0af6ab13c38e92cae0d15057b159987f94cc7411d717f14579b2aa100fbbb34fa593feaed27248b762e3ab58", "05f0", "eea81fb11647583236ea55a6fcf75a521fa99c2de199d870af3f453b213b3c65800a306f2178d72ae2bd8a2fb9c1702b2af6aad4d096d08481fa397b47dd60dc5c43b1b1f76bebe4f56f890961f5ded531011b75f96227e1f8e19ac0ecfba04bf14df8b28f7fff02ea7b504f3992944a2f867f56"),
            V("765a2b9c1d7e0f37c44921bd3f6564eadf7f142a72668c47e223d16edd8c47b4", "6afc5baee261f53b26152d263ba83b037cd4962e43480125", "6b885e9c9051f320b0db83f39ea7adbd0d74e6dec7f3dfaecc8f646566641a7ba2660f3011fc3570291c57990d1a0091268919f25d9d0612df359d6026a240f4589a5d791f1dd97cfefa777a7b4f15241abf57bd437ad4b129840534f3f3875c25b08bea06c2874cfaa4dd17b2d842845de82a5bc539888ac78054a2399ccfc9fcc2da31ce3dd166bdcd3a33847e5bbb07fd07ca47784231b19af45872ceefb9fc59f4f95d14381a3a783256347b9ffce69cd7007ae8a758cca415d5a91ee8", "63c8", "3a2ea1b5f25ad3f4a043e386257d7ea34899e228835d104abdb5262e830ff22aa76ed08247689ea3ebb4c4c74faed127dd0eca792b5eb358e8b156fe9e1fc52a3ecd0efc8eabc4d5e7956e42a8c7af4d3de0ffc2e9527b5a64db3a3aba4c7cd074b8bb901ad7db5f0cc33c798ea068a40b4f1181a483f5dee1cffd49999387793ebec2dbed274df9c6b46232f76a996b4e4c8f87af69f001671252f39eab9ff601565a86c638fc21d6e44fd87b1b23fe65023fa52cf8a401ef073e8c7866f23e36ecd1b14f4fa56cb8e2982bc58bbf"),
            V("b6c0337ae32d6fcaa25516cdf2f8b8657666bef215b9282bfe20072697e777ce", "a7259cd398fa79a8ef59278c8c210503ccf8b9a61a86bfef", "236ffcdf31d3df360740364a803dc39653428b6bd5210fe8bd5ae575a995d0e7846bd3eae080218826868204df70c62e9b01c6cc262c24799eb91e8e0f53ae84878e7bc8c61be28f0e3f30460ac51981738f07c2e4e91071539cf9819b8333b146738288ce7a81f13fb285e0e0f1ed42ec8fe4f133d772236a1f64715012ab3d6d1236ab4dc81fe5c627f0b7a4a95d2440e223f77738bff31865e27c29fdaad53929b46efe8367566b325b5117b85d04568d7570b4046254849f4b83f5101c", "4200", "f95fb981897c14ef8792aa6fff4e0dcf9b44d907331ba9085d75e59994d1220b7568f9578fcd75a5adcda6cc00b684730fbe177803ca889ba34b8455b8e32b805c4c443dcf85b4e546d9b1fbfd9a9875096953aaecba88407c80a4b1913ee6f9b56d3165a9edcbb5d27febd6ef5bd67e80e052ddf3c6ca3b043300138796119392166391485466a328cc54526db5f33d24d93183207fc54a22e76dde05db8e57ffc255676af8eb5c6c8e90694aae725b76e71098330db9c52a5d36e50670fe18f32223a89949f1853be6182bce6e4a"),
    )

    @Test
    fun `seal matches libsodium vectors`() {
        for (v in VECTORS) {
            val actual = XChaCha20Poly1305.seal(hex(v.key), hex(v.nonce), hex(v.plaintext), hex(v.aad))
            assertArrayEquals(hex(v.ciphertextAndTag), actual)
        }
    }

    @Test
    fun `open decrypts libsodium vectors`() {
        for (v in VECTORS) {
            val actual = XChaCha20Poly1305.open(hex(v.key), hex(v.nonce), hex(v.ciphertextAndTag), hex(v.aad))
            assertNotNull(actual)
            assertArrayEquals(hex(v.plaintext), actual)
        }
    }

    @Test
    fun `HChaCha20 matches the draft-irtf-cfrg-xchacha test vector`() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = hex("000000090000004a0000000031415927")
        val out = XChaCha20Poly1305.hChaCha20(key, nonce)
        assertArrayEquals(hex("82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc"), out)
    }

    @Test
    fun `tampering with any byte is detected`() {
        val v = VECTORS[3]
        val key = hex(v.key); val nonce = hex(v.nonce); val aad = hex(v.aad)
        val ct = hex(v.ciphertextAndTag)
        for (i in ct.indices) {
            val bad = ct.copyOf(); bad[i] = (bad[i].toInt() xor 0x01).toByte()
            assertNull("байт $i", XChaCha20Poly1305.open(key, nonce, bad, aad))
        }
    }

    @Test
    fun `wrong key, nonce or aad is rejected`() {
        val v = VECTORS[1]
        val key = hex(v.key); val nonce = hex(v.nonce); val aad = hex(v.aad); val ct = hex(v.ciphertextAndTag)
        assertNotNull(XChaCha20Poly1305.open(key, nonce, ct, aad))
        assertNull(XChaCha20Poly1305.open(key.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }, nonce, ct, aad))
        assertNull(XChaCha20Poly1305.open(key, nonce.copyOf().also { it[23] = (it[23].toInt() xor 1).toByte() }, ct, aad))
        assertNull(XChaCha20Poly1305.open(key, nonce.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }, ct, aad))
        assertNull(XChaCha20Poly1305.open(key, nonce, ct, byteArrayOf()))
    }

    @Test
    fun `random nonce roundtrip and uniqueness`() {
        val key = ByteArray(32) { (it * 3).toByte() }
        val aad = byteArrayOf(1, 2)
        val pt = "Привет".toByteArray()
        val a = XChaCha20Poly1305.sealWithRandomNonce(key, pt, aad)
        val b = XChaCha20Poly1305.sealWithRandomNonce(key, pt, aad)
        assertEquals(24 + pt.size + 16, a.size)
        assertFalse("два шифрования одного текста не должны совпадать", a.contentEquals(b))
        assertArrayEquals(pt, XChaCha20Poly1305.openWithNonce(key, a, aad))
        assertArrayEquals(pt, XChaCha20Poly1305.openWithNonce(key, b, aad))
    }

    @Test
    fun `malformed input returns null instead of throwing`() {
        val key = ByteArray(32)
        assertNull(XChaCha20Poly1305.openWithNonce(key, ByteArray(39), byteArrayOf()))
        assertNull(XChaCha20Poly1305.open(key, ByteArray(24), ByteArray(15), byteArrayOf()))
        assertNull(XChaCha20Poly1305.open(ByteArray(31), ByteArray(24), ByteArray(40), byteArrayOf()))
        assertNull(XChaCha20Poly1305.open(key, ByteArray(23), ByteArray(40), byteArrayOf()))
    }

    @Test
    fun `empty plaintext gives just the tag`() {
        val key = ByteArray(32) { 9 }
        val sealed = XChaCha20Poly1305.sealWithRandomNonce(key, byteArrayOf(), byteArrayOf())
        assertEquals(24 + 16, sealed.size)
        assertTrue(XChaCha20Poly1305.openWithNonce(key, sealed, byteArrayOf())!!.isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wrong key size is rejected on seal`() {
        XChaCha20Poly1305.seal(ByteArray(16), ByteArray(24), byteArrayOf(), byteArrayOf())
    }
}
