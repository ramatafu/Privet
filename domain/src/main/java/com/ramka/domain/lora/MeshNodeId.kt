package com.ramka.domain.lora

/** Идентификатор ноды Meshtastic: 32-битное число, в тексте `!` и 8 hex-цифр в нижнем регистре (например `!a1b2c3d4`). */
object MeshNodeId {
    private val FORMAT = Regex("^![0-9a-f]{8}$")

    fun isValid(text: String): Boolean = FORMAT.matches(text)

    fun parse(text: String): Int? = if (isValid(text)) text.substring(1).toLong(16).toInt() else null

    fun format(id: Int): String = "!" + "%08x".format(id)

    /** Приводит ввод пользователя (`!A1B2C3D4`, пробелы) к каноническому виду; null — не идентификатор. */
    fun normalize(text: String): String? = text.trim().lowercase().takeIf { isValid(it) }
}
