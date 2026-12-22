package com.morealm.app.domain.render.layout

import com.morealm.epub.render.ScrollChapterLayout
import com.morealm.epub.render.findColumnAt
import kotlin.math.roundToInt

/** 同章重排保留锚点行在视口中的相对位置，包括首行上方的留白和滚到半行的偏移。 */
internal data class ReflowAnchor(
    val chapterIndex: Int,
    val position: Int,
    val lineOffset: Float,
    val pageFraction: Float,
    val atStart: Boolean,
) {
    fun resolve(layout: ScrollChapterLayout, horizontal: Boolean): Pair<Int, Float> {
        if (chapterIndex != layout.chapterIndex || atStart) return 0 to 0f
        val hit = layout.findColumnAt(position)
        if (hit == null) return (pageFraction * layout.pages.lastIndex.coerceAtLeast(0)).roundToInt() to 0f
        val offset = if (horizontal) 0f else (hit.line.lineTop + lineOffset).coerceIn(0f, hit.page.height)
        return hit.page.pageIndex to offset
    }
}

internal fun ScrollChapterLayout.captureReflowAnchor(page: Int, offset: Float): ReflowAnchor? {
    val position = visibleChapterPosition(this, page, offset) ?: return null
    val hit = findColumnAt(position)
    val relative = if (hit?.page?.pageIndex == page) offset - hit.line.lineTop else 0f
    return ReflowAnchor(chapterIndex, position, relative,
        (page.toFloat() / pages.lastIndex.coerceAtLeast(1)).coerceIn(0f, 1f), page == 0 && offset <= 0f)
}

/**
 * 取得当前视口锚点对应的章内字符坐标。
 *
 * 横向分页把 [viewportAnchorY] 传 0，保存当前页首；连续滚动传视口高度的 1/3，
 * 与恢复逻辑把目标字符放在上方 1/3 的算法互为逆运算，避免每次重开都向前漂几行。
 */
internal fun visibleChapterPosition(
    layout: ScrollChapterLayout,
    pageIndex: Int,
    pageOffset: Float,
    viewportAnchorY: Float = 0f,
): Int? {
    if (layout.pages.isEmpty()) return null

    var targetPageIndex = pageIndex.coerceIn(layout.pages.indices)
    var offsetInPage = pageOffset.coerceAtLeast(0f) + viewportAnchorY.coerceAtLeast(0f)

    // 连续滚动的锚点可能跨过当前排版页，先把它归一到真正承载该坐标的页。
    while (targetPageIndex < layout.pages.lastIndex) {
        val height = layout.pages[targetPageIndex].height.coerceAtLeast(0f)
        if (offsetInPage < height) break
        offsetInPage = (offsetInPage - height).coerceAtLeast(0f)
        targetPageIndex += 1
    }

    val page = layout.pages[targetPageIndex]
    val line = page.lines.firstOrNull { it.lineBottom > offsetInPage }
        ?: page.lines.lastOrNull()
    line?.let { return it.firstChapterPos.coerceAtLeast(0) }

    // 整页图片等页面可能没有文本行；取最近的可定位文本，避免把已有锚点误刷成 0。
    for (index in targetPageIndex + 1..layout.pages.lastIndex) {
        layout.pages[index].lines.firstOrNull()?.let {
            return it.firstChapterPos.coerceAtLeast(0)
        }
    }
    for (index in targetPageIndex - 1 downTo 0) {
        layout.pages[index].lines.lastOrNull()?.let {
            return it.firstChapterPos.coerceAtLeast(0)
        }
    }
    return null
}
