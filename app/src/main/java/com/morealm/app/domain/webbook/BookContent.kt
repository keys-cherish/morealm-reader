package com.morealm.app.domain.webbook

import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.analyzeRule.AnalyzeRule
import com.morealm.app.domain.analyzeRule.AnalyzeRule.Companion.setChapter
import com.morealm.app.domain.analyzeRule.AnalyzeRule.Companion.setCoroutineContext
import com.morealm.app.domain.analyzeRule.AnalyzeRule.Companion.setNextChapterUrl
import com.morealm.app.domain.analyzeRule.AnalyzeUrl
import com.morealm.app.domain.analyzeRule.HtmlFormatter
import com.morealm.app.domain.analyzeRule.RuleDataInterface
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.rule.ContentRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.apache.commons.text.StringEscapeUtils
import org.jsoup.Jsoup
import java.net.URL
import java.util.Collections
import kotlin.coroutines.coroutineContext

/**
 * 获取正文内容
 *
 * 防御策略：
 * - 单页解析失败 → 返回空内容字符串，让其他页继续抓
 * - 翻页中某一页失败 → break 翻页循环，使用已抓到的内容
 * - 顶层任何未捕获异常 → 返回空字符串而非抛异常，UI 显示"加载失败"而非崩溃
 */
object BookContent {

    private const val TAG = "BookContent"

    /** 参照实现 AppPattern.useHtmlRegex parity — 标记希望保留原 HTML 不被净化的段。 */
    private val useHtmlRegex = Regex("<usehtml>.*?</usehtml>", RegexOption.DOT_MATCHES_ALL)

    suspend fun analyzeContent(
        bookSource: BookSource,
        baseUrl: String,
        redirectUrl: String,
        body: String?,
        nextChapterUrl: String? = null,
        book: RuleDataInterface? = null,
        chapter: BookChapter? = null,
    ): String {
        if (body.isNullOrBlank()) {
            AppLog.warn(TAG, "empty body for ${bookSource.bookSourceName}: $baseUrl")
            return ""
        }
        return try {
            doAnalyze(bookSource, baseUrl, redirectUrl, body, nextChapterUrl, book, chapter)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            AppLog.warn(
                TAG,
                "analyzeContent failed for ${bookSource.bookSourceName}@$baseUrl: ${e.message?.take(160)}"
            )
            ""
        }
    }

    private suspend fun doAnalyze(
        bookSource: BookSource,
        baseUrl: String,
        redirectUrl: String,
        body: String,
        nextChapterUrl: String?,
        book: RuleDataInterface?,
        chapter: BookChapter?,
    ): String {
        val contentList = arrayListOf<String>()
        val visitedPageUrls: MutableSet<String> =
            Collections.synchronizedSet(linkedSetOf(canonicalUrl(redirectUrl)))
        val contentRule = bookSource.getContentRule()
        val analyzeRule = AnalyzeRule(book, bookSource)
        analyzeRule.setContent(body, baseUrl)
        analyzeRule.setRedirectUrl(redirectUrl)
        analyzeRule.setCoroutineContext(coroutineContext)
        analyzeRule.setChapter(chapter)
        analyzeRule.setNextChapterUrl(nextChapterUrl)
        coroutineContext.ensureActive()

        val contentData = analyzeContentPage(
            baseUrl,
            redirectUrl,
            body,
            contentRule,
            bookSource,
            nextChapterUrl,
            book,
            chapter,
            includeNextUrl = true,
        )
        contentList.add(contentData.first)

        val initialNextUrls = contentData.second
            .filter { shouldVisitPage(it, redirectUrl, nextChapterUrl, visitedPageUrls) }
            .distinctBy(::canonicalUrl)
        if (initialNextUrls.size == 1) {
            var nextUrl = initialNextUrls.first()
            while (nextUrl.isNotEmpty()) {
                visitedPageUrls.add(canonicalUrl(nextUrl))
                coroutineContext.ensureActive()
                try {
                    val analyzeUrl = AnalyzeUrl(
                        mUrl = nextUrl,
                        baseUrl = nextUrl,
                        source = bookSource,
                        ruleData = book,
                        chapter = chapter,
                        nextChapterUrl = nextChapterUrl,
                        coroutineContext = coroutineContext,
                    )
                    val res = WebBook.fetchWithLoginCheck(
                        analyzeUrl = analyzeUrl,
                        bookSource = bookSource,
                        jsStr = contentRule.webJs,
                        sourceRegex = contentRule.sourceRegex,
                    )
                    val requestedCanonical = canonicalUrl(nextUrl)
                    val responseCanonical = canonicalUrl(res.url)
                    if (responseCanonical != requestedCanonical &&
                        !visitedPageUrls.add(responseCanonical)
                    ) {
                        break
                    }
                    val nextBody = res.body
                    if (nextBody.isNullOrBlank()) {
                        AppLog.warn(TAG, "next-content-page empty body: $nextUrl")
                        break
                    }
                    val nextData = analyzeContentPage(
                        res.url,
                        res.url,
                        nextBody,
                        contentRule,
                        bookSource,
                        nextChapterUrl,
                        book,
                        chapter,
                        includeNextUrl = true,
                    )
                    contentList.add(nextData.first)
                    nextUrl = nextData.second.firstOrNull()?.takeIf {
                        shouldVisitPage(it, res.url, nextChapterUrl, visitedPageUrls)
                    }.orEmpty()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    AppLog.warn(TAG, "next-content-page fetch failed: $nextUrl: ${e.message?.take(120)}")
                    break
                }
            }
        } else if (initialNextUrls.size > 1) {
            initialNextUrls.forEach { visitedPageUrls.add(canonicalUrl(it)) }
            contentList += fetchAdditionalPages(
                urls = initialNextUrls,
                contentRule = contentRule,
                bookSource = bookSource,
                nextChapterUrl = nextChapterUrl,
                book = book,
                chapter = chapter,
                visited = visitedPageUrls,
            )
        }

        // The legacy protocol has a secondary content rule. For a normal text source
        // retain the extracted value after the main page content. Audio/video sources
        // have their own metadata channels and must not be folded into reader text.
        contentRule.subContent?.takeIf { it.isNotBlank() }
            ?.let { subRule ->
                if (bookSource.bookSourceType == 0) {
                    val subAnalyze = AnalyzeRule(book, bookSource)
                    subAnalyze.setContent(body, baseUrl)
                    subAnalyze.setRedirectUrl(redirectUrl)
                    subAnalyze.setCoroutineContext(coroutineContext)
                    subAnalyze.setChapter(chapter)
                    runCatching {
                        subAnalyze.getString(subRule, unescape = false)
                    }.onFailure {
                        if (it is CancellationException) throw it
                        AppLog.warn(TAG, "subContent rule failed: ${it.message?.take(120)}")
                    }.getOrNull()?.takeIf { it.isNotBlank() }?.let(contentList::add)
                }
            }

        var contentStr = contentList.joinToString("\n")
        val replaceRegex = contentRule.replaceRegex
        if (!replaceRegex.isNullOrEmpty()) {
            contentStr = try {
                analyzeRule.getString(replaceRegex, contentStr)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AppLog.warn(TAG, "replaceRegex failed: ${e.message?.take(120)}")
                contentStr
            }
        }

        // Some sources expose the authoritative chapter title only in the
        // content page. Keep the mutable chapter object in sync so the reader
        // and chapter DAO can persist the same title after this call returns.
        contentRule.title?.takeIf { it.isNotBlank() }?.let { titleRule ->
            chapter?.let { currentChapter ->
                runCatching {
                    analyzeRule.getString(titleRule)
                }.onFailure {
                    if (it is CancellationException) throw it
                    AppLog.warn(TAG, "title rule failed: ${it.message?.take(120)}")
                }.getOrNull()?.takeIf { it.isNotBlank() }?.let { title ->
                    currentChapter.title = title
                }
            }
        }
        return contentStr
    }

    private suspend fun analyzeContentPage(
        baseUrl: String,
        redirectUrl: String,
        body: String,
        contentRule: ContentRule,
        bookSource: BookSource,
        nextChapterUrl: String?,
        book: RuleDataInterface?,
        chapter: BookChapter?,
        includeNextUrl: Boolean,
    ): Pair<String, List<String>> {
        return try {
            val analyzeRule = AnalyzeRule(book, bookSource)
            analyzeRule.setContent(body, baseUrl)
            analyzeRule.setCoroutineContext(coroutineContext)
            analyzeRule.setRedirectUrl(redirectUrl)
            analyzeRule.setChapter(chapter)
            analyzeRule.setNextChapterUrl(nextChapterUrl)

            val nextUrlList = arrayListOf<String>()
            var content = try {
                analyzeRule.getString(contentRule.content, unescape = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AppLog.warn(TAG, "content rule failed: ${e.message?.take(120)}")
                ""
            }
            if (content.isBlank()) {
                content = parseCommonHtmlContent(body, redirectUrl)
                if (content.isNotBlank()) {
                    AppLog.warn(
                        TAG,
                        "${bookSource.bookSourceName}: configured content rule returned empty; " +
                            "common HTML fallback matched",
                    )
                }
            }
            // 参照实现对齐: 先把 <usehtml> 段占位 → HtmlFormatter.formatKeepImg
            // (清 HTML 标签但保留 img 并 absolute src) → unescapeHtml4 → 还原占位。
            // 不走这条管道之前 jsoup outerHtml 的 <p>/<br>/<img> 标签会原样进阅读器，
            // 用户感知就是「本章内容为空」或乱码。
            if (content.isNotEmpty()) {
                val useHtmlMap = mutableMapOf<String, String>()
                content = useHtmlRegex.replace(content) { match ->
                    val placeholder = "{usehtml_${useHtmlMap.size}}"
                    useHtmlMap[placeholder] = match.value
                    placeholder
                }
                val redirectUrlObj = try { URL(redirectUrl) } catch (_: Exception) { null }
                content = HtmlFormatter.formatKeepImg(content, redirectUrlObj)
                if (content.indexOf('&') > -1) {
                    content = StringEscapeUtils.unescapeHtml4(content)
                }
                if (useHtmlMap.isNotEmpty()) {
                    useHtmlMap.forEach { (placeholder, original) ->
                        content = content.replace(placeholder, original)
                    }
                }
            }
            val nextUrlRule = contentRule.nextContentUrl
            if (includeNextUrl && !nextUrlRule.isNullOrEmpty()) {
                try {
                    analyzeRule.getStringList(nextUrlRule, isUrl = true)?.let {
                        nextUrlList.addAll(it)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    AppLog.warn(TAG, "nextContentUrl rule failed: ${e.message?.take(120)}")
                }
            }
            Pair(content, nextUrlList)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            AppLog.warn(TAG, "analyzeContentPage failed: ${e.message?.take(120)}")
            Pair("", emptyList())
        }
    }

    /** Fetch independent content pages with a small bounded fan-out, preserving URL order. */
    private suspend fun fetchAdditionalPages(
        urls: List<String>,
        contentRule: ContentRule,
        bookSource: BookSource,
        nextChapterUrl: String?,
        book: RuleDataInterface?,
        chapter: BookChapter?,
        visited: MutableSet<String>,
    ): List<String> {
        val semaphore = Semaphore(4)
        return coroutineScope {
            urls.map { url ->
                async {
                    semaphore.withPermit {
                        try {
                            val analyzeUrl = AnalyzeUrl(
                                mUrl = url,
                                baseUrl = url,
                                source = bookSource,
                                ruleData = book,
                                chapter = chapter,
                                nextChapterUrl = nextChapterUrl,
                                coroutineContext = coroutineContext,
                            )
                            val response = WebBook.fetchWithLoginCheck(
                                analyzeUrl = analyzeUrl,
                                bookSource = bookSource,
                                jsStr = contentRule.webJs,
                                sourceRegex = contentRule.sourceRegex,
                            )
                            val requestedCanonical = canonicalUrl(url)
                            val responseCanonical = canonicalUrl(response.url)
                            if (responseCanonical != requestedCanonical &&
                                !visited.add(responseCanonical)
                            ) {
                                ""
                            } else {
                            val body = response.body
                            if (body.isNullOrBlank()) {
                                AppLog.warn(TAG, "next-content-page empty body: $url")
                                ""
                            } else {
                                analyzeContentPage(
                                    response.url,
                                    response.url,
                                    body,
                                    contentRule,
                                    bookSource,
                                    nextChapterUrl,
                                    book,
                                    chapter,
                                    includeNextUrl = false,
                                ).first
                            }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            AppLog.warn(TAG, "next-content-page fetch failed: $url: ${e.message?.take(120)}")
                            ""
                        }
                    }
                }
            }.awaitAll().filter { it.isNotEmpty() }
        }
    }

    private fun canonicalUrl(url: String): String {
        val optionStart = url.indexOf(",{")
        return (if (optionStart >= 0) url.substring(0, optionStart) else url).trim()
    }

    private fun shouldVisitPage(
        candidate: String,
        baseUrl: String,
        nextChapterUrl: String?,
        visited: Set<String>,
    ): Boolean {
        if (candidate.isBlank()) return false
        val absolute = AnalyzeRule.getAbsoluteURL(baseUrl, candidate)
        val canonical = canonicalUrl(absolute)
        if (canonical.isBlank() || canonical in visited) return false
        if (!nextChapterUrl.isNullOrBlank()) {
            val nextChapter = canonicalUrl(AnalyzeRule.getAbsoluteURL(baseUrl, nextChapterUrl))
            if (canonical == nextChapter) return false
        }
        return true
    }

    /** 仅在书源正文规则拉空时探测常见正文容器，保留内部图片交给统一格式化管线处理。 */
    internal fun parseCommonHtmlContent(body: String, baseUrl: String): String {
        val document = Jsoup.parse(body, baseUrl)
        for (selector in COMMON_CONTENT_SELECTORS) {
            val element = document.selectFirst(selector) ?: continue
            element.select("script, style, noscript").remove()
            val html = element.html().trim()
            if (html.isNotEmpty()) return html
        }
        return ""
    }

    private val COMMON_CONTENT_SELECTORS = listOf(
        "#content",
        "#chaptercontent",
        "#chapter-content",
        ".read-content",
        ".chapter-content",
        ".content_read",
    )
}
