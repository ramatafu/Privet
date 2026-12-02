package com.ramka.domain.lora

/**
 * Фильтр дублей кадров в памяти: ретрансляции Meshtastic доставляют один и тот же кадр несколько раз. Ключ — nonce кадра
 * (24 случайных байта, уникальны для каждого шифрования). Хранит последние [capacity] ключей.
 *
 * Это только быстрый предфильтр. Настоящая идемпотентность — на уровне сообщений: `HandleIncomingTextUseCase` не создаёт вторую
 * запись с тем же `remoteMessageId` (хранится в БД и переживает перезапуск), а повторный ACK безвреден.
 */
class RecentFrameFilter(private val capacity: Int = 512) {
    private val seen = object : LinkedHashMap<String, Unit>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean = size > capacity
    }

    init { require(capacity > 0) }

    /** true — кадр встречен впервые (и запомнен); false — дубль. */
    @Synchronized
    fun markSeen(contactId: String, nonce: ByteArray): Boolean =
        seen.put(contactId + "/" + nonce.joinToString("") { "%02x".format(it) }, Unit) == null
}
