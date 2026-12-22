package com.morealm.app.domain.webbook

import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.analyzeRule.AnalyzeRule
import com.morealm.app.domain.analyzeRule.AnalyzeRule.Companion.setChapter
import com.morealm.app.domain.analyzeRule.AnalyzeRule.Companion.setCoroutineContext
import com.morealm.app.domain.analyzeRule.AnalyzeUrl
import com.morealm.app.domain.analyzeRule.RuleDataInterface
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.rule.TocRule
import com.script.ScriptBindings
import com.script.rhino.RhinoScriptEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jsoup.Jsoup
import kotlin.coroutines.coroutineContext

/**
 * 章节信息
 */
data class ChapterResult(
    val title: String,
    val url: String,
    val isVolume: Boolean = false,
    val isVip: Boolean = false,
    val isPay: Boolean = false,
    val tag: String? = null,
    val variable: String? = null,
)

/**
 * 获取目录列表
 *
 * 防御策略：
 * - 单字段/单条目解析失败 → 跳过该字段/条目，不影响其他章节
 * - 翻页中某一页失败 → break 翻页循环，使用已抓到的章节
 * - 顶层任何未捕获异常 → 返回空列表，让 UI 显示"无章节"而非白屏
 */
object BookChapterList {

    private const val TAG = "BookChapterList"

    suspend fun analyzeChapterList(
        bookSource: BookSource,
        bookUrl: String,
        tocUrl: String,
        redirectUrl: String,
        body: String?,
        book: RuleDataInterface? = null,
    ): List<ChapterResult> {
        if (body.isNullOrBlank()) {
            AppLog.warn(TAG, "empty body for ${bookSource.bookSourceName}: $tocUrl")
            return emptyList()
        }
        return try {
            doAnalyze(bookSource, bookUrl, tocUrl, redirectUrl, body, book)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            AppLog.warn(
                TAG,
                "analyzeChapterList failed for ${bookSource.bookSourceName}@$tocUrl: ${e.message?.take(160)}"
            )
            emptyList()
        }
    }

    private suspend fun doAnalyze(
        bookSource: BookSource,
        bookUrl: String,
        tocUrl: String,
        redirectUrl: String,
        body: String,
        book: RuleDataInterface?,
    ): List<ChapterResult> {
        val chapterList = ArrayList<ChapterResult>()
        val tocRule = bookSource.getTocRule()
        val nextUrlList = arrayListOf(redirectUrl)
        var reverse = false
        var listRule = tocRule.chapterList ?: ""
        if (listRule.startsWith("-")) { reverse = true; listRule = listRule.substring(1) }
        if (listRule.startsWith("+")) { listRule = listRule.substring(1) }

        var chapterData = analyzeChapterPage(
            bookUrl, tocUrl, redirectUrl, body, tocRule, listRule, bookSource, book,
        )
        chapterList.addAll(chapterData.first)

        // 处理下一页
        when (chapterData.second.size) {
            0 -> Unit
            1 -> {
                var nextUrl = chapterData.second[0]
                while (nextUrl.isNotEmpty() && !containsUrl(nextUrlList, nextUrl)) {
                    nextUrlList.add(canonicalUrl(nextUrl))
                    try {
                        val analyzeUrl = AnalyzeUrl(
                            mUrl = nextUrl,
                            baseUrl = nextUrl,
                            source = bookSource,
                            ruleData = book,
                            coroutineContext = coroutineContext,
                        )
                        val res = WebBook.fetchWithLoginCheck(analyzeUrl, bookSource)
                        val requestedCanonical = canonicalUrl(nextUrl)
                        val responseCanonical = canonicalUrl(res.url)
                        if (responseCanonical != requestedCanonical &&
                            !nextUrlList.add(responseCanonical)
                        ) {
                            break
                        }
                        val nextBody = res.body
                        if (nextBody.isNullOrBlank()) {
                            AppLog.warn(TAG, "next-toc-page empty body: $nextUrl")
                            break
                        }
                        chapterData = analyzeChapterPage(
                            bookUrl,
                            res.url,
                            res.url,
                            nextBody,
                            tocRule,
                            listRule,
                            bookSource,
                            book,
                        )
                        nextUrl = chapterData.second.firstOrNull() ?: ""
                        chapterList.addAll(chapterData.first)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        AppLog.warn(TAG, "next-toc-page fetch failed: $nextUrl: ${e.message?.take(120)}")
                        break
                    }
                }
            }
            else -> {
                val pageUrls = chapterData.second
                    .filter { !containsUrl(nextUrlList, it) }
                    .distinctBy(::canonicalUrl)
                pageUrls.forEach { nextUrlList.add(canonicalUrl(it)) }
                AppLog.info(TAG, "${bookSource.bookSourceName}: 并发抓取目录 ${pageUrls.size} 页")
                val sem = Semaphore(4)
                val nestedLists = coroutineScope {
                    pageUrls.map { urlStr ->
                        async {
                            sem.withPermit {
                                try {
                                    val analyzeUrl = AnalyzeUrl(
                                        mUrl = urlStr,
                                        baseUrl = urlStr,
                                        source = bookSource,
                                        ruleData = book,
                                        coroutineContext = coroutineContext,
                                    )
                                    val res = WebBook.fetchWithLoginCheck(analyzeUrl, bookSource)
                                    val nextBody = res.body
                                    if (nextBody.isNullOrBlank()) {
                                        AppLog.warn(TAG, "next-toc-page empty body: $urlStr")
                                        emptyList<ChapterResult>()
                                    } else {
                                        analyzeChapterPage(
                                            bookUrl,
                                            res.url,
                                            res.url,
                                            nextBody,
                                            tocRule,
                                            listRule,
                                            bookSource,
                                            book,
                                        ).first
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    AppLog.warn(
                                        TAG,
                                        "next-toc-page fetch failed: $urlStr: ${e.message?.take(120)}",
                                    )
                                    emptyList<ChapterResult>()
                                }
                            }
                        }
                    }.awaitAll()
                }
                nestedLists.forEach { chapterList.addAll(it) }
            }
        }

        if (!reverse) chapterList.reverse()
        val lh = LinkedHashSet(chapterList)
        val list = ArrayList(lh)
        list.reverse()

        // formatJs: 格式化章节标题
        val formatJs = tocRule.formatJs
        if (!formatJs.isNullOrBlank()) {
            try {
                org.mozilla.javascript.Context.enter().use {
                    val bindings = ScriptBindings()
                    bindings["gInt"] = 0
                    bindings["book"] = book
                    list.forEachIndexed { index, chapter ->
                        bindings["index"] = index + 1
                        bindings["title"] = chapter.title
                        bindings["chapter"] = chapter
                        try {
                            RhinoScriptEngine.eval(formatJs, RhinoScriptEngine.getRuntimeScope(bindings))
                                ?.toString()?.let { newTitle ->
                                    if (newTitle.isNotBlank() && newTitle != chapter.title) {
                                        list[index] = chapter.copy(title = newTitle)
                                    }
                                }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            AppLog.warn(TAG, "formatJs chapter[$index] failed: ${e.message?.take(120)}")
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AppLog.warn(TAG, "formatJs failed for ${bookSource.bookSourceName}: ${e.message?.take(120)}")
            }
        }

        AppLog.info(TAG, "${bookSource.bookSourceName}: ${list.size} chapters parsed")
        return list
    }

    private suspend fun analyzeChapterPage(
        bookUrl: String,
        baseUrl: String,
        redirectUrl: String,
        body: String,
        tocRule: TocRule,
        listRule: String,
        bookSource: BookSource,
        book: RuleDataInterface?,
    ): Pair<List<ChapterResult>, List<String>> {
        val analyzeRule = AnalyzeRule(book, bookSource)
        analyzeRule.setContent(body).setBaseUrl(baseUrl)
        analyzeRule.setRedirectUrl(redirectUrl)
        analyzeRule.setCoroutineContext(coroutineContext)

        val chapterList = arrayListOf<ChapterResult>()
        val elements = try {
            analyzeRule.getElements(listRule)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            AppLog.warn(TAG, "list rule failed: ${e.message?.take(120)}")
            emptyList()
        }

        val nextUrlList = arrayListOf<String>()
        val nextTocRule = tocRule.nextTocUrl
        if (!nextTocRule.isNullOrEmpty()) {
            try {
                analyzeRule.getStringList(nextTocRule, isUrl = true)?.let {
                    for (item in it) {
                        if (!containsUrl(nextUrlList, item)) nextUrlList.add(item)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AppLog.warn(TAG, "nextTocUrl rule failed: ${e.message?.take(120)}")
            }
        }
        coroutineContext.ensureActive()

        if (elements.isEmpty()) {
            val fallback = parseCommonHtmlChapterList(body, redirectUrl)
            if (fallback.isNotEmpty()) {
                AppLog.warn(
                    TAG,
                    "${bookSource.bookSourceName}: configured toc rule returned empty; " +
                        "common HTML fallback parsed ${fallback.size} chapters",
                )
                return Pair(fallback, nextUrlList)
            }
        }

        if (elements.isNotEmpty()) {
            val nameRule = analyzeRule.splitSourceRule(tocRule.chapterName)
            val urlRule = analyzeRule.splitSourceRule(tocRule.chapterUrl)
            val vipRule = analyzeRule.splitSourceRule(tocRule.isVip)
            val payRule = analyzeRule.splitSourceRule(tocRule.isPay)
            val upTimeRule = analyzeRule.splitSourceRule(tocRule.updateTime)
            val isVolumeRule = analyzeRule.splitSourceRule(tocRule.isVolume)

            elements.forEachIndexed { index, item ->
                coroutineContext.ensureActive()
                try {
                    // Install the chapter context before evaluating any field rule;
                    // sources commonly reference `chapter` or `title` in JS rules.
                    val chapterContext = BookChapter(
                        id = "$bookUrl#$index",
                        bookId = bookUrl,
                        index = index,
                        title = "",
                        url = "",
                    )
                    analyzeRule.setContent(item)
                    analyzeRule.setChapter(chapterContext)
                    val title = try {
                        analyzeRule.getString(nameRule)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ""
                    }
                    if (title.isEmpty()) return@forEachIndexed
                    chapterContext.title = title
                    var url = try {
                        analyzeRule.getString(urlRule)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ""
                    }
                    val tag = try {
                        analyzeRule.getString(upTimeRule)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ""
                    }
                    val isVolume = try {
                        analyzeRule.getString(isVolumeRule).let { it == "true" || it == "1" }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { false }
                    if (url.isEmpty()) {
                        url = if (isVolume) title + index else baseUrl
                    }
                    val isVip = try {
                        analyzeRule.getString(vipRule).let { it == "true" || it == "1" }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { false }
                    val isPay = try {
                        analyzeRule.getString(payRule).let { it == "true" || it == "1" }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { false }
                    chapterList.add(
                        ChapterResult(
                            title = title,
                            url = getChapterAbsoluteUrl(redirectUrl, url, title, isVolume),
                            isVolume = isVolume,
                            isVip = isVip,
                            isPay = isPay,
                            tag = tag,
                            variable = chapterContext.variable,
                        )
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    AppLog.warn(TAG, "chapter[$index] parse failed: ${e.message?.take(120)}")
                }
            }
        }
        return Pair(chapterList, nextUrlList)
    }

    /**
     * 部分站点改版只替换目录容器 id，书源规则会暂时落后。这里仅在原规则完全拉空时，
     * 对少量高置信度的常见目录容器做探测；命中第一个容器后停止，避免把相关推荐混进目录。
     */
    internal fun parseCommonHtmlChapterList(body: String, baseUrl: String): List<ChapterResult> {
        val document = Jsoup.parse(body, baseUrl)
        for (selector in COMMON_TOC_SELECTORS) {
            val seenUrls = HashSet<String>()
            val chapters = document.select(selector).mapNotNull { anchor ->
                val title = anchor.text().trim()
                val href = anchor.attr("href").trim()
                if (title.isEmpty() || href.isEmpty() || href.startsWith("javascript:") || href == "#") {
                    return@mapNotNull null
                }
                val url = anchor.absUrl("href").ifBlank {
                    AnalyzeRule.getAbsoluteURL(baseUrl, href)
                }
                if (url.isBlank() || !seenUrls.add(url)) return@mapNotNull null
                ChapterResult(title = title, url = url)
            }
            if (chapters.isNotEmpty()) return chapters
        }
        return emptyList()
    }

    private fun getChapterAbsoluteUrl(
        baseUrl: String,
        url: String,
        title: String,
        isVolume: Boolean,
    ): String {
        if (url.startsWith(title) && isVolume) return baseUrl
        val urlMatcher = AnalyzeUrl.paramPattern.matcher(url)
        val urlBefore = if (urlMatcher.find()) url.substring(0, urlMatcher.start()) else url
        val absoluteUrlBefore = AnalyzeRule.getAbsoluteURL(baseUrl, urlBefore)
        return if (urlBefore.length == url.length) {
            absoluteUrlBefore
        } else {
            "$absoluteUrlBefore," + url.substring(urlMatcher.end())
        }
    }

    /** Drop an inline request-option suffix when comparing pagination URLs. */
    private fun canonicalUrl(url: String): String {
        val optionStart = url.indexOf(",{")
        return (if (optionStart >= 0) url.substring(0, optionStart) else url).trim()
    }

    private fun containsUrl(urls: Collection<String>, candidate: String): Boolean {
        val canonical = canonicalUrl(candidate)
        return urls.any { canonicalUrl(it) == canonical }
    }

    private val COMMON_TOC_SELECTORS = listOf(
        "#all-chapters-raw li a[href]",
        "#chapterlist li a[href]",
        "#chapter-list li a[href]",
        ".chapter-list li a[href]",
        ".listmain dd a[href]",
        ".volume-list li a[href]",
        ".zhangjie-quanbu li[name=box] a[href]",
    )
}
