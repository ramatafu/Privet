package com.ramka.app.ui.chat

/** Ссылка в тексте: символы [start, end) и сама ссылка [url]. */
data class LinkSpan(val start: Int, val end: Int, val url: String)

/**
 * Поиск ссылок `http://` и `https://` в тексте сообщения (L7). Чистая логика — проверяется тестами.
 * Текст вокруг ссылки не меняется: знаки препинания в конце («посмотри http://a.b/c.», «(см. https://a.b)») в ссылку не входят,
 * а скобки внутри ссылки, если они парные (`…/Foo_(bar)`), остаются. Ссылки без схемы (`www.…`) не ищем: только явные.
 */
object LinkParser {
    private val URL = Regex("""(?i)\bhttps?://[^\s<>"]+""")
    private val SCHEME = Regex("""(?i)^https?://""")

    /** Знаки, которые в конце ссылки почти всегда относятся к предложению, а не к адресу. */
    private const val TRAILING = ".,;:!?…»”’'\""

    fun find(text: String): List<LinkSpan> {
        val result = ArrayList<LinkSpan>()
        for (m in URL.findAll(text)) {
            val start = m.range.first
            var end = m.range.last + 1
            while (end > start) {
                val c = text[end - 1]
                val unmatchedCloser = when (c) {
                    ')' -> count(text, start, end, '(') < count(text, start, end, ')')
                    ']' -> count(text, start, end, '[') < count(text, start, end, ']')
                    '}' -> count(text, start, end, '{') < count(text, start, end, '}')
                    else -> false
                }
                if (c in TRAILING || unmatchedCloser) end-- else break
            }
            val url = text.substring(start, end)
            val afterScheme = url.replace(SCHEME, "")
            if (afterScheme.none { it.isLetterOrDigit() }) continue // «http://» без адреса — не ссылка
            result += LinkSpan(start, end, url)
        }
        return result
    }

    private fun count(text: String, start: Int, end: Int, ch: Char): Int {
        var n = 0
        for (i in start until end) if (text[i] == ch) n++
        return n
    }
}
