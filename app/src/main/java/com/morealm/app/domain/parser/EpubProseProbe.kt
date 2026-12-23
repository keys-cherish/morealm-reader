package com.morealm.app.domain.parser

import com.morealm.epub.EpubBook
import org.jsoup.Jsoup

/** Veto an image-count heuristic only when a linear content document contains sustained prose. */
internal object EpubProseProbe {
    private const val MAX_DOCUMENTS = 3
    private const val MAX_BYTES = 256 * 1024L
    private const val MIN_PARAGRAPH = 40
    private const val MIN_LETTERS = 320

    fun hasNarrative(book: EpubBook, sizes: Map<String, Long>): Boolean = book.spine.items
        .asSequence()
        .filter { it.linear && (sizes[it.href] ?: 0L) in MIN_LETTERS.toLong()..MAX_BYTES }
        .distinctBy { it.href }
        .sortedByDescending { sizes[it.href] }
        .take(MAX_DOCUMENTS)
        .any { chapter ->
            // Some image collections contain a missing or malformed wrapper. Do not let
            // this optional probe make an otherwise readable book fail import.
            try {
                containsProse(chapter.bytes().decodeToString())
            } catch (_: Exception) {
                false
            }
        }

    internal fun containsProse(xhtml: String): Boolean {
        val body = Jsoup.parse(xhtml).body()
        body.select("script,style,svg,nav,aside,rt,rp,rtc,[hidden]").remove()
        var count = 0
        var letters = 0
        for (paragraph in body.select("p")) {
            val length = paragraph.text().count { it.isLetterOrDigit() }
            if (length < MIN_PARAGRAPH) continue
            count++
            letters += length
            if (count >= 3 && letters >= MIN_LETTERS) return true
        }
        return false
    }
}
