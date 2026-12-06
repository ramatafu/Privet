package com.ramka.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkParserTest {
    private fun urls(text: String) = LinkParser.find(text).map { it.url }

    @Test fun `plain http and https links are found`() {
        assertEquals(listOf("http://example.com"), urls("http://example.com"))
        assertEquals(listOf("https://example.com/path?q=1&b=2#frag"), urls("https://example.com/path?q=1&b=2#frag"))
    }

    @Test fun `scheme is case insensitive`() = assertEquals(listOf("HTTPS://Example.com"), urls("смотри HTTPS://Example.com"))

    @Test fun `text around the link is not part of it and positions are exact`() {
        val text = "Смотри http://example.com/a сегодня"
        val span = LinkParser.find(text).single()
        assertEquals("http://example.com/a", text.substring(span.start, span.end))
        assertEquals("http://example.com/a", span.url)
    }

    @Test fun `sentence punctuation at the end is excluded`() {
        assertEquals(listOf("http://example.com/a"), urls("Вот: http://example.com/a."))
        assertEquals(listOf("http://example.com/a"), urls("http://example.com/a, потом ещё"))
        assertEquals(listOf("http://example.com/a"), urls("Видел http://example.com/a?!"))
        assertEquals(listOf("http://example.com/a"), urls("«http://example.com/a»"))
    }

    @Test fun `a closing bracket that belongs to the sentence is excluded`() {
        assertEquals(listOf("https://example.com"), urls("(см. https://example.com)"))
    }

    @Test fun `balanced brackets inside the link are kept`() {
        assertEquals(listOf("https://ru.wikipedia.org/wiki/Foo_(bar)"), urls("https://ru.wikipedia.org/wiki/Foo_(bar)"))
        assertEquals(listOf("https://ru.wikipedia.org/wiki/Foo_(bar)"), urls("(https://ru.wikipedia.org/wiki/Foo_(bar))"))
    }

    @Test fun `several links in one message`() {
        assertEquals(
            listOf("http://a.example", "https://b.example/x"),
            urls("первая http://a.example и вторая https://b.example/x!")
        )
    }

    @Test fun `scheme without an address is not a link`() {
        assertTrue(urls("http://").isEmpty())
        assertTrue(urls("вот https:// и всё").isEmpty())
        assertTrue(urls("http://...").isEmpty())
    }

    @Test fun `other schemes and bare domains are not linkified`() {
        assertTrue(urls("ftp://example.com").isEmpty())
        assertTrue(urls("www.example.com и example.com").isEmpty())
        assertTrue(urls("javascript:alert(1)").isEmpty())
    }

    @Test fun `scheme inside another word is not a link`() {
        assertTrue(urls("nothttp://example.com").isEmpty())
    }

    @Test fun `text without links gives an empty list`() = assertTrue(LinkParser.find("Привет, как дела?").isEmpty())

    @Test fun `cyrillic and unicode paths are kept`() {
        assertEquals(listOf("https://пример.рф/страница"), urls("https://пример.рф/страница"))
    }
}
