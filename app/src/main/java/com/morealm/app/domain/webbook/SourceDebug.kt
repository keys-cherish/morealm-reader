package com.morealm.app.domain.webbook

import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.SearchBook
import com.morealm.app.domain.http.StrResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Diagnostics are a projection of real source operations, never a second parser. */
object SourceDebug {
    data class DebugStep(
        val name: String,
        val url: String = "",
        val rawResponse: String = "",
        val parsedResult: String = "",
        val success: Boolean = true,
        val error: String? = null,
        val timeMs: Long = 0,
    )

    private data class Stage<T>(val step: DebugStep, val value: T? = null)

    suspend fun debug(
        source: BookSource,
        keyword: String,
        onStep: (DebugStep) -> Unit = {},
    ): List<DebugStep> = debug(source, keyword, DefaultSourceWorkflow, onStep)

    internal suspend fun debug(
        source: BookSource,
        keyword: String,
        workflow: SourceWorkflow,
        onStep: (DebugStep) -> Unit = {},
    ): List<DebugStep> = withContext(Dispatchers.IO) {
        val steps = mutableListOf<DebugStep>()
        val executionContext = coroutineContext
        fun publish(step: DebugStep) {
            executionContext.ensureActive()
            steps += step
            onStep(step)
        }

        val search = search(source, keyword, workflow)
        publish(search.step)
        val first = search.value?.firstOrNull() ?: return@withContext steps
        val info = info(source, first, workflow)
        publish(info.step)
        val book = info.value ?: return@withContext steps
        val toc = toc(source, book, workflow)
        publish(toc.step)
        val chapter = toc.value?.firstReadableChapter(book.bookUrl) ?: return@withContext steps
        publish(content(source, book, chapter, workflow).step)
        steps
    }

    suspend fun debugSearch(source: BookSource, keyword: String): DebugStep =
        search(source, keyword, DefaultSourceWorkflow).step

    suspend fun debugBookInfo(source: BookSource, bookUrl: String): DebugStep =
        info(source, SearchBook(bookUrl = bookUrl, origin = source.bookSourceUrl), DefaultSourceWorkflow).step

    suspend fun debugToc(source: BookSource, bookUrl: String, tocUrl: String): DebugStep =
        toc(source, SearchBook(bookUrl = bookUrl, tocUrl = tocUrl, origin = source.bookSourceUrl), DefaultSourceWorkflow).step

    suspend fun debugContent(source: BookSource, chapterUrl: String): DebugStep =
        content(
            source,
            SearchBook(bookUrl = chapterUrl, origin = source.bookSourceUrl),
            com.morealm.app.domain.entity.BookChapter(
                id = chapterUrl,
                bookId = chapterUrl,
                index = 0,
                title = "",
                url = chapterUrl,
            ),
            DefaultSourceWorkflow,
        ).step

    private suspend fun search(source: BookSource, keyword: String, workflow: SourceWorkflow): Stage<List<SearchBook>> {
        var response: StrResponse? = null
        val result = stage("搜索", source.searchUrl.orEmpty(), { books: List<SearchBook> ->
            books.joinToString("\n") { "《${it.name}》 ${it.author} | ${it.bookUrl}" }
        }) {
            workflow.search(source, keyword) { response = it }.also { books ->
                check(books.isNotEmpty()) { "搜索无结果" }
                check(books.first().bookUrl.isNotBlank()) { "搜索结果中未找到书籍URL" }
            }
        }
        return result.copy(step = result.step.copy(
            url = response?.url ?: result.step.url,
            rawResponse = response?.body.orEmpty().take(2000),
        ))
    }

    private suspend fun info(source: BookSource, book: SearchBook, workflow: SourceWorkflow): Stage<SearchBook> {
        var response: StrResponse? = null
        val result = stage("详情", book.bookUrl, { value: SearchBook ->
            buildString {
                appendLine("书名: ${value.name}")
                appendLine("作者: ${value.author}")
                appendLine("简介: ${value.intro?.take(100)}")
                appendLine("封面: ${value.coverUrl}")
                appendLine("目录URL: ${value.tocUrl}")
            }
        }) { workflow.info(source, book) { response = it } }
        return result.copy(step = result.step.copy(
            url = response?.url ?: result.step.url,
            rawResponse = response?.body.orEmpty().take(2000),
        ))
    }

    private suspend fun toc(source: BookSource, book: SearchBook, workflow: SourceWorkflow): Stage<List<ChapterResult>> {
        var response: StrResponse? = null
        val result = stage("目录", book.tocUrl.ifBlank { book.bookUrl }, { chapters: List<ChapterResult> ->
            buildString {
                appendLine("共 ${chapters.size} 章")
                chapters.take(10).forEachIndexed { i, chapter ->
                    appendLine("${i + 1}. ${chapter.title} | ${chapter.url}")
                }
                if (chapters.size > 10) appendLine("... (省略 ${chapters.size - 10} 章)")
            }
        }) {
            workflow.chapters(source, book) { response = it }.also {
                check(it.firstReadableChapter(book.bookUrl) != null) { "目录中没有可阅读章节" }
            }
        }
        return result.copy(step = result.step.copy(
            url = response?.url ?: result.step.url,
            rawResponse = response?.body.orEmpty().take(2000),
        ))
    }

    private suspend fun content(
        source: BookSource,
        book: SearchBook,
        chapter: com.morealm.app.domain.entity.BookChapter,
        workflow: SourceWorkflow,
    ): Stage<String> {
        var response: StrResponse? = null
        val result = stage("正文", chapter.url, { value: String -> value.take(1000) }) {
            workflow.content(source, book, chapter) { response = it }
                .also { check(it.isNotBlank()) { "正文为空" } }
        }
        return result.copy(step = result.step.copy(
            url = response?.url ?: result.step.url,
            rawResponse = response?.body.orEmpty().take(2000),
        ))
    }

    private suspend fun <T> stage(
        name: String,
        url: String,
        describe: (T) -> String,
        execute: suspend () -> T,
    ): Stage<T> {
        val start = System.nanoTime()
        return try {
            coroutineContext.ensureActive()
            val value = execute()
            coroutineContext.ensureActive()
            Stage(DebugStep(name, url, parsedResult = describe(value), timeMs = (System.nanoTime() - start) / 1_000_000), value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Stage(DebugStep(name, url, success = false, error = e.message?.take(200) ?: e.javaClass.simpleName,
                timeMs = (System.nanoTime() - start) / 1_000_000))
        }
    }
}
