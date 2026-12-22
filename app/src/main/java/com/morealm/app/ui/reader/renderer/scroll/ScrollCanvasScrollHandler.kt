package com.morealm.app.ui.reader.renderer.scroll

/**
 * **Soft fix B** SHIFT-NEXT-FAIL 时允许 pageOffset 越界的 buffer 像素数。某 EPUB 短章节
 * (totalHeight=868px) 滚到末时 next 还在异步加载（~550ms），hard clamp 让 user 感觉
 * 卡死。soft clamp 允许越界 200px，next ready 后由 ScrollCanvasReaderHost 的
 * LaunchedEffect auto-snap 触发 moveToNext。
 */
internal const val BUFFER_NEXT_PX = 200f

/**
 * page-level 滚动 delta 应用 —— Phase 4+ 唯一路径（旧 chapter-level applyScrollDelta
 * 已删除，原 137 行的 D 方案 allowSwap 守门 + DIAG 探针 + chapter swap 同步逻辑
 * 全部由 [com.morealm.app.domain.render.layout.ScrollPageFactory] 接管）。
 *
 * 抽出纯函数便于单测 —— 不依赖 Compose UI。由 [ScrollCanvasRenderer] 的
 * detectVerticalDragGestures + AnimationState.animateDecay 内逐帧调用。
 */

/**
 * **page-level 滚动 delta 应用**。
 *
 * 与 chapter-level 旧路径的关键差异：
 * - swap 粒度从 chapter 降到 **page**（约 1800px / 1 viewport）
 * - 跨章不由本函数直接处理；由 [com.morealm.app.domain.render.layout.ScrollPageFactory]
 *   的 moveToNext / moveToPrev 内部通过 chapterShiftCallback 触发
 *   [ScrollCanvasReaderState.swapToNext] / [ScrollCanvasReaderState.swapToPrev]
 * - **单次调用按实际距离连续跨 page**（用户决策 2026-10-30，取代 05-19「最多跨 1 page」）：
 *   章末短页上一帧 delta 常超过页高，截断会丢距离、快速滑动在章界处顿挫。
 *
 * ── pageOffset 范围 ──
 *
 * `[0f, curPage.height]`（正值约定）：
 * - `pageOffset += -delta`（dragAmount > 0 向下滑视口看上方 → pageOffset 减小）
 * - 越界 ≥ curPage.height → 触发 moveToNext + pageOffset -= 旧 pageH
 * - 越界 < 0 → 触发 moveToPrev + pageOffset += 新 pageH（来自 prev page）
 *
 * ── 单次跨 1 page 的 clamp 策略 ──
 *
 * 1. 向下越界后若 moveToNext 成功，新 pageOffset 仍 ≥ 新 curPage.height（即"想跨 2 page"），
 *    强制 clamp 到新 pageH（page 末贴视口顶，准备下帧再跨）
 * 2. 向上越界后若 moveToPrev 成功，新 pageOffset 仍 < 0（即"想跨 2 page 向上"），
 *    强制 clamp 到 0
 * 3. moveToNext/Prev 失败（末章末页 / 首章首页 / 加载中）→ clamp 到 pageH / 0
 *
 * @param state Compose state-backed 阅读器状态（pageOffset 高频写）
 * @param factory page 序列管理器（已注入 dataSource = state）
 * @param delta Compose `Modifier.scrollable` 或 detectVerticalDragGestures 原始 dragAmount
 * @return 已消费的 delta（始终返回入参 delta，完全消费）
 */
internal fun applyPageScrollDelta(
    state: ScrollCanvasReaderState,
    factory: com.morealm.app.domain.render.layout.ScrollPageFactory,
    delta: Float,
): Float {
    if (factory.curPage.height <= 0f) {
        // 无效 page（EMPTY_PAGE / dataSource 加载中）：consume 但不动 offset
        return delta
    }
    val pageOffBefore = state.pageOffset
    val chIdxBefore = state.currentChapterIndex
    state.pageOffset -= delta

    // 向下越界：逐页前进直到 offset 落回当前页内
    while (state.pageOffset >= factory.curPage.height) {
        val curPageH = factory.curPage.height
        if (!factory.moveToNext()) {
            // next 未就绪时 soft clamp（Soft fix B，见 BUFFER_NEXT_PX）；末章 hard clamp
            val hasNext = state.hasNextChapter()
            state.pageOffset = if (hasNext) {
                state.pageOffset.coerceAtMost(curPageH + BUFFER_NEXT_PX)
            } else {
                curPageH
            }
            com.morealm.app.core.log.AppLog.info(
                "SwapDiag",
                "[SHIFT-NEXT-FAIL] delta=$delta pageOff=$pageOffBefore→${state.pageOffset} " +
                    "pageIdx=${factory.pageIndex} curPageH=$curPageH hasNext=$hasNext nextNull=${state.nextChapter == null}",
            )
            break
        }
        state.pageOffset -= curPageH
        // 空页（高 0）无法承载 offset，继续前进；越界由下一轮判定
        if (factory.curPage.height <= 0f) break
    }

    // 向上越界：逐页后退直到 offset 非负
    while (state.pageOffset < 0f) {
        if (!factory.moveToPrev()) {
            state.pageOffset = 0f
            com.morealm.app.core.log.AppLog.info(
                "SwapDiag",
                "[SHIFT-PREV-FAIL] delta=$delta pageOff=$pageOffBefore→0 pageIdx=${factory.pageIndex} " +
                    "hasPrev=${state.hasPrevChapter()} prevNull=${state.prevChapter == null}",
            )
            break
        }
        state.pageOffset += factory.curPage.height
    }

    if (state.currentChapterIndex != chIdxBefore) {
        com.morealm.app.core.log.AppLog.info(
            "SwapDiag",
            "[SHIFT] delta=$delta pageOff=$pageOffBefore→${state.pageOffset} chIdx=$chIdxBefore→${state.currentChapterIndex}",
        )
    }
    return delta
}
