package com.ramka.network.mesh

import java.io.ByteArrayOutputStream

/** Нарушен формат protobuf (обрыв, слишком длинный varint, выход длины за границы, неподдерживаемый wire type). */
internal class ProtoException(message: String) : Exception(message)

/**
 * Минимальный читатель protobuf wire-формата: varint (0), fixed64 (1), length-delimited (2), fixed32 (5).
 * Неизвестные поля пропускаются ([skip]) — так разбор переживает новые версии прошивки. Любая неконсистентность — [ProtoException].
 */
internal class ProtoReader(private val buf: ByteArray, start: Int = 0, private val end: Int = buf.size) {
    private var pos = start

    fun hasMore(): Boolean = pos < end

    /** Номер поля = `tag ushr 3`, wire type = `tag and 7`. */
    fun readTag(): Int {
        val v = readVarint()
        if (v == 0L || (v ushr 32) != 0L) throw ProtoException("некорректный тег")
        return v.toInt()
    }

    fun readVarint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            if (pos >= end) throw ProtoException("обрыв varint")
            val b = buf[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
            if (shift > 63) throw ProtoException("слишком длинный varint")
        }
    }

    fun readFixed32(): Int {
        if (end - pos < 4) throw ProtoException("обрыв fixed32")
        val v = (buf[pos].toInt() and 0xFF) or ((buf[pos + 1].toInt() and 0xFF) shl 8) or
            ((buf[pos + 2].toInt() and 0xFF) shl 16) or ((buf[pos + 3].toInt() and 0xFF) shl 24)
        pos += 4
        return v
    }

    fun readBytes(): ByteArray {
        val len = readLength()
        val out = buf.copyOfRange(pos, pos + len)
        pos += len
        return out
    }

    fun readString(): String = String(readBytes(), Charsets.UTF_8)

    /** Читатель по вложенному сообщению; позиция внешнего сдвигается за него. */
    fun readMessage(): ProtoReader {
        val len = readLength()
        val sub = ProtoReader(buf, pos, pos + len)
        pos += len
        return sub
    }

    fun skip(wireType: Int) {
        when (wireType) {
            0 -> readVarint()
            1 -> advance(8)
            2 -> advance(readLength())
            5 -> advance(4)
            else -> throw ProtoException("неподдерживаемый wire type $wireType")
        }
    }

    private fun readLength(): Int {
        val len = readVarint()
        if (len < 0 || len > end - pos) throw ProtoException("длина выходит за границы сообщения")
        return len.toInt()
    }

    private fun advance(n: Int) {
        if (n < 0 || n > end - pos) throw ProtoException("пропуск выходит за границы")
        pos += n
    }
}

/**
 * Минимальный писатель protobuf. Значения по умолчанию (0, false, пустые bytes) НЕ пишутся — как у официальных кодеров proto3;
 * поля пишутся вызывающим по возрастанию номера, чтобы вывод совпадал с каноническим.
 */
internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, value: Long) { if (value != 0L) { tag(field, 0); rawVarint(value) } }

    fun bool(field: Int, value: Boolean) { if (value) { tag(field, 0); rawVarint(1) } }

    fun fixed32(field: Int, value: Int) {
        if (value == 0) return
        tag(field, 5)
        for (i in 0 until 4) out.write((value ushr (8 * i)) and 0xFF)
    }

    fun bytes(field: Int, value: ByteArray) { if (value.isNotEmpty()) { tag(field, 2); rawVarint(value.size.toLong()); out.write(value) } }

    /** Вложенное сообщение пишется ВСЕГДА, даже пустое: присутствие поля oneof несёт смысл (например, `heartbeat`). */
    fun message(field: Int, value: ByteArray) { tag(field, 2); rawVarint(value.size.toLong()); out.write(value) }

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun tag(field: Int, wireType: Int) = rawVarint(((field shl 3) or wireType).toLong())

    private fun rawVarint(value: Long) {
        var v = value
        while ((v and 0x7F.inv().toLong()) != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }
}
