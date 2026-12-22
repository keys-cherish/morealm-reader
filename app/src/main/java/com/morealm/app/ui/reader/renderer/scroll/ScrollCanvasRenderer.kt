package com.morealm.app.ui.reader.renderer.scroll

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.morealm.epub.render.ScrollPage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Constraints
import com.morealm.app.domain.render.layout.ScrollHighlightDrawSpec
import com.morealm.app.domain.render.layout.ScrollPageFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 滚动 Canvas 阅读器 UI 入口 —— **page-level 动态 pane**：从 curPage 起铺满视口，短页连续时不露空。
 *
 * ── 与重构前 chapter-level 版本的核心差异 ──
 *
 * |             | chapter-level (重构前)              | page-level (本版本)              |
 * | ---         | ---                                 | ---                              |
 * | 滚动单元    | chapter (~22000px)                  | **page (~1800px)**               |
 * | 三块面板    | prev/cur/next 章                    | curPage/nextPage/nextPlusPage    |
 * | measure 上限| chapter.totalHeight cap 130k 防崩 | page.height < 18-bit 自然 OK    |
 * | swap 频率   | 每次跨章必触发                       | 仅 page 跨章 boundary 才触发     |
 * | 跨章        | applyScrollDelta 直接处理            | 由 factory.moveToNext/Prev 触发  |
 * | 视口剔除    | ChapterPaneCanvas 内按 page 剔除    | 不需要（每个 pane = 单 page）     |
 *
 * ── 手势模型（保留 D 方案的自实现 drag + fling 路径）──
 *
 * detectVerticalDragGestures + AnimationState.animateDecay + rememberSplineBasedDecay。
 * 调用 [applyPageScrollDelta] 替代旧 [applyScrollDelta]：
 * - delta 改写 state.pageOffset 而非 state.pixelOffset
 * - 单帧按实际距离连续跨 page（不丢距离）
 * - 跨章在 factory.moveToNext/Prev 内通过 chapterShiftCallback 触发 state.swapToNext/Prev
 *   → drag 期 "allowSwap 守门 / dragSwapsConsumed / DIAG 探针" 全部不需要
 *
 * @param state 持久状态（章节 layout + pageOffset + currentChapterIndex）
 * @param pageFactory page 序列管理器（已注入 state 作为 DataSource）
 * @param curPageHighlightSpecs 当前 page 已投影的高亮 spec（rects 是 page-relative）
 * @param nextPageHighlightSpecs 下一 page 已投影的高亮 spec
 * @param nextPlusPageHighlightSpecs 下下 page 已投影的高亮 spec
 * @param curPageBookmarkCps 当前 page 内的书签 cp 列表
 * @param onChapterShift factory swap 后回调（delta=±1，Host 异步加载新远端章 + persist 进度）
 */
@Composable
fun ScrollCanvasRenderer(
    state: ScrollCanvasReaderState,
    pageFactory: ScrollPageFactory,
    contentPaint: android.text.TextPaint,
    titlePaint: android.text.TextPaint,
    chapterNumPaint: android.text.TextPaint,
    /** 跳转后呼吸高亮（命中 curPage chapterIndex 时透传给 cur PagePane）。 */
    revealHighlight: com.morealm.app.ui.reader.renderer.RevealHighlight? = null,
    /** 搜索高亮命中章 idx；与 curPage.chapterIndex 不一致时不画 */
    searchHighlightChapterIndex: Int = -1,
    searchHighlightCpRange: IntRange = IntRange.EMPTY,
    searchHighlightArgb: Int = 0x55FFFF00.toInt(),
    /** 选区命中章 idx；与 curPage.chapterIndex 不一致时不画选区背景 */
    selectionChapterIndex: Int = -1,
    selectionCpRange: IntRange = IntRange.EMPTY,
    selectionArgb: Int = 0x4D5B6CFE.toInt(),
    /** 每个可见 page 的高亮 spec（Host 按 page 投影）。 */
    highlightSpecsFor: (ScrollPage) -> List<ScrollHighlightDrawSpec> = { emptyList() },
    /** 每个可见 page 内的书签 cp。 */
    bookmarkCpsFor: (ScrollPage) -> List<Int> = { emptyList() },
    /** 下一章仍在加载时，内容不足一屏处显示的占位文字颜色。 */
    placeholderArgb: Int = 0x80808080.toInt(),
    /** 顶 / 底完全擦除高度（px）：页眉 / 页脚所占区域，正文滑入即隐去；<=0 无擦除。 */
    topFadePx: Float = 0f,
    bottomFadePx: Float = 0f,
    /** 擦除区内缘的柔和过渡长度（px）；无擦除区时作为整段羽化高度。 */
    fadeSoftPx: Float = 0f,
    /** 阅读器纯色背景 argb；透传给 PagePaneCanvas 做夜间装饰底色自适应。 */
    readerBgArgb: Int = 0xFFFFFFFF.toInt(),
    modifier: Modifier = Modifier,
    onChapterShift: (delta: Int) -> Unit = {},
    onTapCenter: () -> Unit = {},
    /**
     * tap (xInView, yInView) 回调 —— Host 内做 tap-on-highlight 命中判定。
     * 返回 true 表示已消费（如弹了 highlight 菜单），false 表示放过 → 调 onTapCenter。
     */
    onTap: (androidx.compose.ui.geometry.Offset) -> Boolean = { false },
    /** 长按 (xInView, yInView) 触发回调 —— Host 内做选区命中。 */
    onLongPress: (androidx.compose.ui.geometry.Offset) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val flingDecay = rememberSplineBasedDecay<Float>()
    val velocityTracker = remember { VelocityTracker() }
    var flingJob by remember { mutableStateOf<Job?>(null) }

    val onChapterShiftUpdated by rememberUpdatedState(onChapterShift)
    val onTapCenterUpdated by rememberUpdatedState(onTapCenter)
    val onTapUpdated by rememberUpdatedState(onTap)
    val onLongPressUpdated by rememberUpdatedState(onLongPress)

    var viewportHeightPx by remember { mutableIntStateOf(0) }
    // 铺满视口需要的页数：只在数量变化时重组，滚动本身仍只触发 placement
    val visibleCount by remember(pageFactory) {
        derivedStateOf {
            pageFactory.visiblePageCount(state.pageOffset + viewportHeightPx.coerceAtLeast(1))
        }
    }

    Layout(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { viewportHeightPx = it.height }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val soft = if (fadeSoftPx > 0f) fadeSoftPx else size.height * 0.05f
                val topFade = topFadePx.coerceAtLeast(0f) + soft
                val bottomFade = bottomFadePx.coerceAtLeast(0f) + soft
                val topSolid = topFadePx.coerceAtLeast(0f) / topFade
                val bottomSolid = bottomFadePx.coerceAtLeast(0f) / bottomFade
                drawRect(
                    brush = Brush.verticalGradient(
                        0f to Color.Black,
                        topSolid to Color.Black,
                        1f to Color.Transparent,
                        startY = 0f,
                        endY = topFade,
                    ),
                    blendMode = BlendMode.DstOut,
                )
                drawRect(
                    brush = Brush.verticalGradient(
                        0f to Color.Transparent,
                        1f - bottomSolid to Color.Black,
                        1f to Color.Black,
                        startY = size.height - bottomFade,
                        endY = size.height,
                    ),
                    blendMode = BlendMode.DstOut,
                )
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { offset ->
                        val consumed = onTapUpdated(offset)
                        if (!consumed) onTapCenterUpdated()
                    },
                    onLongPress = { offset -> onLongPressUpdated(offset) },
                )
            }
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = {
                        flingJob?.cancel()
                        flingJob = null
                        velocityTracker.resetTracking()
                    },
                    onVerticalDrag = { change, dragAmount ->
                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                        // page-level scroll delta；跨章由 factory 内部 chapterShiftCallback 触发
                        // state.swapToNext/Prev，外部 onChapterShift 回调通知 Host 异步加载新远端章。
                        val beforeChIdx = state.currentChapterIndex
                        applyPageScrollDelta(state, pageFactory, dragAmount)
                        if (state.currentChapterIndex != beforeChIdx) {
                            onChapterShiftUpdated(state.currentChapterIndex - beforeChIdx)
                        }
                        change.consume()
                    },
                    onDragEnd = {
                        val flingVelocity = velocityTracker.calculateVelocity().y
                        flingJob?.cancel()
                        flingJob = scope.launch {
                            try {
                                var lastValue = 0f
                                AnimationState(
                                    initialValue = 0f,
                                    initialVelocity = flingVelocity,
                                ).animateDecay(flingDecay) {
                                    val frameDelta = value - lastValue
                                    lastValue = value
                                    val beforeChIdx = state.currentChapterIndex
                                    applyPageScrollDelta(state, pageFactory, frameDelta)
                                    if (state.currentChapterIndex != beforeChIdx) {
                                        onChapterShiftUpdated(state.currentChapterIndex - beforeChIdx)
                                    }
                                }
                            } catch (_: CancellationException) {
                                // fling 被新 drag 打断，正常
                            }
                        }
                    },
                    onDragCancel = {
                        velocityTracker.resetTracking()
                    },
                )
            },
        content = {
            val pages = pageFactory.pagesFromCurrent(visibleCount)
            for (page in pages) {
                key(page.chapterIndex, page.pageIndex) {
                    val layoutForPage = if (page.chapterIndex == state.currentChapter?.chapterIndex) {
                        state.currentChapter
                    } else state.nextChapter
                    PagePaneCanvas(
                        page = page,
                        chapterViewWidth = layoutForPage?.viewWidth ?: 1080,
                        chapterPaddingLeft = layoutForPage?.paddingLeft ?: 0,
                        backgroundViewportHeight = viewportHeightPx.takeIf { it > 0 }?.toFloat(),
                        continuousEpubBackground = true,
                        contentPaint = contentPaint,
                        titlePaint = titlePaint,
                        chapterNumPaint = chapterNumPaint,
                        highlightSpecs = highlightSpecsFor(page),
                        bookmarkCps = bookmarkCpsFor(page),
                        revealHighlight = revealHighlight?.takeIf { it.chapterIndex == page.chapterIndex },
                        searchHighlightCpRange = if (searchHighlightChapterIndex == page.chapterIndex) searchHighlightCpRange else IntRange.EMPTY,
                        searchHighlightArgb = searchHighlightArgb,
                        selectionCpRange = if (selectionChapterIndex == page.chapterIndex) selectionCpRange else IntRange.EMPTY,
                        selectionArgb = selectionArgb,
                        readerBgArgb = readerBgArgb,
                    )
                }
            }
            // 末尾占位：下一章在加载（网络书取章 / 排版中）时填补不足一屏的空白
            if (state.hasNextChapter() && state.nextChapter == null) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                    Text(
                        text = "下一章加载中…",
                        color = Color(placeholderArgb),
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 48.dp),
                    )
                }
            }
        },
    ) { measurables, constraints ->
        val viewWidth = constraints.maxWidth
        val viewHeight = constraints.maxHeight
        val pages = pageFactory.pagesFromCurrent(visibleCount)
        val placeables = measurables.mapIndexed { index, measurable ->
            val h = pages.getOrNull(index)?.height?.toInt() ?: viewHeight
            measurable.measure(Constraints.fixed(width = viewWidth, height = h.coerceAtLeast(1)))
        }
        layout(viewWidth, viewHeight) {
            // placement-only state read：pageOffset 高频变化只触发 Placement
            var y = -state.pageOffset.toInt()
            for (placeable in placeables) {
                placeable.placeRelative(0, y)
                y += placeable.height
            }
        }
    }
}
