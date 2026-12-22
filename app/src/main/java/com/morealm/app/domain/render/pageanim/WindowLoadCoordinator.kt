package com.morealm.app.domain.render.pageanim

import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.reader.runtime.ArtifactLoader
import com.morealm.app.domain.reader.runtime.EnsureResult
import com.morealm.app.domain.reader.runtime.ReaderRuntimeAdapter
import com.morealm.app.domain.reader.runtime.ReaderWindowStore
import com.morealm.app.domain.reader.runtime.WindowEntry
import com.morealm.app.ui.reader.renderer.scroll.ScrollCanvasReaderState
import com.morealm.epub.render.ScrollChapterLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * 窗口加载协调器 —— 把 [ReaderWindowStore] 的 ensure/complete/fail 编排为实际的协程
 * 加载，并把完成结果投影进 [ScrollCanvasReaderState]。
 *
 * 并发去重 = store 的 `Loading(requestId)`（仅 Started 才起 Job）。[activeLoads] 只做
 * 失效时取消用的记账，不做 join。仅主线程访问（scope 是主线程 rememberCoroutineScope，
 * loader 内部自切 IO/Default）。
 */
internal class WindowLoadCoordinator(
    private val store: ReaderWindowStore,
    private val state: ScrollCanvasReaderState,
    private val scope: CoroutineScope,
    private val bookId: String,
) {
    /** 每次重组由 SideEffect 刷新：engine 重建 → 新 loader 实例（换代判定靠引用比较）。 */
    var loader: ArtifactLoader? = null
        private set
    var contentVersion: Long = 0L

    /**
     * loader 换代入口（SideEffect 每次重组调用，引用相同为 no-op）。
     *
     * 换代时若有旧 loader 的在飞加载，立刻取消并清 store —— 否则旧 engine 的排版
     * 会白跑到终点线才被 [launchLoad] 的引用比较作废再重派（进阅读器 / 进程死亡
     * 恢复时首帧 engine 与实测尺寸 engine 不同，cur 章整整多排一遍的根因）。
     * 重派不在这里做：load effect 以 engine 为 key，换代后必然重跑并 requestLoad。
     */
    fun updateLoader(newLoader: ArtifactLoader) {
        val old = loader
        loader = newLoader
        if (old != null && old !== newLoader && activeLoads.isNotEmpty()) {
            AppLog.info("PageLevelCore", "loader superseded with ${activeLoads.size} in-flight -> cancel & reload")
            invalidateAll()
        }
    }

    /** cur 章排版就绪回调（reflow 锚点恢复 / 跨章 reset 在这里做，由 composable 注入）。 */
    var onCurrentReady: (ScrollChapterLayout) -> Unit = {}

    private val activeLoads = mutableMapOf<Long, Job>()

    fun alignCurrent(chapterIndex: Int) {
        val unit = ReaderRuntimeAdapter.unitIdForChapter(chapterIndex)
        if (store.currentId != unit) {
            store.moveTo(
                unit,
                previous = (chapterIndex - 1).takeIf { it >= 0 }
                    ?.let(ReaderRuntimeAdapter::unitIdForChapter),
                next = (chapterIndex + 1).takeIf { it < state.chapterCount }
                    ?.let(ReaderRuntimeAdapter::unitIdForChapter),
            )
        }
        // 相邻提交也可能已由 ReaderSession 移动窗口，此时不走上面的 moveTo。
        cancelStaleLoads()
    }

    private fun cancelStaleLoads() {
        if (activeLoads.isEmpty()) return
        val window = store.snapshot
        val previous = (window.previousEntry as? WindowEntry.Loading)?.requestId
        val current = (window.currentEntry as? WindowEntry.Loading)?.requestId
        val next = (window.nextEntry as? WindowEntry.Loading)?.requestId
        // 先快照再取消；主线程立即执行的 finally 可能同步删除记账条目。
        val stale = activeLoads.keys.filter { it != previous && it != current && it != next }
        for (id in stale) activeLoads.remove(id)?.cancel()
    }

    fun requestLoad(chapterIndex: Int) {
        if (chapterIndex < 0) return
        val loader = this.loader ?: return
        val unit = ReaderRuntimeAdapter.unitIdForChapter(chapterIndex)
        // 窗口外的单元不加载（窗口移动后过期的重派请求在此自然消失）
        val window = store.snapshot
        if (unit != window.previous && unit != window.current && unit != window.next) return
        when (val result = store.ensure(unit)) {
            is EnsureResult.Started -> launchLoad(chapterIndex, result.requestId, loader)
            // Loading 但无对应 Job：请求由 session.prepare 等旁路 start、无人加载 → 收养
            is EnsureResult.Loading ->
                if (activeLoads[result.requestId] == null) launchLoad(chapterIndex, result.requestId, loader)
            is EnsureResult.Ready -> result.artifact.sourceLayout?.let { deliver(chapterIndex, it) }
            EnsureResult.OutsideWindow -> {
                // The window changed after the caller selected this chapter.
                // The request is stale; no job or projection may be created for it.
            }
        }
    }

    /** cur 就绪后调用：对齐邻窗 + 预载缺失的 prev/next。 */
    fun ensureNeighbors(chapterIndex: Int) {
        if (chapterIndex != state.currentChapterIndex) return
        val prevIdx = (chapterIndex - 1).takeIf { it >= 0 }
        val nextIdx = (chapterIndex + 1).takeIf { it < state.chapterCount }
        store.setNeighbors(
            previous = prevIdx?.let(ReaderRuntimeAdapter::unitIdForChapter),
            next = nextIdx?.let(ReaderRuntimeAdapter::unitIdForChapter),
        )
        cancelStaleLoads()
        if (prevIdx != null) requestLoad(prevIdx)
        if (nextIdx != null) requestLoad(nextIdx)
    }

    /** engine / contentVersion 换代：取消在飞加载 + 清空 store 条目（投影由调用方清）。 */
    fun invalidateAll() {
        val jobs = activeLoads.values.toList()
        activeLoads.clear()
        store.invalidateAll()
        jobs.forEach { it.cancel() }
    }

    private fun launchLoad(chapterIndex: Int, requestId: Long, loader: ArtifactLoader) {
        val unit = ReaderRuntimeAdapter.unitIdForChapter(chapterIndex)
        val version = contentVersion
        // 先登记再启动，避免立即完成的协程在 finally 后又被写回 activeLoads。
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val layout = loader.load(chapterIndex)
                // ArtifactLoader propagates cancellation, but a cancellation
                // can race with its final return.  Re-check before this job is
                // allowed to claim/publish the request's result.
                currentCoroutineContext().ensureActive()
                if (loader !== this@WindowLoadCoordinator.loader) {
                    // engine 已换代：本结果按旧参数排版，作废并用新 loader 重派
                    // （requestLoad 对 Failed 条目会重启新请求；窗口已移走则直接 no-op）。
                    store.fail(unit, requestId, "engine superseded")
                    requestLoad(chapterIndex)
                    return@launch
                }
                if (layout == null) {
                    currentCoroutineContext().ensureActive()
                    store.fail(unit, requestId, "chapter $chapterIndex load failed")
                    if (chapterIndex == state.currentChapterIndex) {
                        AppLog.warn("PageLevelCore", "cur NULL idx=$chapterIndex")
                    }
                } else {
                    val artifact = ReaderRuntimeAdapter.artifactFrom(bookId, layout, version)
                    currentCoroutineContext().ensureActive()
                    if (store.complete(unit, requestId, artifact)) {
                        // deliver 会再次对齐窗口。已完成请求不再是需要取消的预读。
                        activeLoads.remove(requestId)
                        deliver(chapterIndex, layout)
                    }
                }
            } catch (cancelled: CancellationException) {
                // Clear only this request.  If navigation has evicted the unit,
                // or another load already owns it, cancel() deliberately returns
                // false and preserves the newer window state.
                store.cancel(unit, requestId)
                throw cancelled
            } finally {
                activeLoads.remove(requestId)
            }
        }
        activeLoads[requestId] = job
        job.start()
    }

    private fun deliver(chapterIndex: Int, layout: ScrollChapterLayout) {
        val curIdx = state.currentChapterIndex
        when (chapterIndex) {
            curIdx -> {
                if (state.currentChapter?.chapterIndex != chapterIndex) onCurrentReady(layout)
                ensureNeighbors(curIdx)
            }
            curIdx - 1 -> state.prevChapter = layout
            curIdx + 1 -> state.nextChapter = layout
            // 其余：窗口已移走的过期结果 —— store.complete 已被 requestId 门控拒绝，不会到这
        }
    }
}
