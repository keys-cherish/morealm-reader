package com.morealm.app.domain.parser

import com.morealm.app.domain.entity.BookChapter
import com.morealm.epub.EpubBook
import java.net.URI
import org.jsoup.Jsoup

/**
 * Some EPUB 3 publications list only cover, printed contents and colophon in nav.xhtml.
 * The printed contents links to the actual story. A single-document (vertical) reader
 * must be able to reach those linear spine items without visiting a footnote popup.
 */
internal object EpubPrintedContents {
    private const val MAX_INDEX_BYTES = 128 * 1024L
    private const val MAX_CANDIDATES = 8

    fun supplement(book: EpubBook, chapters: List<BookChapter>): List<BookChapter> {
        val prefix = book.opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        val spine = book.spine.items
        val positions = spine.withIndex().associate { (i, item) -> prefix + item.href to i }
        val existing = chapters.mapTo(HashSet()) { it.url.substringBefore('#') }
        if (positions.keys.all { it in existing }) return chapters
        val result = ArrayList<BookChapter>(chapters.size)
        var candidates = 0
        for ((index, chapter) in chapters.withIndex()) {
            result.add(chapter)
            val source = chapter.url.substringBefore('#')
            val start = positions[source] ?: continue
            val next = chapters.getOrNull(index + 1)?.url?.substringBefore('#')
            val end = if (next == null) spine.size else positions[next] ?: continue
            if (end <= start + 1 || candidates >= MAX_CANDIDATES) continue
            val item = spine[start]
            if ((book.resourceSize(item.href) ?: 0L) !in 1L..MAX_INDEX_BYTES) continue
            candidates++
            val links = runCatching { targets(source, item.bytes().decodeToString()) }.getOrNull() ?: continue
            for (i in start + 1 until end) {
                val path = prefix + spine[i].href
                if (!spine[i].linear || path in existing) continue
                val target = links[path] ?: continue
                result.add(chapter.copy(title = target.title, url = target.href, nextUrl = null, isVolume = false))
                existing.add(path)
            }
        }
        return result
    }

    internal data class Target(val href: String, val title: String)

    internal fun targets(base: String, xhtml: String): Map<String, Target> {
        val doc = Jsoup.parse(xhtml)
        val index = doc.select("body, nav, section").firstOrNull { node ->
            node.hasClass("p-toc") || node.attr("role") == "doc-toc" ||
                "toc" in node.attr("epub:type").split(' ')
        } ?: return emptyMap()
        index.select("rt, rp, rtc, aside").remove()
        val targets = linkedMapOf<String, Target>()
        val origin = URI(base.replace(" ", "%20"))
        for (a in index.select("a[href]")) {
            val raw = a.attr("href").trim()
            val link = raw.substringBefore('#')
            if (link.isEmpty() || link.startsWith('/') || a.hasClass("noteref")) continue
            val uri = runCatching { origin.resolve(link.replace(" ", "%20")).normalize() }.getOrNull() ?: continue
            if (uri.isAbsolute || uri.rawAuthority != null) continue
            val label = a.text().trim().ifBlank { a.selectFirst("img")?.attr("alt").orEmpty() }
            val fragment = raw.substringAfter('#', "")
            val href = if (fragment.isEmpty()) uri.path else "${uri.path}#$fragment"
            if (label.isNotBlank()) targets.putIfAbsent(uri.path, Target(href, label))
        }
        return targets
    }
}
