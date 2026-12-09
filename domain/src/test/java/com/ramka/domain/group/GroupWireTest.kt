package com.ramka.domain.group

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class GroupWireTest {
    private fun id() = UUID.randomUUID().toString()
    private fun invite(members: Int, nameLen: Int = 8) = GroupInvite(
        id(), "Г".repeat(12), 0, ByteArray(32) { it.toByte() }, id(), id(),
        List(members) { RosterEntry(id(), "и".repeat(nameLen / 2)) }
    )

    @Test fun `uuid survives bytes round trip`() {
        val u = id()
        assertEquals(u, GroupWire.uuidString(GroupWire.uuidBytes(u), 0))
    }

    @Test fun `wrap and unwrap round trip, plain text is not a group text`() {
        val b = ByteArray(50) { it.toByte() }
        assertArrayEquals(b, GroupWire.unwrap(GroupWire.wrap(b)))
        assertFalse(GroupWire.isGroupText("обычное сообщение"))
        assertNull(GroupWire.unwrap("обычное сообщение"))
        assertNull(GroupWire.unwrap(GroupWire.PREFIX + "###не-base64###"))
    }

    @Test fun `invite round trip keeps key, ids and roster`() {
        val i = invite(3)
        val back = (GroupWire.decode(GroupWire.encodeInvite(i)) as GroupPacket.Invite).invite
        assertEquals(i.groupId, back.groupId); assertEquals(i.groupName, back.groupName)
        assertArrayEquals(i.groupKey, back.groupKey)
        assertEquals(i.yourMemberId, back.yourMemberId); assertEquals(i.creatorMemberId, back.creatorMemberId)
        assertEquals(i.roster.map { it.memberId to it.name }, back.roster.map { it.memberId to it.name })
    }

    @Test fun `invite for a full group fits one LoRa message`() {
        val wrapped = GroupWire.wrap(GroupWire.encodeInvite(invite(GroupWire.MAX_MEMBERS, GroupWire.MAX_ROSTER_NAME_BYTES)))
        assertTrue("приглашение ${wrapped.toByteArray().size} Б", wrapped.toByteArray().size <= 896)
    }

    @Test fun `long names are cut on a character boundary`() {
        val i = GroupInvite(id(), "Ж".repeat(40), 0, ByteArray(32), id(), id(), listOf(RosterEntry(id(), "Ё".repeat(20))))
        val back = (GroupWire.decode(GroupWire.encodeInvite(i)) as GroupPacket.Invite).invite
        assertTrue(back.groupName.toByteArray().size <= GroupWire.MAX_GROUP_NAME_BYTES)
        assertTrue(back.groupName.all { it == 'Ж' })
        assertTrue(back.roster[0].name.all { it == 'Ё' })
    }

    @Test fun `join round trip`() {
        val g = id(); val m = id()
        val p = GroupWire.decode(GroupWire.encodeJoin(g, m)) as GroupPacket.Join
        assertEquals(g, p.groupId); assertEquals(m, p.memberId)
    }

    @Test fun `garbage and truncated packets decode to null, never throw`() {
        assertNull(GroupWire.decode(ByteArray(0)))
        assertNull(GroupWire.decode(byteArrayOf(9, 9, 9)))
        val full = GroupWire.encodeInvite(invite(2))
        for (n in listOf(1, 5, 20, 60, full.size - 1)) assertNull("обрезано до $n", GroupWire.decode(full.copyOf(n)))
        assertNull(GroupWire.decode(GroupWire.encodeJoin(id(), id()).copyOf(10)))
        assertNull(GroupWire.decode(byteArrayOf(GroupWire.KIND_TEXT.toByte(), 0, 1, 2, 3)))
    }

    @Test fun `invite toString does not leak the key`() {
        val i = invite(1)
        assertFalse(i.toString().contains("groupKey"))
    }

    @Test fun `routing header round trips and rerouting keeps the ciphertext`() {
        val sealed = ByteArray(60) { it.toByte() }; val g = id()
        val p = GroupWire.decode(GroupWire.encodeText(0, g, 2, 0b1010_0000_0000_0000_0101, sealed)) as GroupPacket.Text
        assertEquals(2, p.hop); assertEquals(0b1010_0000_0000_0000_0101, p.targeted); assertEquals(g, p.groupId)
        assertArrayEquals(sealed, p.sealed)
        val r = GroupWire.decode(GroupWire.rerouted(GroupWire.encodeText(0, g, 0, 0, sealed), 3, 7)!!) as GroupPacket.Text
        assertEquals(3, r.hop); assertEquals(7, r.targeted); assertArrayEquals(sealed, r.sealed)
        assertNull(GroupWire.rerouted(GroupWire.encodeJoin(g, id()), 1, 1))
    }

    @Test fun `member bit follows roster order and unknown member has no bit`() {
        val roster = List(5) { RosterEntry(id(), "n$it") }
        assertEquals(1, GroupWire.bitOf(roster, roster[0].memberId)); assertEquals(1 shl 4, GroupWire.bitOf(roster, roster[4].memberId))
        assertEquals(0, GroupWire.bitOf(roster, id()))
    }
}
