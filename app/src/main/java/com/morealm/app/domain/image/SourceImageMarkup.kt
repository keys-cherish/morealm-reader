package com.morealm.app.domain.image

import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.analyzeRule.AnalyzeRule
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import org.apache.commons.text.StringEscapeUtils
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Pattern

/**
 * Binds network image markup to the exact source/book/chapter which produced it.
 *
 * The returned URI is intentionally opaque to normal URL loaders. Its context id is explicit,
 * while the original image URL is carried in the URI itself. [resolve] is the only way to turn
 * the marker back into [SourceImageData]. This avoids host based source guessing and means a
 * previous chapter cannot accidentally use the current chapter's cookie/decode rules.
 *
 * The registry stores immutable snapshots and is bounded. Chapter content in CacheBook remains
 * the original raw HTML; callers bind only the copy they return to the renderer.
 */
object SourceImageMarkup {
    const val PREFIX = "morealm-source-image://"

    private const val MAX_CONTEXTS = 512
    private val nextContextId = AtomicLong(1L)
    private val srcAttributePattern = Pattern.compile(
        "(<img\\b[^>]*?(?<![\\w:-])src\\s*=\\s*)(?:([\\\"'])(.*?)\\2|([^\\s>]+))",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL,
    )

    private data class ContextSnapshot(
        val source: BookSource,
        val book: Book?,
        val chapter: BookChapter?,
        val baseUrl: String?,
    )

    private val contexts = LinkedHashMap<String, ContextSnapshot>(MAX_CONTEXTS, 0.75f, true)

    /**
     * Replace only network `src` attributes. All other bytes, tags, whitespace, local paths and
     * data URIs are retained exactly.
     */
    fun bindNetworkImages(
        content: String,
        source: BookSource,
        book: Book? = null,
        chapter: BookChapter? = null,
        baseUrl: String? = null,
    ): String {
        if (content.isEmpty() || !content.contains("<img", ignoreCase = true)) return content

        var contextId: String? = null
        var appendPosition = 0
        val output = StringBuilder(content.length)
        val matcher = srcAttributePattern.matcher(content)
        while (matcher.find()) {
            val rawSrc = matcher.group(3) ?: matcher.group(4) ?: continue
            val networkSrc = resolveNetworkSrc(rawSrc, baseUrl) ?: continue
            if (isToken(networkSrc)) continue

            if (contextId == null) {
                contextId = registerContext(source, book, chapter, baseUrl)
            }
            output.append(content, appendPosition, matcher.start())
            output.append(matcher.group(1))
            val quote = matcher.group(2)
            if (quote != null) output.append(quote)
            output.append(token(contextId!!, source.bookSourceUrl, networkSrc))
            if (quote != null) output.append(quote)
            appendPosition = matcher.end()
        }
        if (contextId == null) return content
        output.append(content, appendPosition, content.length)
        return output.toString()
    }

    fun isToken(value: String): Boolean = value.startsWith(PREFIX)

    /** Resolve a marker for ImageCache. Missing/evicted contexts are a normal image miss. */
    fun resolve(value: String): SourceImageData? {
        if (!isToken(value)) return null
        val parsed = parseToken(value) ?: return null
        val snapshot = synchronized(contexts) {
            contexts[parsed.contextId]
        } ?: run {
            AppLog.warn("SourceImageMarkup", "image context evicted or missing: ${parsed.contextId}")
            return null
        }
        if (parsed.sourceIdentity != snapshot.source.bookSourceUrl) {
            AppLog.warn(
                "SourceImageMarkup",
                "image context identity mismatch: token=${parsed.sourceIdentity} " +
                    "snapshot=${snapshot.source.bookSourceUrl}",
            )
            return null
        }
        return runCatching {
            SourceImageData(
                src = parsed.src,
                sourceIdentity = snapshot.source.bookSourceUrl,
                source = snapshot.source,
                book = snapshot.book,
                chapter = snapshot.chapter,
                isCover = false,
                baseUrl = snapshot.baseUrl,
            )
        }.onFailure {
            AppLog.warn("SourceImageMarkup", "invalid image context marker", it)
        }.getOrNull()
    }

    /** Explicit release hook for a host that knows a chapter will never be rendered again. */
    fun releaseChapter(sourceIdentity: String, bookId: String?, chapterId: String?) {
        synchronized(contexts) {
            val matching = contexts.filterValues {
                it.source.bookSourceUrl == sourceIdentity &&
                    it.book?.id == bookId &&
                    it.chapter?.id == chapterId
            }.keys.toList()
            matching.forEach { token ->
                contexts.remove(token)
            }
        }
    }

    internal fun clearForTests() {
        synchronized(contexts) {
            contexts.clear()
        }
        nextContextId.set(1L)
    }

    internal fun contextCountForTests(): Int = synchronized(contexts) { contexts.size }

    private fun registerContext(
        source: BookSource,
        book: Book?,
        chapter: BookChapter?,
        baseUrl: String?,
    ): String {
        val sourceSnapshot = snapshotSource(source)
        val bookSnapshot = book?.copy()
        val chapterSnapshot = chapter?.copy().also { copy ->
            copy?.bindRuleBookUrl(book?.bookUrl ?: chapter?.bookUrl)
        }
        synchronized(contexts) {
            val contextId = "ctx-${nextContextId.getAndIncrement()}"
            contexts[contextId] = ContextSnapshot(
                source = sourceSnapshot,
                book = bookSnapshot,
                chapter = chapterSnapshot,
                baseUrl = baseUrl,
            )
            while (contexts.size > MAX_CONTEXTS) {
                val eldest = contexts.entries.firstOrNull()?.key ?: break
                contexts.remove(eldest)
            }
            return contextId
        }
    }

    private fun token(contextId: String, sourceIdentity: String, src: String): String =
        PREFIX + contextId + "/" +
            URLEncoder.encode(sourceIdentity, StandardCharsets.UTF_8.name()) + "/" +
            URLEncoder.encode(src, StandardCharsets.UTF_8.name())

    private data class ParsedToken(
        val contextId: String,
        val sourceIdentity: String,
        val src: String,
    )

    private fun parseToken(value: String): ParsedToken? {
        val body = value.removePrefix(PREFIX)
        val firstSlash = body.indexOf('/')
        if (firstSlash <= 0 || firstSlash == body.lastIndex) return null
        val secondSlash = body.indexOf('/', firstSlash + 1)
        if (secondSlash == -1 || secondSlash == body.lastIndex) return null
        val contextId = body.substring(0, firstSlash)
        val sourceIdentity = runCatching {
            URLDecoder.decode(
                body.substring(firstSlash + 1, secondSlash),
                StandardCharsets.UTF_8.name(),
            )
        }.getOrNull() ?: return null
        val src = runCatching {
            URLDecoder.decode(body.substring(secondSlash + 1), StandardCharsets.UTF_8.name())
        }.getOrNull() ?: return null
        if (!src.startsWith("http://", true) && !src.startsWith("https://", true)) return null
        return ParsedToken(contextId, sourceIdentity, src)
    }

    private fun resolveNetworkSrc(raw: String, baseUrl: String?): String? {
        val trimmed = StringEscapeUtils.unescapeHtml4(raw).trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", true) ||
            trimmed.startsWith("file:", true) || trimmed.startsWith("mobi-img:", true) ||
            isToken(trimmed)
        ) return null

        val absolute = when {
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            baseUrl != null -> AnalyzeRule.getAbsoluteURL(baseUrl, trimmed)
            else -> ""
        }
        return absolute.takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        }
    }

    private fun snapshotSource(source: BookSource): BookSource = source.copy(
        ruleExplore = source.ruleExplore?.copy(),
        ruleSearch = source.ruleSearch?.copy(),
        ruleBookInfo = source.ruleBookInfo?.copy(),
        ruleToc = source.ruleToc?.copy(),
        ruleContent = source.ruleContent?.copy(),
        ruleReview = source.ruleReview?.copy(),
    )
}
