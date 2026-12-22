package com.morealm.app.ui.reader.renderer.scroll

import com.morealm.epub.render.LinkRange
import com.morealm.epub.render.ScrollChapterLayout
import com.morealm.epub.render.findColumnByPixel

/**
 * 链接命中的横向容差（dp）。约等于一个正文字的宽度。
 *
 * 取值权衡：再大就会把注号两侧的正文也算成"想点链接"，而点正文的语义是翻页；
 * 再小则对缩小的上标注号起不到作用。
 */
internal const val LINK_HIT_TOLERANCE_DP: Float = 10f

/**
 * 图片 tap/长按命中容差（[EpubImageHitTester]）。比链接容差略小：块图本身就按
 * 整个 slot 矩形算命中（够大），容差主要服务行内注号小图的热区放大。
 */
internal const val IMAGE_HIT_TOLERANCE_DP: Float = 8f

/**
 * 链接只响应文字附近的触摸。选区反查会吸附到最近一行的首尾字符，不能把该行两侧的
 * 翻页区域也判成链接。
 */
internal fun ScrollChapterLayout.linkNearPixel(
    x: Float,
    yInChapter: Float,
    tolerancePx: Float,
): LinkRange? {
    if (links.isEmpty()) return null
    val hit = findColumnByPixel(x, yInChapter) ?: return null
    var nearest: LinkRange? = null
    var distance = tolerancePx.coerceAtLeast(0f)
    for (column in hit.line.columns) {
        if (!column.isLink) continue
        val dx = maxOf(column.start - x, x - column.end, 0f)
        if (dx > distance) continue
        val link = linkAt(column.chapterPosition) ?: continue
        if (dx == 0f) return link
        nearest = link
        distance = dx
    }
    return nearest
}
