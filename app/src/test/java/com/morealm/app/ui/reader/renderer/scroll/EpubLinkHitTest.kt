package com.morealm.app.ui.reader.renderer.scroll

import com.morealm.epub.render.LinkRange
import com.morealm.epub.render.ScrollChapterLayout
import com.morealm.epub.render.ScrollColumn
import com.morealm.epub.render.ScrollLine
import com.morealm.epub.render.ScrollPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpubLinkHitTest {
    private val link = LinkRange(0, 1, "story.xhtml", undecorated = true)
    private val line = ScrollLine(
        columns = listOf(ScrollColumn("序", 140f, 160f, 0, isLink = true)),
        lineTop = 5f, lineBottom = 35f, paragraphNum = 0, isTitle = false,
        text = "序", firstChapterPos = 0, lastChapterPos = 0,
    )
    private val layout = ScrollChapterLayout(
        chapterIndex = 0, title = "", pages = listOf(ScrollPage(0, listOf(line), 40f, 0)),
        totalHeight = 40f, viewWidth = 320, styleSignature = "test", totalCharCount = 1, links = listOf(link),
    )

    @Test fun `a centered link does not own the page turn margins`() {
        assertNull(layout.linkNearPixel(10f, 20f, 8f))
        assertNull(layout.linkNearPixel(310f, 20f, 8f))
        assertEquals(link, layout.linkNearPixel(150f, 20f, 0f))
        assertEquals(link, layout.linkNearPixel(167f, 20f, 8f))
    }
}
