package com.morealm.app.domain.analyzeRule

import android.app.Application
import com.morealm.app.domain.analyzeRule.AnalyzeRule.Companion.setChapter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class SourceRuleBridgeTest {
    @Test fun `regex only search link extracts the first href from an element`() {
        val item = org.jsoup.Jsoup.parse("""<li><span class="s2"><a href="/52_52361/" target="_blank">测试书</a></span></li>""").selectFirst("li")!!
        val rule = AnalyzeRule().setContent(item, "https://test.invalid/search")
        rule.setRedirectUrl("https://test.invalid/search")
        assertEquals("/52_52361/", rule.getString("""##<a\s*href="([^"]+)"##${'$'}1###"""))
        assertEquals("https://test.invalid/52_52361/", rule.getString("""##<a\s*href="([^"]+)"##${'$'}1###""", isUrl = true))
    }

    @Test fun `empty selector ranges return no elements and allow fallback`() {
        val rule = AnalyzeRule().setContent("<p>备用正文</p>")
        for (selector in listOf("#list dd[12:-1]", "dd[0:-1]", "dd[1:-1]", "dd[!0:-1]")) {
            assertTrue(selector, rule.getElements(selector).isEmpty())
        }
        assertEquals("备用正文", rule.getString("#list dd[12:-1]@text||p@text"))
    }

    @Test fun `nonempty selector ranges preserve inclusive reverse and exclusion semantics`() {
        val rule = AnalyzeRule().setContent("<p>甲</p><p>乙</p><p>丙</p><p>丁</p>")
        assertEquals(listOf("乙", "丙", "丁"), rule.getStringList("p[1:-1]@text"))
        assertEquals(listOf("丁", "丙", "乙"), rule.getStringList("p[-1:1]@text"))
        assertEquals(listOf("甲", "丙"), rule.getStringList("p[0:-1:2]@text"))
        assertEquals(listOf("甲", "丁"), rule.getStringList("p[!1:2]@text"))
        assertEquals(4, rule.getElements("p").size)
    }

    @Test fun `chained selectors and html extraction do not mutate the source document`() {
        val doc = org.jsoup.Jsoup.parse("""<section><div><a href="/book">书名</a><script>metadata</script><style>p {color:red}</style></div></section>""")
        val original = doc.outerHtml()
        val rule = AnalyzeRule().setContent(doc)
        assertEquals(1, rule.getElements("section@div@a").size)
        assertEquals("书名", rule.getString("section@div@a@text"))
        val html = rule.getString("div@html")
        assertFalse(html.contains("<script"))
        assertFalse(html.contains("<style"))
        assertEquals(original, doc.outerHtml())
    }

    @Test fun `map jsonpath and bare keys both extract search titles`() {
        val rule = AnalyzeRule().setContent(linkedMapOf("name" to "测试书", "author" to "作者"))
        assertEquals("测试书", rule.getString("$.name"))
        assertEquals("测试书", rule.getString("name"))
        assertEquals("作者", rule.getString("$['author']"))
    }

    @Test fun `library and current element bridge compose in a search name rule`() {
        val source = com.morealm.app.domain.entity.BookSource(
            bookSourceUrl = "https://test.invalid/",
            bookSourceName = "Bridge fixture",
            jsLib = "function normalizeTitle(t){return String(t).trim();}",
        )
        val item = org.jsoup.Jsoup.parse("<a class='book' href='/book.html'>测试书</a>").selectFirst("a")!!
        val rule = AnalyzeRule(source = source).setContent(item, "https://test.invalid/")
        rule.setRedirectUrl("https://test.invalid/search")
        assertEquals("测试书", rule.getString("""@js:java.setContent(result);normalizeTitle(java.getString("text"))"""))
        assertEquals("https://test.invalid/book.html", rule.getString("href", isUrl = true))
    }

    @Test fun `getString extracts current content through JavaScript bridge`() {
        val rule = AnalyzeRule().setContent("<div class='title'>书名</div>", "https://test.invalid/")
        assertEquals("书名", rule.evalJS("java.getString('.title@text')").toString())
    }

    @Test fun `getStringList exposes all matches to aggregate rules`() {
        val rule = AnalyzeRule().setContent("<b>甲</b><b>乙</b>", "https://test.invalid/")
        assertEquals("甲,乙", rule.evalJS("java.getStringList('b@text').toArray().join(',')").toString())
    }

    @Test fun `nested runtime context restores outer parser after leaving`() {
        val first = AnalyzeRule().setContent("<p>甲</p>")
        val second = AnalyzeRule().setContent("<p>乙</p>")
        JsExtensions.withRuntimeContext(null, analyzeRule = first) {
            assertEquals("甲", JsExtensions.getString("p@text"))
            JsExtensions.withRuntimeContext(null, analyzeRule = second) {
                assertEquals("乙", JsExtensions.getString("p@text"))
            }
            assertEquals("甲", JsExtensions.getString("p@text"))
        }
    }

    @Test fun `real book and chapter expose source aliases and persist variables`() {
        val book = com.morealm.app.domain.entity.Book(
            id = "https://test.invalid/book/1",
            title = "测试书",
            bookUrl = "https://test.invalid/book/1",
        )
        val chapter = com.morealm.app.domain.entity.BookChapter(
            id = "${book.id}#0",
            bookId = book.id,
            index = 0,
            title = "第一章",
            url = "https://test.invalid/book/1/1",
        )
        val rule = AnalyzeRule(book)
            .setContent("<p>正文</p>")
            .setChapter(chapter)

        assertEquals("测试书", rule.evalJS("book.name").toString())
        assertEquals(book.bookUrl, rule.evalJS("book.bookUrl").toString())
        assertEquals(chapter.bookId, rule.evalJS("chapter.bookUrl").toString())
        assertEquals("第一章", rule.evalJS("title").toString())

        rule.put("chapterToken", "chapter-value")
        assertEquals("chapter-value", chapter.getVariable("chapterToken"))
        assertEquals("chapter-value", rule.get("chapterToken"))
        assertEquals("{\"chapterToken\":\"chapter-value\"}", chapter.variable)
    }
}
