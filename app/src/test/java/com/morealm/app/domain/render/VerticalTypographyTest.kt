package com.morealm.app.domain.render

import android.text.TextPaint
import com.morealm.app.ui.reader.renderer.verticalPresentationGlyph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
class VerticalTypographyTest {
    private fun provider(indent: String = "", spacing: Int = 0, titleSize: Float = 40f) = ChapterProvider(
        500, 300, 20, 20, 20, 20,
        TextPaint().apply { textSize = titleSize }, TextPaint().apply { textSize = 40f },
        TextMeasure(TextPaint().apply { textSize = 40f }), paragraphIndent = indent,
        paragraphSpacing = spacing, lineSpacingExtra = 1f,
    )

    @Test fun `vertical indentation is applied once and paragraph spacing changes column advance`() {
        val text = provider(indent = "　　").layoutChapter("", "天地玄黄", 0, readingDirection = ReadingDirection.VERTICAL_RL)
        val first = text.getPage(0)!!.lines.first().columns.filterIsInstance<TextColumn>().joinToString("") { it.charData }
        assertTrue(first.startsWith("　　天地"))
        val spaced = provider(spacing = 8).layoutChapter("", "甲\n乙", 0, readingDirection = ReadingDirection.VERTICAL_LR)
        val lines = spaced.getPage(0)!!.lines
        assertEquals(72f, lines[1].columnLeftX - lines[0].columnLeftX, 0.5f)
    }

    @Test fun `title cells use title metrics and zero remains a numeral`() {
        val text = provider(titleSize = 60f).layoutChapter("标题", "正文〇", 0, readingDirection = ReadingDirection.VERTICAL_RL)
        val lines = text.getPage(0)!!.lines
        assertEquals(60f, lines.first().columnRightX - lines.first().columnLeftX, 0.5f)
        assertTrue(lines[1].columnRightX <= lines.first().columnLeftX)
        assertEquals("〇", verticalPresentationGlyph("〇"))
        assertEquals("〇", com.morealm.app.core.text.ChineseConverter.convert("〇", 1))
        assertEquals("〇", com.morealm.app.core.text.ChineseConverter.convert("〇", 2))
    }

    @Test fun `mobi cleanup removes style and script bodies instead of displaying them`() {
        val cleaned = com.morealm.app.domain.parser.MobiParser.formatMobiHtml(
            "<html><head><style>p{color:red}</style><script>alert(1)</script></head><body><p>正文〇</p></body></html>",
            android.net.Uri.parse("file:///fixture.mobi"))
        assertEquals("正文〇", cleaned)
    }

    @Test
    fun `vertical layout follows font size line height and letter spacing`() {
        val textSize = 40f
        val paint = TextPaint().apply {
            this.textSize = textSize
            letterSpacing = 0.25f
        }
        val provider = ChapterProvider(
            viewWidth = 500,
            viewHeight = 320,
            paddingLeft = 20,
            paddingRight = 20,
            paddingTop = 20,
            paddingBottom = 20,
            titlePaint = TextPaint(paint),
            contentPaint = paint,
            textMeasure = TextMeasure(paint),
            paragraphIndent = "",
            titleMode = 2,
            lineSpacingExtra = 1.8f,
        )

        val chapter = provider.layoutChapter(
            title = "",
            content = "天地玄黄宇宙洪荒日月盈昃辰宿列张寒来暑往秋收冬藏",
            chapterIndex = 0,
            readingDirection = ReadingDirection.VERTICAL_RL,
        )
        val lines = requireNotNull(chapter.getPage(0)).lines
        assertTrue(lines.size >= 2)
        val glyphs = lines.first().columns.filterIsInstance<TextColumn>()
        assertTrue(glyphs.size >= 2)
        assertEquals(textSize * 1.25f, glyphs[1].start - glyphs[0].start, 0.5f)
        assertEquals(textSize * 1.8f, abs(lines[1].columnLeftX - lines[0].columnLeftX), 0.5f)
    }

    @Test
    fun `vertical punctuation uses unicode presentation forms`() {
        assertEquals("︐", verticalPresentationGlyph("，"))
        assertEquals("︒", verticalPresentationGlyph("。"))
        assertEquals("︙", verticalPresentationGlyph("……".take(1)))
        assertEquals("︽", verticalPresentationGlyph("《"))
        assertEquals("︾", verticalPresentationGlyph("》"))
        assertEquals("︱", verticalPresentationGlyph("—"))
        assertEquals("文", verticalPresentationGlyph("文"))
    }
}
