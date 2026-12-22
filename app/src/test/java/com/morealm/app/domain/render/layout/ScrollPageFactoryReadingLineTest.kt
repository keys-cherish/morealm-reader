package com.morealm.app.domain.render.layout

import com.morealm.epub.render.ScrollChapterLayout
import com.morealm.epub.render.ScrollPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScrollPageFactoryReadingLineTest {
    private class Source(
        override var prevChapter: ScrollChapterLayout? = null,
        override var currentChapter: ScrollChapterLayout? = null,
        override var nextChapter: ScrollChapterLayout? = null,
    ) : ScrollChapterDataSource {
        override fun hasPrevChapter() = prevChapter != null
        override fun hasNextChapter() = nextChapter != null
    }

    private fun chapter(index: Int, vararg heights: Float) = ScrollChapterLayout(
        chapterIndex = index,
        title = "",
        pages = heights.mapIndexed { i, h ->
            ScrollPage(pageIndex = i, lines = emptyList(), height = h, chapterIndex = index)
        },
        totalHeight = heights.sum(),
        viewWidth = 1000,
        styleSignature = "test",
        totalCharCount = 0,
    )

    @Test
    fun `no layout yields null`() {
        assertNull(ScrollPageFactory(Source()).readingLine(0f, 100f))
    }

    @Test
    fun `line inside current chapter stays on current`() {
        val factory = ScrollPageFactory(Source(currentChapter = chapter(1, 1000f, 500f), nextChapter = chapter(2, 800f)))
        factory.moveToPage(1)
        val pos = factory.readingLine(pageOffset = 100f, lineY = 300f)!!
        assertEquals(1, pos.layout.chapterIndex)
        assertEquals(1400f, pos.chapterY, 0f)
    }

    @Test
    fun `line past chapter end switches before window center moves`() {
        val factory = ScrollPageFactory(Source(currentChapter = chapter(1, 1000f), nextChapter = chapter(2, 800f)))
        // 视口顶仍在第 1 章内（窗口中心未切），阅读线已进第 2 章
        val pos = factory.readingLine(pageOffset = 900f, lineY = 300f)!!
        assertEquals(2, pos.layout.chapterIndex)
        assertEquals(200f, pos.chapterY, 0f)
        assertEquals(25f, pos.percent, 0f)
    }

    @Test
    fun `percent is continuous across the boundary`() {
        val factory = ScrollPageFactory(Source(currentChapter = chapter(1, 1000f), nextChapter = chapter(2, 800f)))
        assertEquals(99.9f, factory.readingLine(699f, 300f)!!.percent, 0.01f)
        assertEquals(0f, factory.readingLine(700f, 300f)!!.percent, 0f)
    }

    @Test
    fun `missing next chapter clamps to current end`() {
        val factory = ScrollPageFactory(Source(currentChapter = chapter(1, 1000f)))
        val pos = factory.readingLine(900f, 300f)!!
        assertEquals(1, pos.layout.chapterIndex)
        assertEquals(100f, pos.percent, 0f)
    }

    @Test
    fun `short pages fill viewport across chapter boundary`() {
        val factory = ScrollPageFactory(Source(currentChapter = chapter(1, 1000f, 200f), nextChapter = chapter(2, 150f, 900f)))
        factory.moveToPage(1)
        // 视口底在 curPage 顶下 1800：200 + 150 + 900 = 1250 不够 → 拿到下一章全部 2 页后停
        assertEquals(3, factory.visiblePageCount(1800f))
        assertEquals(listOf(1 to 1, 2 to 0, 2 to 1), factory.pagesFromCurrent(3).map { it.chapterIndex to it.pageIndex })
    }

    @Test
    fun `visible count stops once viewport covered`() {
        val factory = ScrollPageFactory(Source(currentChapter = chapter(1, 1000f, 1000f, 1000f)))
        assertEquals(2, factory.visiblePageCount(1500f))
    }
}
