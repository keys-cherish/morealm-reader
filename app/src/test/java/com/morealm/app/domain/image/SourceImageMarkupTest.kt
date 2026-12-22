package com.morealm.app.domain.image

import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceImageMarkupTest {

    @After
    fun clearContexts() {
        SourceImageMarkup.clearForTests()
    }

    @Test
    fun `same image URL from two chapters keeps source and chapter context separate`() {
        val sourceA = source("source-a", "A")
        val sourceB = source("source-b", "B")
        val bookA = book("book-a", "https://a.test/book")
        val bookB = book("book-b", "https://b.test/book")
        val chapterA = chapter("chapter-a", bookA, "A chapter")
        val chapterB = chapter("chapter-b", bookB, "B chapter")
        val html = "<p>same</p><img class=\"cover\" src=\"https://cdn.test/same.png\">"

        val boundA = SourceImageMarkup.bindNetworkImages(html, sourceA, bookA, chapterA)
        val boundB = SourceImageMarkup.bindNetworkImages(html, sourceB, bookB, chapterB)
        val tokenA = boundA.substringAfter("src=\"").substringBefore("\"")
        val tokenB = boundB.substringAfter("src=\"").substringBefore("\"")
        val resolvedA = SourceImageMarkup.resolve(tokenA)!!
        val resolvedB = SourceImageMarkup.resolve(tokenB)!!

        assertNotEquals(tokenA, tokenB)
        assertEquals(sourceA.bookSourceUrl, resolvedA.sourceIdentity)
        assertEquals(sourceB.bookSourceUrl, resolvedB.sourceIdentity)
        assertEquals(chapterA.id, resolvedA.chapter?.id)
        assertEquals(chapterB.id, resolvedB.chapter?.id)
        assertEquals("https://cdn.test/same.png", resolvedA.src)
        assertEquals("https://cdn.test/same.png", resolvedB.src)

        val multi = SourceImageMarkup.bindNetworkImages(
            "<img src=\"https://cdn.test/one.png\"><img src=\"https://cdn.test/two.png\">",
            sourceA,
            bookA,
            chapterA,
        )
        val multiTokens = Regex("src=\\\"([^\\\"]+)").findAll(multi).map { it.groupValues[1] }.toList()
        assertEquals(2, multiTokens.size)
        assertEquals(multiTokens[0].substringBefore('/'), multiTokens[1].substringBefore('/'))
    }

    @Test
    fun `plain local data and nonimage markup stay unchanged`() {
        val source = source("source", "source")
        val book = book("book", "https://source.test/book")
        val chapter = chapter("chapter", book, "chapter")
        val html = """
            <p>plain</p>
            <a href="https://example.test">link</a>
            <img src="file:///tmp/local.png">
            <img src="data:image/png;base64,AAAA">
            <img src="mobi-img://hash/1">
        """.trimIndent()

        assertEquals(html, SourceImageMarkup.bindNetworkImages(html, source, book, chapter))

        val lazyAndReal = "<img data-src=\"https://cdn.test/lazy.png\" src=\"https://cdn.test/real.png\">"
        val bound = SourceImageMarkup.bindNetworkImages(lazyAndReal, source, book, chapter)
        assertTrue(bound.contains("data-src=\"https://cdn.test/lazy.png\""))
        assertTrue(bound.contains(SourceImageMarkup.PREFIX))

        val unquoted = "<img data-src=\"https://cdn.test/lazy.png\" src=https://cdn.test/unquoted.png>"
        val unquotedBound = SourceImageMarkup.bindNetworkImages(unquoted, source, book, chapter)
        assertTrue(unquotedBound.contains("data-src=\"https://cdn.test/lazy.png\""))
        assertTrue(unquotedBound.contains(SourceImageMarkup.PREFIX))
    }

    @Test
    fun `html entities in src are decoded before tokenization`() {
        val source = source("source", "source")
        val book = book("book", "https://source.test/book")
        val chapter = chapter("chapter", book, "chapter")
        val html = "<img src=\"https://cdn.test/image.png?a=1&amp;b=2\"><img src='https://cdn.test/image.png?a=1&#38;b=2'>"

        val bound = SourceImageMarkup.bindNetworkImages(html, source, book, chapter)
        val tokens = Regex("(?:src=\\\"|src=')([^\\\"']+)").findAll(bound)
            .map { it.groupValues[1] }
            .toList()

        assertEquals(2, tokens.size)
        assertEquals("https://cdn.test/image.png?a=1&b=2", SourceImageMarkup.resolve(tokens[0])?.src)
        assertEquals("https://cdn.test/image.png?a=1&b=2", SourceImageMarkup.resolve(tokens[1])?.src)
    }

    @Test
    fun `snapshot is immutable after original source book and chapter mutate`() {
        val source = source("source", "old")
        val book = book("book", "https://source.test/old")
        val chapter = chapter("chapter", book, "old chapter")
        val html = "<img src=\"https://cdn.test/image.png\">"
        val token = SourceImageMarkup.bindNetworkImages(html, source, book, chapter)
            .substringAfter("src=\"").substringBefore("\"")

        source.header = "{\"X-Test\":\"new\"}"
        book.title = "new title"
        chapter.title = "new chapter"
        chapter.variable = "{\"changed\":\"true\"}"

        val resolved = SourceImageMarkup.resolve(token)!!
        assertEquals("old", resolved.source?.bookSourceName)
        assertEquals("{\"X-Test\":\"old\"}", resolved.source?.header)
        assertEquals("old title", resolved.book?.title)
        assertEquals("old chapter", resolved.chapter?.title)
        assertEquals("", resolved.chapter?.getVariable("changed"))

        val rebound = SourceImageMarkup.bindNetworkImages(html, source, book, chapter)
        val reboundToken = rebound.substringAfter("src=\"").substringBefore("\"")
        val reboundData = SourceImageMarkup.resolve(reboundToken)!!
        assertNotEquals(token, reboundToken)
        assertEquals("new title", reboundData.book?.title)
        assertEquals("new chapter", reboundData.chapter?.title)
        assertNotEquals(resolved.cacheKey(), reboundData.cacheKey())
    }

    @Test
    fun `registry is bounded and evicted marker is a safe miss`() {
        val source = source("source", "source")
        val book = book("book", "https://source.test/book")
        val firstChapter = chapter("chapter-0", book, "chapter 0")
        val firstToken = SourceImageMarkup.bindNetworkImages(
            "<img src=\"https://cdn.test/0.png\">",
            source,
            book,
            firstChapter,
        ).substringAfter("src=\"").substringBefore("\"")

        repeat(600) { index ->
            val current = chapter("chapter-$index", book, "chapter $index")
            SourceImageMarkup.bindNetworkImages(
                "<img src=\"https://cdn.test/$index.png\">",
                source,
                book,
                current,
            )
        }

        assertTrue(SourceImageMarkup.contextCountForTests() <= 512)
        assertNull(SourceImageMarkup.resolve(firstToken))
    }

    private fun source(id: String, name: String) = BookSource(
        bookSourceUrl = id,
        bookSourceName = name,
        header = "{\"X-Test\":\"old\"}",
    )

    private fun book(id: String, url: String) = Book(
        id = id,
        title = "old title",
        bookUrl = url,
    )

    private fun chapter(id: String, book: Book, title: String) = BookChapter(
        id = id,
        bookId = book.id,
        index = 0,
        title = title,
        url = "${book.bookUrl}/chapter",
    )
}
