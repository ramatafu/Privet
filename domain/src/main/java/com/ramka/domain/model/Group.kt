package com.ramka.domain.model

/**
 * Группа (архитектурный каркас, L4.5; криптография и транспорт группы — этап L8, см. LORA_PROTOCOL.md §«Группы (план L8)»).
 *
 * @param members localId контактов-участников (без самого пользователя)
 * @param groupKey групповой ключ XChaCha20; до L8 — пустой массив (заглушка), настоящий ключ создаётся и раздаётся в L8
 * @param keyEpoch эпоха ключа; растёт при каждом изменении состава (L8)
 */
class Group(
    val groupId: String,
    val name: String,
    val members: List<String>,
    val groupKey: ByteArray,
    val keyEpoch: Int,
    val createdAtEpochMillis: Long = 0L
) {
    override fun equals(other: Any?): Boolean =
        other is Group && groupId == other.groupId && name == other.name && members == other.members &&
            groupKey.contentEquals(other.groupKey) && keyEpoch == other.keyEpoch && createdAtEpochMillis == other.createdAtEpochMillis

    override fun hashCode(): Int = groupId.hashCode()
}
