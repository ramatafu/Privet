package com.ramka.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatInputCapitalizerTest {

    /** Набирает [text] по одному символу, как с клавиатуры, и возвращает то, что останется в поле. */
    private fun type(text: String): String {
        var shown = ""
        for (c in text) shown = ChatInputCapitalizer.apply(shown, shown + c)
        return shown
    }

    @Test fun `first letter of the message becomes capital`() = assertEquals("Привет", type("привет"))

    @Test fun `letter after a period and space becomes capital`() = assertEquals("Да. Нет", type("да. нет"))

    @Test fun `letter after exclamation and question marks becomes capital`() {
        assertEquals("Что? Ничего! Совсем", type("что? ничего! совсем"))
    }

    @Test fun `letter after a new line becomes capital`() = assertEquals("Раз\nДва", type("раз\nдва"))

    @Test fun `letter after an ellipsis becomes capital`() = assertEquals("Ну… Ладно", type("ну… ладно"))

    @Test fun `quotes and brackets after the end mark are skipped`() {
        assertEquals("Он сказал «стоп». Мы встали", type("он сказал «стоп». мы встали"))
        assertEquals("Он сказал: \"да.\" И ушёл", type("он сказал: \"да.\" и ушёл"))
    }

    @Test fun `middle of a word and decimals are left alone`() {
        assertEquals("Версия 3.5 готова", type("версия 3.5 готова"))
        assertEquals("Т.е.", type("т.е.")) // буква сразу после точки без пробела — не начало предложения
    }

    @Test fun `digits and already capital letters stay the same`() {
        assertEquals("Hello", type("Hello"))
        assertEquals("123 abc", type("123 abc"))
    }

    @Test fun `a link at the start is not capitalised`() {
        assertEquals("http://example.com", type("http://example.com"))
        assertEquals("https://example.com/a", type("https://example.com/a"))
        assertEquals("www.example.com", type("www.example.com"))
    }

    @Test fun `a link after a sentence end is not capitalised`() {
        assertEquals("Смотри. http://example.com", type("смотри. http://example.com"))
    }

    @Test fun `mention and email are not capitalised`() {
        assertEquals("@ivan", type("@ivan"))
        assertEquals("ivan@example.com", type("ivan@example.com"))
    }

    @Test fun `a word starting with http letters stays capital until it turns into a link`() {
        assertEquals("Http", type("http"))
        assertEquals("http://", type("http://"))
    }

    @Test fun `paste, deletion and multi character changes are untouched`() {
        assertEquals("вставка целиком", ChatInputCapitalizer.apply("", "вставка целиком"))
        assertEquals("Привет", ChatInputCapitalizer.apply("Приветы", "Привет"))
        assertEquals("аб", ChatInputCapitalizer.apply("а", "аб")) // середина слова
    }

    @Test fun `typing in the middle of the text capitalises after a sentence end`() {
        assertEquals("Привет. Мир", ChatInputCapitalizer.apply("Привет. ир", "Привет. мир"))
    }

    @Test fun `a space typed inside the text does not turn the neighbour word into a link`() {
        assertEquals("Hello x@y.com", ChatInputCapitalizer.apply("Hellox@y.com", "Hello x@y.com"))
    }

    @Test fun `length never changes so the cursor stays put`() {
        val typed = ChatInputCapitalizer.apply("а. ", "а. б")
        assertEquals("а. Б", typed)
        assertEquals(4, typed.length)
    }
}
