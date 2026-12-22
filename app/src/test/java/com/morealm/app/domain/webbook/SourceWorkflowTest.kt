package com.morealm.app.domain.webbook

import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.SearchBook
import com.morealm.app.domain.http.StrResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SourceWorkflowTest {
    private val source = BookSource(bookSourceUrl = "https://source.test", searchUrl = "/search")

    private open class Fixture : SourceWorkflow {
        val book = SearchBook(
            bookUrl = "https://source.test/book?a=x|y",
            name = "书名 | 分隔符\n第二行",
            variable = "{\"bookToken\":\"search-value\"}",
            infoHtml = "cached detail",
        )
        var contentChapter: BookChapter? = null
        override suspend fun search(source: BookSource, keyword: String, onResponse: (StrResponse) -> Unit): List<SearchBook> {
            onResponse(StrResponse("https://source.test/search-final", "raw search response"))
            return listOf(book)
        }
        override suspend fun info(source: BookSource, book: SearchBook, onResponse: (StrResponse) -> Unit): SearchBook {
            assertSame(this.book, book)
            assertEquals("cached detail", book.infoHtml)
            assertEquals("search-value", book.getVariable("bookToken"))
            book.putVariable("detailToken", "from-detail")
            book.tocUrl = "https://source.test/toc?value=a|b"
            onResponse(StrResponse(book.bookUrl, "raw detail response"))
            return book
        }
        override suspend fun chapters(
            source: BookSource,
            book: SearchBook,
            onResponse: (StrResponse) -> Unit,
        ): List<ChapterResult> {
            assertSame(this.book, book)
            assertEquals("from-detail", book.getVariable("detailToken"))
            onResponse(StrResponse("https://source.test/toc-final", "raw toc response"))
            return listOf(
                ChapterResult("卷一", "volume", isVolume = true),
                ChapterResult("第一章 | 标题", "https://source.test/chapter?key=a|b", variable = "{\"token\":\"chapter-value\"}"),
                ChapterResult("卷二", "volume-two", isVolume = true),
                ChapterResult("第二章", "https://source.test/chapter-two"),
            )
        }
        override suspend fun content(
            source: BookSource,
            book: SearchBook,
            chapter: BookChapter,
            onResponse: (StrResponse) -> Unit,
        ): String {
            assertSame(this.book, book)
            contentChapter = chapter
            onResponse(StrResponse(chapter.url, "raw content response"))
            return "正文"
        }
    }

    @Test fun `debug preserves typed book and chapter state instead of parsing display strings`() = runBlocking {
        val fixture = Fixture()
        val published = mutableListOf<SourceDebug.DebugStep>()
        val steps = SourceDebug.debug(source, "书", fixture, published::add)
        assertEquals(listOf("搜索", "详情", "目录", "正文"), steps.map { it.name })
        assertTrue(steps.all { it.success })
        assertEquals(steps, published)
        assertEquals("raw search response", steps[0].rawResponse)
        assertEquals("https://source.test/search-final", steps[0].url)
        assertEquals("raw detail response", steps[1].rawResponse)
        assertEquals("raw toc response", steps[2].rawResponse)
        assertEquals("raw content response", steps[3].rawResponse)
        val chapter = requireNotNull(fixture.contentChapter)
        assertEquals("https://source.test/chapter?key=a|b", chapter.url)
        assertEquals("https://source.test/chapter-two", chapter.nextUrl)
        assertEquals(1, chapter.index)
        assertEquals("{\"token\":\"chapter-value\"}", chapter.variable)
    }

    @Test fun `checker uses identical context and requires every stage to succeed`() = runBlocking {
        val fixture = Fixture()
        val success = CheckSource.check(source, fixture)
        assertTrue(success.isValid)
        assertEquals(4, success.score)
        assertEquals("https://source.test/chapter?key=a|b", fixture.contentChapter?.url)

        val failure = CheckSource.check(source, object : Fixture() {
            override suspend fun content(
                source: BookSource,
                book: SearchBook,
                chapter: BookChapter,
                onResponse: (StrResponse) -> Unit,
            ): String = ""
        })
        assertFalse(failure.isValid)
        assertEquals(3, failure.score)
        assertEquals("正文为空", failure.error)
    }

    @Test fun `empty search is a failed debug stage and does not fetch detail`() = runBlocking {
        val steps = SourceDebug.debug(source, "书", object : Fixture() {
            override suspend fun search(source: BookSource, keyword: String, onResponse: (StrResponse) -> Unit) = emptyList<SearchBook>()
        })
        assertEquals(1, steps.size)
        assertFalse(steps.single().success)
        assertEquals("搜索无结果", steps.single().error)
    }

    @Test fun `cancelling diagnostics never publishes a failure for an abandoned stage`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val steps = mutableListOf<SourceDebug.DebugStep>()
        val fixture = object : Fixture() {
            override suspend fun search(source: BookSource, keyword: String, onResponse: (StrResponse) -> Unit): List<SearchBook> {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val job = async { SourceDebug.debug(source, "书", fixture, steps::add) }
        entered.await()
        job.cancelAndJoin()
        assertTrue(steps.isEmpty())
    }

    @Test fun `explicit source cancellation is propagated by checker`() = runBlocking {
        val cancellation = CancellationException("cancel source")
        val fixture = object : Fixture() {
            override suspend fun chapters(
                source: BookSource,
                book: SearchBook,
                onResponse: (StrResponse) -> Unit,
            ): List<ChapterResult> = throw cancellation
        }
        try {
            CheckSource.check(source, fixture)
            fail("Expected cancellation")
        } catch (actual: CancellationException) {
            // Coroutine stack-trace recovery may copy CancellationException at
            // an async boundary; cancellation type and reason must survive.
            assertEquals(cancellation.message, actual.message)
        }
    }

    @Test fun `checker uses source supplied validation keyword`() = runBlocking {
        source.ruleSearch = com.morealm.app.domain.entity.rule.SearchRule(checkKeyWord = "限定关键词")
        var received: String? = null
        CheckSource.check(source, object : Fixture() {
            override suspend fun search(source: BookSource, keyword: String, onResponse: (StrResponse) -> Unit): List<SearchBook> {
                received = keyword
                return emptyList()
            }
        })
        assertEquals("限定关键词", received)
    }
}
