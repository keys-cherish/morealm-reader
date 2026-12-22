package com.morealm.app.domain.webbook

import android.app.Application
import com.morealm.app.domain.db.CookieDao
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.Cookie
import com.morealm.app.domain.entity.SearchBook
import com.morealm.app.domain.entity.rule.ContentRule
import com.morealm.app.domain.entity.rule.TocRule
import com.morealm.app.domain.http.CookieStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class WebBookPipelineTest {
    @Test
    fun `search regex link keeps the book url instead of the search url`() = runBlocking {
        val base = "https://source.test"
        val source = BookSource(
            bookSourceUrl = base,
            searchUrl = "/search?name={{key}}",
            ruleSearch = com.morealm.app.domain.entity.rule.SearchRule(
                bookList = ".novelslist2 li[1:-1]",
                name = ".s2@a@text",
                author = ".s4@a@text",
                kind = "[class=s6 wid6]@text",
                lastChapter = ".s3@a@text",
                bookUrl = """##<a\s*href="([^"]+)"##${'$'}1###""",
                coverUrl = """##<img\s*src="([^"]+)"##${'$'}1###""",
            ),
        )
        val data = com.morealm.app.domain.analyzeRule.RuleData()
        val request = com.morealm.app.domain.analyzeRule.AnalyzeUrl(
            source.searchUrl!!, key = "测试", baseUrl = base, source = source, ruleData = data,
        )
        val books = BookList.analyzeBookList(
            source, data, request, "$base/search?name=测试",
            """<div class="novelslist2"><ul><li>表头</li><li><span class="s2"><a href="/book/1/">测试书</a></span><span class="s4"><a href="/author/1">作者</a></span></li></ul></div>""",
        )
        assertEquals(1, books.size)
        assertEquals("测试书", books.single().name)
        assertEquals("$base/book/1/", books.single().bookUrl)
    }

    @Before
    fun initCookieStore() {
        // AnalyzeUrl always consults CookieStore, even when a source opts out of
        // persistence. Keep the pipeline fixture independent of Room.
        CookieStore.init(MemoryCookieDao())
    }

    @Test
    fun `content pagination is ordered deduplicated and stops at next chapter`() = runBlocking {
        val hits = ConcurrentHashMap<String, Int>()
        withServer(hits) { base ->
            val source = textSource(
                base,
                ContentRule(
                    content = "@js:chapter.putVariable('chapterKey','chapter-value');book.putVariable('bookKey','book-value');java.getString('#content@text')",
                    title = "#title@text",
                    nextContentUrl = "a.next@href",
                    subContent = "#side@text",
                ),
            )
            val book = SearchBook(bookUrl = "$base/book", name = "测试")
            val chapter = BookChapter("$base/book#0", "$base/book", 0, "第一章", "$base/start")

            val content = WebBook.getContentAwait(
                source,
                "/start",
                "$base/chapter-next",
                book = book,
                chapter = chapter,
            )
            assertTrue(content.indexOf("zero") >= 0)
            assertTrue(content.indexOf("one") > content.indexOf("zero"))
            assertTrue(content.indexOf("two") > content.indexOf("one"))
            assertTrue(content.indexOf("side") > content.indexOf("two"))
            assertEquals(0, hits["/chapter-next"] ?: 0)
            // The same URL is present twice in the first page but fetched once.
            assertEquals(1, hits["/part1"] ?: 0)
            assertEquals("服务端章节标题", chapter.title)
            assertEquals("chapter-value", chapter.getVariable("chapterKey"))
            assertEquals("book-value", book.getVariable("bookKey"))
        }
    }

    @Test
    fun `redirect response url is the next parser base`() = runBlocking {
        val hits = ConcurrentHashMap<String, Int>()
        withServer(hits) { base ->
            val source = textSource(
                base,
                ContentRule(content = "#content@text", nextContentUrl = "a.next@href"),
            )
            val content = WebBook.getContentAwait(source, "/redirect-start")

            assertTrue(content.contains("zero"))
            assertTrue(content.contains("one"))
            assertTrue(content.contains("two"))
            assertEquals(1, hits["/nested/next-two"] ?: 0)
            assertEquals(0, hits["/next-two"] ?: 0)
        }
    }

    @Test
    fun `toc rule receives book and chapter contexts and persists chapter variables`() {
        val base = "https://source.test"
        val source = BookSource(
            bookSourceUrl = base,
            enabledCookieJar = false,
            ruleToc = TocRule(
                chapterList = ".chapter",
                chapterName = "@js:book.putVariable('tocBook','book-value');chapter.putVariable('tocKey','chapter-value');'第一章'",
                chapterUrl = "a@href",
            ),
        )
        val book = SearchBook(bookUrl = "$base/book", name = "测试")
        val chapters = runBlocking {
            BookChapterList.analyzeChapterList(
                source,
                "$base/book",
                "$base/toc",
                "$base/toc",
                "<div class='chapter'><a href='/read/1'>ignored</a></div>",
                book = book,
            )
        }

        assertEquals(1, chapters.size)
        assertEquals("第一章", chapters.single().title)
        assertTrue(chapters.single().variable.orEmpty().contains("chapter-value"))
        assertEquals("book-value", book.getVariable("tocBook"))
    }

    @Test
    fun `cancellation from a slow content request is not converted to empty content`() = runBlocking {
        val hits = ConcurrentHashMap<String, Int>()
        withServer(hits) { base ->
            val source = textSource(base, ContentRule(content = "#content@text"))
            var cancelled = false
            try {
                withTimeout(80) {
                    WebBook.getContentAwait(source, "/slow")
                }
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
        }
    }

    private fun textSource(base: String, content: ContentRule) = BookSource(
        bookSourceUrl = base,
        enabledCookieJar = false,
        ruleContent = content,
    )

    private suspend fun withServer(
        hits: MutableMap<String, Int>,
        block: suspend (String) -> Unit,
    ) {
        val server = LocalHttpServer(hits)
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.close()
        }
    }

    private class LocalHttpServer(
        private val hits: MutableMap<String, Int>,
    ) : AutoCloseable {
        val serverSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", 0))
        }
        val address: InetSocketAddress get() = serverSocket.localSocketAddress as InetSocketAddress
        private val executor: ExecutorService = Executors.newCachedThreadPool()
        @Volatile private var closed = false
        private val acceptThread = Thread {
            while (!closed) {
                try {
                    val client = serverSocket.accept()
                    executor.execute { handle(client) }
                } catch (_: IOException) {
                    if (closed) break
                }
            }
        }.apply {
            isDaemon = true
            name = "WebBookPipelineTest-accept"
        }

        init {
            acceptThread.start()
        }

        private fun handle(socket: Socket) {
            socket.use { client ->
                try {
                    val reader = BufferedReader(
                        InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1),
                    )
                    val requestLine = reader.readLine() ?: return
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    val target = requestLine.split(' ').getOrNull(1).orEmpty()
                    val path = URI(target).path.ifBlank { "/" }
                    hits.merge(path, 1, Int::plus)
                    val response = responseFor(path)
                    if (response.delayMs > 0) Thread.sleep(response.delayMs)
                    val body = response.body.toByteArray(StandardCharsets.UTF_8)
                    val headers = buildString {
                        append("HTTP/1.1 ${response.status} ${response.reason}\r\n")
                        append("Content-Type: text/html; charset=utf-8\r\n")
                        response.location?.let { append("Location: $it\r\n") }
                        append("Content-Length: ${body.size}\r\n")
                        append("Connection: close\r\n\r\n")
                    }.toByteArray(StandardCharsets.ISO_8859_1)
                    client.getOutputStream().use { output ->
                        output.write(headers)
                        output.write(body)
                        output.flush()
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: IOException) {
                    // The cancellation test intentionally closes the client request.
                }
            }
        }

        private fun responseFor(path: String): ResponseSpec = when (path) {
            "/start" -> ResponseSpec(
                body = """
                    <h1 id="title">服务端章节标题</h1>
                    <div id="content">zero</div><div id="side">side</div>
                    <a class="next" href="/part1">one</a>
                    <a class="next" href="/part1">one duplicate</a>
                    <a class="next" href="/part2">two</a>
                    <a class="next" href="/chapter-next">next chapter</a>
                """.trimIndent(),
            )
            "/part1" -> ResponseSpec(body = "<div id='content'>one</div>", delayMs = 120)
            "/part2" -> ResponseSpec(body = "<div id='content'>two</div>", delayMs = 10)
            "/chapter-next" -> ResponseSpec(body = "<div id='content'>must not load</div>")
            "/redirect-start" -> ResponseSpec(
                body = "<div id='content'>zero</div><a class='next' href='/redirect-one'>next</a>",
            )
            "/redirect-one" -> ResponseSpec(status = 302, reason = "Found", location = "/nested/page-one")
            "/nested/page-one" -> ResponseSpec(
                body = "<div id='content'>one</div><a class='next' href='next-two'>next</a>",
            )
            "/nested/next-two" -> ResponseSpec(body = "<div id='content'>two</div>")
            "/next-two" -> ResponseSpec(status = 404, reason = "Not Found")
            "/slow" -> ResponseSpec(body = "<div id='content'>late</div>", delayMs = 2_000)
            else -> ResponseSpec(status = 404, reason = "Not Found")
        }

        override fun close() {
            closed = true
            serverSocket.close()
            executor.shutdownNow()
        }

        private data class ResponseSpec(
            val status: Int = 200,
            val reason: String = "OK",
            val body: String = "",
            val location: String? = null,
            val delayMs: Long = 0,
        )
    }

    private class MemoryCookieDao : CookieDao {
        private val values = ConcurrentHashMap<String, Cookie>()

        override suspend fun insert(cookie: Cookie) {
            values[cookie.url] = cookie
        }

        override suspend fun get(url: String): Cookie? = values[url]

        override suspend fun delete(url: String) {
            values.remove(url)
        }

        override suspend fun deleteAll() {
            values.clear()
        }
    }
}
