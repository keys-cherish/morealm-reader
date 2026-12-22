package com.morealm.app.presentation.reader

import com.morealm.app.core.text.cleanContentForTts
import com.morealm.app.core.text.stripHtml
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter

/** Identity captured with a TTS content request to reject stale reload results. */
internal data class TtsRequestIdentity(
    val bookId: String?,
    val sourceUrl: String?,
    val bookUrl: String?,
    val chapterIndex: Int,
    val chapterId: String?,
    val chapterUrl: String?,
    val chapterStart: Long?,
    val chapterEnd: Long?,
) {
    fun matches(book: Book?, index: Int, chapter: BookChapter?): Boolean =
        this == from(book, index, chapter)

    companion object {
        fun from(book: Book?, index: Int, chapter: BookChapter?): TtsRequestIdentity =
            TtsRequestIdentity(
                bookId = book?.id,
                sourceUrl = book?.sourceUrl,
                bookUrl = book?.bookUrl,
                chapterIndex = index,
                chapterId = chapter?.id,
                chapterUrl = chapter?.url,
                chapterStart = chapter?.startPosition,
                chapterEnd = chapter?.endPosition,
            )
    }
}

/**
 * Small, UI-independent contract for deciding whether the reader has content
 * ready to hand to the TTS service.
 *
 * The chapter StateFlow starts empty while the first load is in flight. An
 * empty value is therefore different from a chapter that was successfully
 * loaded but has no readable text. Keeping this decision here lets the reader
 * request one authoritative reload before sending an empty LoadAndPlay command.
 */
internal object TtsContentPreparation {
    fun clean(raw: String): String = raw.cleanContentForTts()

    fun needsChapterReload(raw: String, chapterUrl: String): Boolean {
        if (raw.isBlank()) return true
        if (isEmptyContentPlaceholder(raw)) return true
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("（本章暂无内容）") ||
            trimmed.startsWith("（该书源返回的是音频、图片、视频或临时媒体链接")
        ) return true
        if (chapterUrl.startsWith("morealm:error:")) return true
        return !hasReadableText(clean(raw))
    }

    fun hasReadableText(cleaned: String): Boolean {
        val plain = cleaned.stripHtml()
        val marker = plain.trimStart()
        if (marker.startsWith("（本章暂无内容）") ||
            marker.startsWith("（该书源返回的是音频、图片、视频或临时媒体链接")
        ) return false
        return plain
            .lineSequence()
            .any { line ->
                val text = line.trim()
                // Mirrors TtsEngineHost.parseParagraphs, which drops one-char
                // lines before building utterances.
                text.length > 1 && text.any { it.isLetterOrDigit() }
            }
    }
}
