package com.ramka.domain.lora

/**
 * Сборка фрагментов в потоке (LORA_PROTOCOL.md §5). Всё в памяти: неполные группы живут [timeoutMs] (10 минут по умолчанию) и
 * выбрасываются; частично собранный текст наружу не отдаётся. Память ограничена: не более [maxGroupsPerContact] неполных групп
 * на контакт (старейшая вытесняется) и 16 фрагментов в группе (предел формата).
 *
 * Дубликат фрагмента (ретрансляция Meshtastic) игнорируется — побеждает первый пришедший. Группа с другим [LoraDecoded.Fragment.total]
 * при уже начатой сборке считается конфликтной и отбрасывается. Завершённые группы помнятся [timeoutMs], чтобы запоздалые дубли
 * не начинали сборку заново.
 */
class LoraReassembler(
    private val clock: () -> Long,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val maxGroupsPerContact: Int = 4
) {

    /** Наблюдатель за сборкой: прогресс и потерянные группы (для журнала). Вызывается под блокировкой — не делать в нём ничего тяжёлого. */
    interface Listener {
        /** Получено [received] из [total] фрагментов группы; `received == total` — сообщение собрано. */
        fun onProgress(contactId: String, group: Int, received: Int, total: Int) {}

        /** Неполная группа выброшена (таймаут или вытеснение): сообщение не будет показано. */
        fun onDiscarded(contactId: String, group: Int, received: Int, total: Int) {}
    }

    /** Наблюдатель; ставится после создания (транспорт подключает журнал). */
    @Volatile var listener: Listener? = null

    private class Partial(val contactId: String, val group: Int, val total: Int, val startedAtMs: Long) {
        val parts = arrayOfNulls<ByteArray>(total)
        var received = 0
    }

    private val partials = LinkedHashMap<String, Partial>()
    private val completed = LinkedHashMap<String, Long>()

    /** @return полный поток (`messageId 16 ‖ текст`), когда пришли все фрагменты группы; иначе null. */
    @Synchronized
    fun offer(contactId: String, fragment: LoraDecoded.Fragment): ByteArray? {
        val now = clock()
        prune(now)
        val key = "$contactId/${fragment.group}"
        if (completed.containsKey(key)) return null

        var partial = partials[key]
        if (partial == null) {
            evictOldestFor(contactId)
            partial = Partial(contactId, fragment.group, fragment.total, now)
            partials[key] = partial
        } else if (partial.total != fragment.total) {
            return null
        }
        if (partial.parts[fragment.index] != null) return null
        partial.parts[fragment.index] = fragment.chunk
        partial.received++
        listener?.onProgress(contactId, fragment.group, partial.received, partial.total)
        if (partial.received < partial.total) return null

        partials.remove(key)
        completed[key] = now
        var size = 0
        for (p in partial.parts) size += p!!.size
        val out = ByteArray(size)
        var pos = 0
        for (p in partial.parts) { System.arraycopy(p!!, 0, out, pos, p.size); pos += p.size }
        return out
    }

    /** Сколько неполных групп сейчас в памяти (для тестов и диагностики). */
    @Synchronized
    fun pendingGroups(): Int = partials.size

    @Synchronized
    fun clear() {
        partials.clear(); completed.clear()
    }

    /** Выбрасывает просроченные группы (и сообщает о них). Вызывается при каждом [offer], а также отдельно — чтобы потеря была видна вовремя. */
    @Synchronized
    fun sweep() = prune(clock())

    private fun prune(now: Long) {
        val it = partials.entries.iterator()
        while (it.hasNext()) {
            val p = it.next().value
            if (now - p.startedAtMs > timeoutMs) {
                it.remove()
                listener?.onDiscarded(p.contactId, p.group, p.received, p.total)
            }
        }
        completed.entries.removeAll { now - it.value > timeoutMs }
    }

    private fun evictOldestFor(contactId: String) {
        val mine = partials.keys.filter { it.startsWith("$contactId/") }
        if (mine.size >= maxGroupsPerContact) partials.remove(mine.first())?.let { listener?.onDiscarded(it.contactId, it.group, it.received, it.total) }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 10 * 60 * 1000L
    }
}
