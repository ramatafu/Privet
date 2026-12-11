package com.ramka.app.ui.groups

import com.ramka.domain.model.TransportChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Группа выглядит и ведёт себя как личный чат: шапка, текст о шифровании, канал, общий список. */
class GroupChatUITest {

    @Test fun `avatar shows the first letter of the real group name, not a placeholder`() {
        assertEquals("О", GroupChatPresenter.header(group("отряд связи")).avatarLetter)
        assertEquals("Д", GroupChatPresenter.avatarLetter("  Дача"))
        assertEquals("1", GroupChatPresenter.avatarLetter("1 этаж"))
        assertNull("для пустого названия — значок человека, как у контакта", GroupChatPresenter.avatarLetter("   "))
    }

    @Test fun `header title is the group name`() {
        assertEquals("Отряд", GroupChatPresenter.header(group()).title)
    }

    @Test fun `banner adds one line with the participant count and correct Russian plural`() {
        fun line(n: Int) = GroupChatPresenter.bannerExtraLine(group(roster = List(n) { com.ramka.domain.group.RosterEntry("m$it", "n$it") }))
        assertEquals("Группа: 1 участник.", line(1)); assertEquals("Группа: 3 участника.", line(3)); assertEquals("Группа: 5 участников.", line(5))
        assertEquals("Группа: 11 участников.", line(11)); assertEquals("Группа: 12 участников.", line(12)); assertEquals("Группа: 21 участник.", line(21))
        assertEquals("Группа: 20 участников.", line(20))
    }

    @Test fun `participant count includes me and is never zero`() {
        assertEquals(4, GroupChatPresenter.memberCount(group()))
        assertEquals(1, GroupChatPresenter.memberCount(group(roster = emptyList())))
    }

    @Test fun `channel badge - most used channel among members, ties by priority, predicted when nothing was sent`() {
        val ids = listOf("a", "b", "c")
        assertEquals(TransportChannel.LORA, GroupChatPresenter.channel(ids, mapOf("a" to TransportChannel.LORA, "b" to TransportChannel.LORA, "c" to TransportChannel.LOCAL_WIFI), null))
        assertEquals("ничья — локальная сеть приоритетнее", TransportChannel.LOCAL_WIFI, GroupChatPresenter.channel(ids, mapOf("a" to TransportChannel.LORA, "b" to TransportChannel.LOCAL_WIFI), null))
        assertEquals(TransportChannel.BLE_DIRECT, GroupChatPresenter.channel(ids, mapOf("a" to TransportChannel.LORA, "b" to TransportChannel.BLE_DIRECT), null))
        assertEquals(TransportChannel.LOCAL_WIFI, GroupChatPresenter.channel(ids, emptyMap(), TransportChannel.LOCAL_WIFI))
        assertNull(GroupChatPresenter.channel(ids, emptyMap(), null))
        assertEquals("чужие контакты не учитываются", TransportChannel.LORA, GroupChatPresenter.channel(ids, mapOf("zzz" to TransportChannel.LOCAL_WIFI), TransportChannel.LORA))
    }

    // ---------- общий список чатов ----------

    private fun titles(contacts: List<com.ramka.domain.model.Contact>, groups: List<com.ramka.domain.model.Group>) =
        GroupChatPresenter.mergeChats(contacts, groups) { it.alias }.map { it.title }

    @Test fun `groups and personal chats are in one list, alphabetical like the personal ones`() {
        val r = titles(listOf(contact("1", "Анна"), contact("2", "Яна")), listOf(group("Дача"), group("Бригада")))
        assertEquals(listOf("Анна", "Бригада", "Дача", "Яна"), r)
    }

    @Test fun `favorites stay first, then chats with unread, groups included`() {
        val r = titles(
            listOf(contact("s", "Избранное", self = true), contact("1", "Анна"), contact("2", "Яна", unread = 2)),
            listOf(group("Бригада", unread = 1), group("Арбуз"))
        )
        assertEquals(listOf("Избранное", "Бригада", "Яна", "Анна", "Арбуз"), r)
    }

    @Test fun `case is ignored when sorting and equal names keep their previous order`() {
        val r = titles(listOf(contact("1", "ольга"), contact("2", "Ольга")), listOf(group("ОЛЬГА")))
        assertEquals(listOf("ольга", "Ольга", "ОЛЬГА"), r)
    }

    @Test fun `group entry has the same fields a personal row shows - name, unread badge, no favorite star`() {
        val e = GroupChatPresenter.mergeChats(emptyList(), listOf(group("Бригада", unread = 3))) { it.alias }.single()
        assertEquals("Бригада", e.title); assertEquals(3, e.unread); assertTrue(!e.isFavorite); assertEquals("group_$GROUP_ID", e.key)
    }

    @Test fun `keys of groups and contacts never collide`() {
        val r = GroupChatPresenter.mergeChats(listOf(contact(GROUP_ID, "Тот же id")), listOf(group())) { it.alias }
        assertEquals(2, r.map { it.key }.toSet().size)
    }
}
