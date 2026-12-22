package com.morealm.app.ui.reader.renderer.scroll

import android.app.Application
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.morealm.epub.compat.BlockStyle
import com.morealm.epub.render.NestedTableBox
import com.morealm.epub.render.ScrollLineCell
import com.morealm.epub.render.TextRun
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class TableDecorationsTest {
    private val frame = NestedTableBox(
        BlockStyle(backgroundColor = Color.GRAY, borderWidthPx = 1f, borderColor = Color.BLACK),
        left = 14f, top = 5f, width = 10f, height = 35f,
    )
    private val cell = ScrollLineCell(
        contentTop = 2f, contentLeft = 10f, contentWidth = 20f, contentHeight = 60f,
        atoms = emptyList(), paddingLeft = 1f, paddingTop = 3f, contentOffsetY = 4f,
        boxStyle = BlockStyle(backgroundColor = Color.DKGRAY), nestedBoxes = listOf(frame),
    )

    @Test fun floatingFramePaintsOnceAboveBothColumns() {
        val colors = mutableListOf<Int>()
        val rects = mutableListOf<RectF>()
        val canvas = object : Canvas() {
            override fun drawRoundRect(left: Float, top: Float, right: Float, bottom: Float, rx: Float, ry: Float, paint: Paint) {
                colors.add(paint.color)
                rects.add(RectF(left, top, right, bottom))
            }
        }
        val next = cell.copy(contentLeft = 32f, boxStyle = BlockStyle(backgroundColor = Color.LTGRAY), nestedBoxes = emptyList())
        drawTableDecorations(canvas, listOf(cell, next), rowTop = 50f, fontScale = 1f, readerBgArgb = Color.WHITE)
        assertEquals(listOf(Color.DKGRAY, Color.LTGRAY, Color.GRAY, Color.BLACK), colors)
        assertEquals(RectF(25f, 64f, 35f, 99f), rects.last())
        assertEquals(rects[2], rects[3])
    }

    @Test fun textUsesTheClosestContainingSurface() {
        val text = TextRun("A", width = 6f, height = 10f, baseline = 8f, cellLocalX = 15f)
        assertEquals(Color.GRAY, cell.surfaceFor(text))
        assertEquals(Color.DKGRAY, cell.surfaceFor(text.copy(cellLocalX = 0f)))
        assertEquals(Color.DKGRAY, cell.surfaceFor(text.copy(cellLocalY = 40f)))
        assertEquals(Color.WHITE, cell.surfaceFor(text.copy(inlineBgArgb = Color.WHITE)))
    }
}
