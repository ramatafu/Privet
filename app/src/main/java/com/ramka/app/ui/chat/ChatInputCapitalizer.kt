package com.ramka.app.ui.chat

/**
 * Автокапитализация в поле ввода (L7): первая буква сообщения и буква после «. », «! », «? » (и после перевода строки) становится заглавной;
 * ссылки и адреса почты не трогаются. Правила своими руками, а не `KeyboardCapitalization.Sentences`: клавиатура не умеет исключений для
 * `http`/`@`, а текст вроде «Https://…» и «Ivan@…» портит ссылку или адрес.
 *
 * Применяется только к набору по одному символу ([apply] вызывается на каждое изменение текста): вставка, удаление, автозамена клавиатуры
 * и любые правки длиной не в один символ остаются как есть. Длина текста не меняется, поэтому курсор не сдвигается.
 * Чистая функция без Compose — проверяется тестами.
 */
object ChatInputCapitalizer {

    /** [previous] — текст до правки, [current] — после; возвращает текст, который нужно показать. */
    fun apply(previous: String, current: String): String {
        // Только набор ровно одного символа (в любом месте строки).
        if (current.length != previous.length + 1) return current
        val p = firstDifference(previous, current)
        if (current.removeRange(p, p + 1) != previous) return current

        var result = current
        val typed = current[p]
        if (typed.isLowerCase() && startsSentence(current, p)) {
            val upper = typed.uppercase()
            if (upper.length == 1) result = result.replaceRange(p, p + 1, upper) // «ß» → «SS» длину меняет: такое не трогаем
        }
        return lowercaseLinkOrEmailStart(result, p)
    }

    /** Первое расхождение; если [previous] — префикс [current], то его длина. */
    private fun firstDifference(previous: String, current: String): Int {
        var i = 0
        while (i < previous.length && previous[i] == current[i]) i++
        return i
    }

    /** Буква на позиции [index] начинает предложение: начало текста, новая строка или «.!?…» + пробел(ы) перед ней. */
    internal fun startsSentence(text: String, index: Int): Boolean {
        if (index == 0) return true
        var i = index - 1
        if (!text[i].isWhitespace()) return false // середина слова («3.5», «e.g», «т.е.»): не начало
        while (i >= 0 && text[i].isWhitespace()) {
            if (text[i] == '\n') return true
            i--
        }
        if (i < 0) return true // перед буквой только пробелы
        while (i >= 0 && text[i] in CLOSING) i-- // закрывающие кавычки и скобки после знака конца
        return i >= 0 && text[i] in SENTENCE_END
    }

    /**
     * Если слово, в котором набран символ, стало ссылкой (`http://`, `https://`, `www.`), упоминанием (`@…`) или адресом почты (есть `@`),
     * а его первая буква заглавная — делаем её строчной. Так «H» в начале сообщения, поставленная до того, как стало видно «http://…», откатывается.
     */
    private fun lowercaseLinkOrEmailStart(text: String, typedIndex: Int): String {
        // Пробел разделяет слова: «слово» вокруг него охватило бы два соседних и ошибочно сочло бы одно из них ссылкой.
        if (text[typedIndex].isWhitespace()) return text
        var start = typedIndex
        while (start > 0 && !text[start - 1].isWhitespace()) start--
        var end = typedIndex + 1
        while (end < text.length && !text[end].isWhitespace()) end++
        val word = text.substring(start, end)
        if (!word[0].isUpperCase()) return text
        val lower = word.lowercase()
        val linkLike = lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.") || word.contains('@')
        if (!linkLike) return text
        val first = word[0].lowercase()
        return if (first.length == 1) text.replaceRange(start, start + 1, first) else text
    }

    private const val SENTENCE_END = ".!?…"
    private const val CLOSING = "\"'»”’)]"
}
