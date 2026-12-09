package com.ramka.domain.group

import java.util.Base64
import java.util.UUID

/** Участник группы в списке («ростере»): идентификатор внутри группы (его выдаёт создатель) и короткое имя. */
data class RosterEntry(val memberId: String, val name: String, val joined: Boolean = false)

/** Приглашение: всё, что нужно новому участнику. Ключ [groupKey] нигде не хранится открытым текстом и в сеть уходит только внутри шифрованного канала 1-на-1. */
class GroupInvite(
    val groupId: String,
    val groupName: String,
    val epoch: Int,
    val groupKey: ByteArray,
    val yourMemberId: String,
    val creatorMemberId: String,
    val roster: List<RosterEntry>
) {
    override fun toString() = "GroupInvite(groupId=$groupId, name=$groupName)" // ключ в логи не попадает
}

/** Разобранный групповой пакет. [Text.sealed] = `nonce ‖ шифртекст ‖ тег`, расшифровывать ключом группы нужной эпохи. */
sealed class GroupPacket {
    /**
     * [hop] — сколько раз пакет уже переслан (0 — прислал сам автор); [targeted] — маска участников, которым автор/пересылающий УЖЕ отправляет
     * этот пакет (бит i = i-й участник ростера), чтобы получатели не пересылали его тем, кто и так получит. Заголовок маршрутизации не
     * шифруется и не входит в AAD (пересылающий его обновляет), поэтому недостоверен — на расшифровку не влияет.
     */
    class Text(val epoch: Int, val groupId: String, val hop: Int, val targeted: Int, val sealed: ByteArray) : GroupPacket()
    class Invite(val invite: GroupInvite) : GroupPacket()
    /** Подтверждение вступления: участник [memberId] принял приглашение в группу [groupId]. */
    class Join(val groupId: String, val memberId: String) : GroupPacket()
}

/**
 * Формат группового пакета. Едет ВНУТРИ существующего прикладного конверта `AppMessage.Text` (поле текста): так группы без единой
 * правки проходят тем же зашифрованным каналом 1-на-1, фрагментацией LoRa, Outbox-политикой и подтверждением доставки, что и личные
 * сообщения. Признак — служебный префикс [PREFIX] (символ U+0001 с клавиатуры не вводится), дальше Base64 без дополнения.
 *
 * Бинарный вид (до Base64), все идентификаторы — UUID в 16 байтах:
 * - TEXT:   `[1][epoch 1][groupId 16][hop 1][targeted 3][sealed]`, где sealed расшифровывается в `[senderMemberId 16][текст UTF-8]`;
 *           AAD = `[1][epoch][groupId][messageId ASCII 36]` — шифртекст привязан к группе, эпохе и id сообщения.
 * - INVITE: `[2][ver 1][groupId 16][epoch 1][key 32][yourMemberId 16][creatorMemberId 16][len 1][имя группы][n 1]{[memberId 16][len 1][имя]}*n`
 * - JOIN:   `[3][groupId 16][memberId 16]`
 *
 * Точного времени в пакете нет (правило проекта: время не передаётся по сети); порядок сообщений — по времени приёма.
 */
object GroupWire {
    const val PREFIX = "\u0001GRP1:"
    const val KIND_TEXT = 1
    const val KIND_INVITE = 2
    const val KIND_JOIN = 3
    private const val INVITE_VERSION = 1

    const val MAX_GROUP_NAME_BYTES = 24
    const val MAX_ROSTER_NAME_BYTES = 8
    /** Максимум участников вместе с создателем: ограничен размером приглашения по LoRa (см. тест `invite for a full group fits one LoRa message`). */
    const val MAX_MEMBERS = 20
    const val MIN_OTHER_MEMBERS = 2
    /** Максимум байт UTF-8 текста сообщения в группе: вместе с накладными укладывается в лимит текста LoRa (896 Б). */
    const val MAX_TEXT_BYTES = 500
    const val KEY_SIZE = 32

    fun isGroupText(text: String) = text.startsWith(PREFIX)

    fun wrap(binary: ByteArray): String = PREFIX + Base64.getEncoder().withoutPadding().encodeToString(binary)

    fun unwrap(text: String): ByteArray? =
        if (!isGroupText(text)) null else try { Base64.getDecoder().decode(text.substring(PREFIX.length)) } catch (e: IllegalArgumentException) { null }

    fun aad(epoch: Int, groupId: String, messageId: String): ByteArray =
        byteArrayOf(KIND_TEXT.toByte(), epoch.toByte()) + uuidBytes(groupId) + messageId.toByteArray(Charsets.US_ASCII)

    fun encodeText(epoch: Int, groupId: String, hop: Int, targeted: Int, sealed: ByteArray): ByteArray =
        byteArrayOf(KIND_TEXT.toByte(), epoch.toByte()) + uuidBytes(groupId) +
            byteArrayOf(hop.coerceIn(0, 255).toByte(), (targeted ushr 16).toByte(), (targeted ushr 8).toByte(), targeted.toByte()) + sealed

    /** Копия готового TEXT-пакета с другим маршрутным заголовком (шифртекст не меняется). `null` — это не TEXT-пакет. */
    fun rerouted(packet: ByteArray, hop: Int, targeted: Int): ByteArray? {
        val p = decode(packet) as? GroupPacket.Text ?: return null
        return encodeText(p.epoch, p.groupId, hop, targeted, p.sealed)
    }

    /** Бит участника в маске [GroupPacket.Text.targeted] по его месту в ростере; 0, если его там нет. */
    fun bitOf(roster: List<RosterEntry>, memberId: String): Int {
        val i = roster.indexOfFirst { it.memberId == memberId }
        return if (i in 0 until 24) 1 shl i else 0
    }

    fun encodeJoin(groupId: String, memberId: String): ByteArray = byteArrayOf(KIND_JOIN.toByte()) + uuidBytes(groupId) + uuidBytes(memberId)

    fun encodeInvite(i: GroupInvite): ByteArray {
        require(i.groupKey.size == KEY_SIZE) { "ключ группы — 32 байта" }
        require(i.roster.size <= MAX_MEMBERS) { "в группе не больше $MAX_MEMBERS участников" }
        val name = cut(i.groupName, MAX_GROUP_NAME_BYTES)
        var out = byteArrayOf(KIND_INVITE.toByte(), INVITE_VERSION.toByte()) + uuidBytes(i.groupId) + byteArrayOf(i.epoch.toByte()) +
            i.groupKey + uuidBytes(i.yourMemberId) + uuidBytes(i.creatorMemberId) + byteArrayOf(name.size.toByte()) + name +
            byteArrayOf(i.roster.size.toByte())
        for (r in i.roster) {
            val n = cut(r.name, MAX_ROSTER_NAME_BYTES)
            out += uuidBytes(r.memberId) + byteArrayOf(n.size.toByte()) + n
        }
        return out
    }

    /** `null` — повреждённый или незнакомый пакет (вызывающий его отбрасывает). */
    fun decode(b: ByteArray): GroupPacket? = try { decodeUnsafe(b) } catch (e: IndexOutOfBoundsException) { null } catch (e: IllegalArgumentException) { null }

    private fun decodeUnsafe(b: ByteArray): GroupPacket? {
        if (b.isEmpty()) return null
        return when (b[0].toInt()) {
            KIND_TEXT -> {
                if (b.size < 2 + 16 + 4 + 24 + 16) return null
                val mask = ((b[19].toInt() and 0xFF) shl 16) or ((b[20].toInt() and 0xFF) shl 8) or (b[21].toInt() and 0xFF)
                GroupPacket.Text(b[1].toInt() and 0xFF, uuidString(b, 2), b[18].toInt() and 0xFF, mask, b.copyOfRange(22, b.size))
            }
            KIND_JOIN -> if (b.size != 33) null else GroupPacket.Join(uuidString(b, 1), uuidString(b, 17))
            KIND_INVITE -> {
                if (b[1].toInt() != INVITE_VERSION) return null
                var o = 2
                val groupId = uuidString(b, o); o += 16
                val epoch = b[o++].toInt() and 0xFF
                val key = b.copyOfRange(o, o + KEY_SIZE); o += KEY_SIZE
                val your = uuidString(b, o); o += 16
                val creator = uuidString(b, o); o += 16
                val nameLen = b[o++].toInt() and 0xFF
                val name = String(b, o, nameLen, Charsets.UTF_8); o += nameLen
                val n = b[o++].toInt() and 0xFF
                if (n > MAX_MEMBERS) return null
                val roster = ArrayList<RosterEntry>(n)
                repeat(n) {
                    val id = uuidString(b, o); o += 16
                    val l = b[o++].toInt() and 0xFF
                    roster += RosterEntry(id, String(b, o, l, Charsets.UTF_8)); o += l
                }
                if (o != b.size) return null
                GroupPacket.Invite(GroupInvite(groupId, name, epoch, key, your, creator, roster))
            }
            else -> null
        }
    }

    /** Обрезка UTF-8 до [max] байт по границе символа. */
    fun cut(s: String, max: Int): ByteArray {
        val bytes = s.toByteArray(Charsets.UTF_8)
        if (bytes.size <= max) return bytes
        var end = max
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return bytes.copyOfRange(0, end)
    }

    fun uuidBytes(id: String): ByteArray {
        val u = UUID.fromString(id)
        val out = ByteArray(16)
        for (i in 0 until 8) { out[i] = (u.mostSignificantBits ushr (56 - 8 * i)).toByte(); out[8 + i] = (u.leastSignificantBits ushr (56 - 8 * i)).toByte() }
        return out
    }

    fun uuidString(b: ByteArray, offset: Int): String {
        var msb = 0L; var lsb = 0L
        for (i in 0 until 8) { msb = (msb shl 8) or (b[offset + i].toLong() and 0xFF); lsb = (lsb shl 8) or (b[offset + 8 + i].toLong() and 0xFF) }
        return UUID(msb, lsb).toString()
    }
}
