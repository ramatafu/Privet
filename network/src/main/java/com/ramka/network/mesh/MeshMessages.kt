package com.ramka.network.mesh

/** Номера портов Meshtastic (`portnums.proto`, v2.7.26), которые нужны клиенту. */
object MeshPort {
    const val TEXT_MESSAGE_APP = 1
    const val NODEINFO_APP = 4
    const val ROUTING_APP = 5

    /** Порт для приложений вне реестра (≥ 256). Privet использует его: прошивка не трогает и не пытается сжимать такие данные. */
    const val PRIVATE_APP = 256
}

/** Максимум байт в `Data.payload` (`DATA_PAYLOAD_LEN` в `mesh.proto`, v2.7.26). */
const val MESH_DATA_PAYLOAD_LEN = 233

/** Широковещательный адрес. */
const val MESH_BROADCAST_NUM: Int = -1 // 0xFFFFFFFF

/** Пользовательские данные ноды (`User`). */
class MeshUser(val id: String?, val longName: String?, val shortName: String?, val hwModel: Int, val publicKey: ByteArray?)

/** Принятое из эфира сообщение с расшифрованным Data (`MeshPacket.decoded`). [from]/[to] — номера нод (32 бита без знака, хранятся в Int). */
class MeshPacketIn(
    val from: Int,
    val to: Int,
    val id: Int,
    val portnum: Int,
    val payload: ByteArray,
    val rxSnr: Float,
    val rxRssi: Int
)

/** То, что клиент понимает во входящем `FromRadio`. Всё остальное (конфиги, каналы, метаданные, ...) — [Other] и пропускается. */
internal sealed class FromRadioMsg {
    class MyInfo(val myNodeNum: Int) : FromRadioMsg()
    class NodeInfo(val num: Int, val user: MeshUser?, val lastHeardSec: Long, val snr: Float) : FromRadioMsg()
    class Packet(val packet: MeshPacketIn) : FromRadioMsg()
    class ConfigComplete(val id: Int) : FromRadioMsg()
    class QueueStatus(val res: Int, val free: Int, val maxlen: Int, val meshPacketId: Int) : FromRadioMsg()
    object Rebooted : FromRadioMsg()
    object Other : FromRadioMsg()
}

/**
 * Кодек подмножества протокола Meshtastic. Номера полей — из `network/proto/meshtastic/mesh.proto` (v2.7.26); тесты сверяют
 * кодек с байтами, которые выдаёт официальный protoc (см. tools/meshtastic/gen_test_vectors.py).
 */
internal object MeshCodec {

    // ---- ToRadio ----

    /** `ToRadio { want_config_id = [id] }` — запрос выгрузки конфигурации; в ответ нода шлёт поток FromRadio и завершает его `config_complete_id = id`. */
    fun encodeWantConfig(id: Int): ByteArray = ProtoWriter().apply { varint(3, id.toLong() and 0xFFFFFFFFL) }.toByteArray()

    /** `ToRadio { heartbeat { nonce } }` — «телефон жив» (иначе нода может закрыть соединение). */
    fun encodeHeartbeat(nonce: Int = 0): ByteArray {
        val hb = ProtoWriter().apply { varint(1, nonce.toLong() and 0xFFFFFFFFL) }.toByteArray()
        return ProtoWriter().apply { message(7, hb) }.toByteArray()
    }

    fun encodeDisconnect(): ByteArray = ProtoWriter().apply { bool(4, true) }.toByteArray()

    /** `ToRadio { packet = MeshPacket { to, channel, decoded = Data { portnum, payload }, id, hop_limit, want_ack } }`; `from` заполняет сама нода. */
    fun encodePacket(to: Int, id: Int, portnum: Int, payload: ByteArray, wantAck: Boolean, hopLimit: Int, channel: Int): ByteArray {
        val data = ProtoWriter().apply {
            varint(1, portnum.toLong())
            bytes(2, payload)
        }.toByteArray()
        val packet = ProtoWriter().apply {
            fixed32(2, to)
            varint(3, channel.toLong())
            message(4, data)
            fixed32(6, id)
            varint(9, hopLimit.toLong())
            bool(10, wantAck)
        }.toByteArray()
        return ProtoWriter().apply { message(1, packet) }.toByteArray()
    }

    // ---- FromRadio ----

    /** null — сообщение повреждено. Незнакомые поля и варианты пропускаются. */
    fun decodeFromRadio(bytes: ByteArray): FromRadioMsg? = try {
        decodeFromRadioOrThrow(bytes)
    } catch (e: ProtoException) {
        null
    }

    private fun decodeFromRadioOrThrow(bytes: ByteArray): FromRadioMsg {
        val r = ProtoReader(bytes)
        var result: FromRadioMsg = FromRadioMsg.Other
        while (r.hasMore()) {
            val tag = r.readTag()
            val wire = tag and 7
            when (tag ushr 3) {
                2 -> if (wire == 2) decodePacket(r.readMessage())?.let { result = FromRadioMsg.Packet(it) } else r.skip(wire)
                3 -> if (wire == 2) result = FromRadioMsg.MyInfo(decodeMyInfo(r.readMessage())) else r.skip(wire)
                4 -> if (wire == 2) result = decodeNodeInfo(r.readMessage()) else r.skip(wire)
                7 -> if (wire == 0) result = FromRadioMsg.ConfigComplete(r.readVarint().toInt()) else r.skip(wire)
                8 -> if (wire == 0) { r.readVarint(); result = FromRadioMsg.Rebooted } else r.skip(wire)
                11 -> if (wire == 2) result = decodeQueueStatus(r.readMessage()) else r.skip(wire)
                else -> r.skip(wire)
            }
        }
        return result
    }

    /** null — пакет без `decoded` (зашифрованный чужим ключом канала или пустой): клиенту он не интересен. */
    private fun decodePacket(r: ProtoReader): MeshPacketIn? {
        var from = 0; var to = 0; var id = 0
        var rxSnr = 0f; var rxRssi = 0
        var portnum = 0; var payload = ByteArray(0); var decoded = false
        while (r.hasMore()) {
            val tag = r.readTag()
            val wire = tag and 7
            when (tag ushr 3) {
                1 -> if (wire == 5) from = r.readFixed32() else r.skip(wire)
                2 -> if (wire == 5) to = r.readFixed32() else r.skip(wire)
                4 -> if (wire == 2) {
                    decoded = true
                    val d = r.readMessage()
                    while (d.hasMore()) {
                        val dt = d.readTag()
                        val dw = dt and 7
                        when (dt ushr 3) {
                            1 -> if (dw == 0) portnum = d.readVarint().toInt() else d.skip(dw)
                            2 -> if (dw == 2) payload = d.readBytes() else d.skip(dw)
                            else -> d.skip(dw)
                        }
                    }
                } else r.skip(wire)
                6 -> if (wire == 5) id = r.readFixed32() else r.skip(wire)
                8 -> if (wire == 5) rxSnr = Float.fromBits(r.readFixed32()) else r.skip(wire)
                12 -> if (wire == 0) rxRssi = r.readVarint().toInt() else r.skip(wire)
                else -> r.skip(wire)
            }
        }
        return if (decoded) MeshPacketIn(from, to, id, portnum, payload, rxSnr, rxRssi) else null
    }

    private fun decodeMyInfo(r: ProtoReader): Int {
        var num = 0
        while (r.hasMore()) {
            val tag = r.readTag()
            val wire = tag and 7
            if ((tag ushr 3) == 1 && wire == 0) num = r.readVarint().toInt() else r.skip(wire)
        }
        return num
    }

    private fun decodeNodeInfo(r: ProtoReader): FromRadioMsg.NodeInfo {
        var num = 0; var user: MeshUser? = null; var lastHeard = 0L; var snr = 0f
        while (r.hasMore()) {
            val tag = r.readTag()
            val wire = tag and 7
            when (tag ushr 3) {
                1 -> if (wire == 0) num = r.readVarint().toInt() else r.skip(wire)
                2 -> if (wire == 2) user = decodeUserOrThrow(r.readMessage()) else r.skip(wire)
                4 -> if (wire == 5) snr = Float.fromBits(r.readFixed32()) else r.skip(wire)
                5 -> if (wire == 5) lastHeard = r.readFixed32().toLong() and 0xFFFFFFFFL else r.skip(wire)
                else -> r.skip(wire)
            }
        }
        return FromRadioMsg.NodeInfo(num, user, lastHeard, snr)
    }

    private fun decodeQueueStatus(r: ProtoReader): FromRadioMsg.QueueStatus {
        var res = 0; var free = 0; var maxlen = 0; var id = 0
        while (r.hasMore()) {
            val tag = r.readTag()
            val wire = tag and 7
            when (tag ushr 3) {
                1 -> if (wire == 0) res = r.readVarint().toInt() else r.skip(wire)
                2 -> if (wire == 0) free = r.readVarint().toInt() else r.skip(wire)
                3 -> if (wire == 0) maxlen = r.readVarint().toInt() else r.skip(wire)
                4 -> if (wire == 0) id = r.readVarint().toInt() else r.skip(wire) // uint32 (varint), в отличие от MeshPacket.id (fixed32)
                else -> r.skip(wire)
            }
        }
        return FromRadioMsg.QueueStatus(res, free, maxlen, id)
    }

    /** `User` из payload пакета NODEINFO_APP. null — повреждён. */
    fun decodeUser(bytes: ByteArray): MeshUser? = try {
        decodeUserOrThrow(ProtoReader(bytes))
    } catch (e: ProtoException) {
        null
    }

    private fun decodeUserOrThrow(r: ProtoReader): MeshUser {
        var id: String? = null; var longName: String? = null; var shortName: String? = null
        var hw = 0; var key: ByteArray? = null
        while (r.hasMore()) {
            val tag = r.readTag()
            val wire = tag and 7
            when (tag ushr 3) {
                1 -> if (wire == 2) id = r.readString() else r.skip(wire)
                2 -> if (wire == 2) longName = r.readString() else r.skip(wire)
                3 -> if (wire == 2) shortName = r.readString() else r.skip(wire)
                5 -> if (wire == 0) hw = r.readVarint().toInt() else r.skip(wire)
                8 -> if (wire == 2) key = r.readBytes() else r.skip(wire)
                else -> r.skip(wire)
            }
        }
        return MeshUser(id, longName, shortName, hw, key)
    }
}
