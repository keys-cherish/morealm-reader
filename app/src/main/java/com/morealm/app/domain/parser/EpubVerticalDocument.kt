package com.morealm.app.domain.parser

import android.content.Context
import android.net.Uri
import com.morealm.app.domain.entity.BookChapter
import org.jsoup.Jsoup
import org.jsoup.nodes.TextNode
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URI
import java.security.MessageDigest

/** 竖排 EPUB 保留原 XHTML/CSS/图片，不把内部 wire 协议降为纯文本。 */
internal data class EpubVerticalDocument(val html: String, val baseUrl: String,
    val fragment: String, val endFragment: String) {
    companion object {
        const val ORIGIN = "https://epub.morealm.invalid"

        fun load(context: Context, bookUri: Uri, chapter: BookChapter,
            transformText: (String) -> String): EpubVerticalDocument {
            val path = chapter.url.substringBefore('#')
            val base = "$ORIGIN/${path.trimStart('/')}"
            val bytes = resource(context, bookUri, path) ?: error("EPUB 章节资源不存在：$path")
            val doc = Jsoup.parse(ByteArrayInputStream(bytes), null, base)
            // 原书脚本不参与排版；保留 CSS、SVG、ruby 和表格等结构。
            doc.select("script, iframe, object, embed, base, meta[http-equiv]").remove()
            doc.allElements.forEach { element ->
                element.attributes().asList().filter { it.key.startsWith("on", true) }.forEach { element.removeAttr(it.key) }
                if (element.attr("href").trimStart().startsWith("javascript:", true)) element.removeAttr("href")
                if (element.tagName() !in setOf("style", "head", "title")) {
                    element.childNodes().filterIsInstance<TextNode>().forEach { node ->
                        if (node.text().isNotBlank()) node.text(transformText(node.wholeText))
                    }
                }
            }
            val html = doc.selectFirst("html")
            val declaredLanguage = html?.attr("lang").orEmpty().ifBlank { html?.attr("xml:lang").orEmpty() }
            if (declaredLanguage.isNotBlank() && !doc.body().hasAttr("lang")) doc.body().attr("lang", declaredLanguage)
            doc.select("meta[name=viewport]").remove()
            doc.select("img[src]").forEach { image ->
                val url = image.absUrl("src")
                if (url.startsWith(ORIGIN)) image.attr("data-morealm-cache", Uri.fromFile(imageFile(context, bookUri, url)).toString())
            }
            doc.head().appendElement("meta").attr("name", "viewport").attr("content", "width=device-width,initial-scale=1")
            doc.outputSettings().prettyPrint(false)
            val next = chapter.nextUrl.orEmpty()
            return EpubVerticalDocument(doc.outerHtml(), base,
                Uri.decode(chapter.url.substringAfter('#', "")),
                if (next.substringBefore('#') == path) Uri.decode(next.substringAfter('#', "")) else "")
        }

        fun resource(context: Context, bookUri: Uri, href: String): ByteArray? =
            EpubCoreBridge.withCoreBook(context, bookUri) { book ->
                val path = URI(null, null, href.substringBefore('#').substringBefore('?'), null).normalize().path.trimStart('/')
                val directory = book.opfPath.substringBeforeLast('/', "")
                val relative = if (directory.isNotEmpty()) path.removePrefix("$directory/") else path
                book.resource(relative) ?: book.resourceByZipName(path)
            }

        fun exportImage(context: Context, bookUri: Uri, url: String): String? {
            if (!url.startsWith(ORIGIN)) return url
            val href = Uri.parse(url).encodedPath?.removePrefix("/") ?: return null
            val bytes = resource(context, bookUri, Uri.decode(href)) ?: return null
            val file = imageFile(context, bookUri, url)
            file.parentFile?.mkdirs()
            if (!file.exists()) file.writeBytes(bytes)
            return Uri.fromFile(file).toString()
        }

        private fun imageFile(context: Context, bookUri: Uri, url: String): File {
            val href = Uri.parse(url).encodedPath.orEmpty().removePrefix("/")
            val key = MessageDigest.getInstance("SHA-256").digest((bookUri.toString() + href).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val name = Uri.decode(href.substringAfterLast('/')).replace(Regex("[^\\p{L}\\p{N}._-]"), "_").ifBlank { "image" }
            return File(context.cacheDir, "vertical-epub-images/$key/$name")
        }
    }
}
