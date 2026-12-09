package com.ramka.crypto.group

import com.ramka.domain.group.GroupMessageCodec
import com.ramka.domain.group.GroupPacket
import com.ramka.domain.group.GroupWire
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Групповой ключ и шифрование сообщений группы (XChaCha20-Poly1305). */
class GroupCryptoTest {
    private val cipher = XChaChaGroupCipher()
    private val codec = GroupMessageCodec(cipher)
    private val groupId = UUID.randomUUID().toString()
    private val me = UUID.randomUUID().toString()
    private val messageId = UUID.randomUUID().toString()

    private fun open(bytes: ByteArray, key: ByteArray, id: String = messageId) =
        codec.open(GroupWire.decode(bytes) as GroupPacket.Text, key, id)

    @Test fun `generated key is 32 bytes and keys differ`() {
        val a = cipher.newKey(); val b = cipher.newKey()
        assertEquals(32, a.size)
        assertFalse(a.contentEquals(b))
        assertFalse(a.all { it == 0.toByte() })
    }

    @Test fun `seal and open round trip returns sender and text`() {
        val key = cipher.newKey()
        val packet = codec.seal(groupId, 0, key, messageId, me, "Привет, группа! 👋")
        val opened = open(packet, key)
        assertNotNull(opened)
        assertEquals(me, opened!!.senderMemberId)
        assertEquals("Привет, группа! 👋", opened.text)
    }

    @Test fun `same text sealed twice gives different ciphertext`() {
        val key = cipher.newKey()
        assertFalse(codec.seal(groupId, 0, key, messageId, me, "a").contentEquals(codec.seal(groupId, 0, key, messageId, me, "a")))
    }

    @Test fun `wrong key does not open`() {
        val packet = codec.seal(groupId, 0, cipher.newKey(), messageId, me, "секрет")
        assertNull(open(packet, cipher.newKey()))
    }

    @Test fun `tampered ciphertext is rejected`() {
        val key = cipher.newKey()
        val packet = codec.seal(groupId, 0, key, messageId, me, "секрет")
        packet[packet.size - 1] = (packet[packet.size - 1].toInt() xor 1).toByte()
        assertNull(open(packet, key))
    }

    @Test fun `ciphertext is bound to message id, group and epoch`() {
        val key = cipher.newKey()
        val packet = codec.seal(groupId, 0, key, messageId, me, "x")
        assertNull("другой messageId", open(packet, key, UUID.randomUUID().toString()))
        val otherGroup = GroupWire.decode(packet) as GroupPacket.Text
        assertNull("другая группа", codec.open(GroupPacket.Text(otherGroup.epoch, UUID.randomUUID().toString(), 0, 0, otherGroup.sealed), key, messageId))
        assertNull("другая эпоха", codec.open(GroupPacket.Text(1, otherGroup.groupId, 0, 0, otherGroup.sealed), key, messageId))
    }

    @Test fun `plaintext does not appear in the packet`() {
        val key = cipher.newKey()
        val text = "очень-секретный-текст-1234567890"
        val packet = codec.seal(groupId, 0, key, messageId, me, text)
        assertFalse(String(packet, Charsets.ISO_8859_1).contains("1234567890"))
        assertFalse(GroupWire.wrap(packet).contains("1234567890"))
    }

    @Test fun `short or empty sealed data is rejected without exception`() {
        val key = cipher.newKey()
        assertNull(cipher.open(key, ByteArray(0), ByteArray(0)))
        assertNull(cipher.open(key, ByteArray(0), ByteArray(39)))
    }

    @Test fun `empty text round trips`() {
        val key = cipher.newKey()
        assertEquals("", open(codec.seal(groupId, 0, key, messageId, me, ""), key)!!.text)
    }

    @Test fun `longest allowed text fits one LoRa message after wrapping`() {
        val key = cipher.newKey()
        val text = "я".repeat(GroupWire.MAX_TEXT_BYTES / 2)
        val wrapped = GroupWire.wrap(codec.seal(groupId, 0, key, messageId, me, text))
        // лимит текста LoRa: 6 фрагментов × 152 − 16 = 896 байт
        assertTrue("упаковано ${wrapped.length} Б", wrapped.toByteArray().size <= 896)
        assertArrayEquals(text.toByteArray(), open(GroupWire.unwrap(wrapped)!!, key)!!.text.toByteArray())
    }
}
