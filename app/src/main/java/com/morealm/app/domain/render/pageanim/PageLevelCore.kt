package com.morealm.app.domain.render.pageanim

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.reader.runtime.ArtifactLoader
import com.morealm.app.domain.reader.runtime.ContentAnchor
import com.morealm.app.domain.reader.runtime.ReaderRuntimeAdapter
import com.morealm.app.domain.reader.runtime.ReaderSession
import com.morealm.app.domain.reader.runtime.ReaderWindowStore
import com.morealm.app.domain.reader.runtime.WindowEntry
import com.morealm.app.domain.reader.scroll.ScrollChapterContent
import com.morealm.epub.render.ScrollChapterLayout
import com.morealm.epub.render.ScrollLayoutEngine
import com.morealm.app.domain.render.layout.ReflowAnchor
import com.morealm.app.domain.render.layout.ScrollPageFactory
import com.morealm.app.domain.render.layout.captureReflowAnchor
import com.morealm.app.ui.reader.renderer.scroll.ScrollCanvasReaderState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * page-level 阅读器各 Host 共享 core —— 参照实现 ReadView + TextPageFactory 模型在
 * MoRealm V2 Compose 下的等价实现。
 *
 * ## 设计动机
 *
 * 参照实现 ReadView 是单一 FrameLayout 实例，6 种 PageDelegate (CoverPageDelegate /
 * SlidePageDelegate / SimulationPageDelegate / ScrollPageDelegate / NoAnimPageDelegate)
 * 可热切换。**共享**：state (ReadBook 单例) + pageFactory + 章节加载 + 长按选区 +
 * 手势接收。**独立**：各 Delegate 只 own 动画绘制 + drag 偏移 + fling settle。
 *
 * ## 真源结构（Phase 1 runtime 真源化后）
 *
 * 章节窗口/加载/去重的真源在 `domain/reader/runtime/`：
 * - [ReaderWindowStore]：三窗口条目 + `Loading(requestId)` 幂等门控（并发去重靠它，
 *   不再有 inflight ConcurrentHashMap 防御层）。
 * - [ArtifactLoader]：fetch → 排版 → 背景专页展开 的唯一加载路径。
 * - [WindowLoadCoordinator]：把 ensure/complete/fail 编排成协程加载，并把结果投影进
 *   [ScrollCanvasReaderState]（投影层，Compose 订阅面）。
 * - [ReaderSession]：导航事务（Host 的跨章 commit 走 prepare/commit）。
 *
 * | 抽到 core                 | 留各 Host                                |
 * | ---                      | ---                                      |
 * | store/session/加载编排    | engine + paint 派生（各 Host 自管）       |
 * | chapterCount 同步         | JUMP / restoreProgress（语义各模式不同） |
 * | restoreToken → setExternal | TTS 段跟随 / 进度上报                |
 * | snapshotFlow 通知 VM      | 选区 Overlay / InfoBar / Renderer 调用   |
 * | styleSignature/版本失效   |                                          |
 * | cur 加载 + prev/next 预载 |                                          |
 *
 * @see com.morealm.app.ui.reader.renderer.scroll.ScrollCanvasReaderHost SCROLL 调用方
 */
class PageLevelCoreHandle internal constructor(
    val state: ScrollCanvasReaderState,
    val pageFactory: ScrollPageFactory,
    val windowStore: ReaderWindowStore,
    val session: ReaderSession,
    /** 用户正在读的章：滚动模式取阅读线所在章，翻页模式等于窗口中心章。 */
    val visibleChapterIndex: androidx.compose.runtime.State<Int>,
)

/**
 * 创建 page-level 共享 core + 启动其 effect。返回 handle 含 state + factory + runtime。
 *
 * 调用方负责自己的 engine 实例（含 paint / padding / 排版参数），通过 [engine] 透传给
 * core 内 章节加载 + styleSignature 失效 effect 使用。
 *
 * @param bookId runtime LayoutKey 用的书 id
 * @param currentChapterIndex 外部 prop：用户当前章 idx（来自 ViewModel）
 * @param chapterCount 全书章节总数
 * @param restoreToken 外部跳章 token（loadChapter / seekProgressInPlace 换新值，0 = 无跳转）
 * @param onChapterIndexChange page-level swap 后通知 VM 的回调（debounce 150ms）。
 *   caller 应用轻量 API（不 trigger restoreToken / 不重 load chapter），避免反向 propagate race。
 * @param loadChapterContent 章节内容加载 lambda（caller 注入，通常走 ViewModel.fetchAndPrepareChapter）
 * @param engine 排版引擎实例（caller 自己创建并传入）。styleSignature 变化时清 state 的 prev/cur/next chapter 触发重排
 */
@OptIn(FlowPreview::class)
@Composable
fun rememberPageLevelCore(
    bookId: String,
    currentChapterIndex: Int,
    chapterCount: Int,
    /**
     * 当前正文发布版本。它与 restoreToken 分离：restoreToken 只负责定位；本值变化才重排。
     */
    contentVersion: Long,
    restoreToken: Long,
    /** 一次性恢复命令的目标章；普通翻页更新 currentChapterIndex，不重发命令。 */
    restoreChapterIndex: Int = currentChapterIndex,
    onChapterIndexChange: (Int) -> Unit,
    loadChapterContent: suspend (Int) -> ScrollChapterContent?,
    engine: ScrollLayoutEngine,
    /**
     * true = 横向翻页（COVER/SLIDE/NONE，整页瞬切，pageOffset 恒 0）；false = 垂直滚动
     * （pageOffset 是页内纵向偏移）。仅影响同章 reflow 恢复时 pageOffset 的设法：横向
     * 恢复到含锚点的整页（offset=0），垂直恢复到锚点行的页内 Y。详见 reflow restore 处。
     */
    horizontalPaged: Boolean = false,
    /**
     * false = Host 的排版输入还没定稿（首帧组合时 onSizeChanged 实测尺寸 / 系统栏 inset
     * 尚未到位，engine 是注定被换代的临时实例）。此时不派发加载 —— 否则临时 engine 的
     * 排版白跑一整遍（1s+ 量级）才被换代作废重排，是进阅读器 / 进程死亡恢复白屏时长
     * 翻倍的根因。true 后 load effect 正常派发；后续 engine 再换代由
     * [WindowLoadCoordinator.updateLoader] 的在飞取消兜底。
     */
    layoutInputsSettled: Boolean = true,
    /** 阅读线在视口内的 Y（垂直滚动传入）；null = 翻页模式，可见章恒等于窗口中心章。 */
    readingLineY: Float? = null,
): PageLevelCoreHandle {
    val state = remember { ScrollCanvasReaderState(initialChapterIndex = restoreChapterIndex) }
    // 连续切换字号时保留最初的锚点；用户翻页或在同页内继续滚动后再采样。
    var reflowAnchor by remember(bookId) { mutableStateOf<ReflowAnchor?>(null) }
    var settledPosition by remember(bookId) { mutableStateOf<Pair<Int, Float>?>(null) }
    var appliedContentVersion by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    // contentVersion 上次被记账时对应的章 idx —— 区分「同章正文重发布」（TTX 缩进烘录 /
    // 替换规则 / 简繁转换，必须整窗失效重排）与「普通跨章导航」（loadChapter 每次都换
    // nanoTime，但正文没变，失效会把预载好的三章窗口全炸掉 → 按钮「下一章」黑/白屏闪）。
    var appliedContentChapter by remember { mutableIntStateOf(-1) }
    // 已消费的外部跳章 token（每个 token 至多触发一次 setExternalChapterIndex，防振荡）。
    var appliedExternalJumpToken by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    val pageFactory = remember(state) {
        ScrollPageFactory(
            dataSource = state,
            chapterShiftCallback = { delta ->
                if (delta == +1) state.swapToNext() else state.swapToPrev()
            },
        )
    }

    val windowStore = remember(bookId) {
        ReaderWindowStore(ReaderRuntimeAdapter.unitIdForChapter(restoreChapterIndex))
    }
    val session = remember(windowStore) {
        ReaderSession(
            windowStore = windowStore,
            firstAnchorFor = { unitId -> ContentAnchor(unitId, 0) },
            lastAnchorFor = { unitId ->
                val window = windowStore.snapshot
                val entry = when (unitId) {
                    window.previous -> window.previousEntry
                    window.current -> window.currentEntry
                    window.next -> window.nextEntry
                    else -> WindowEntry.Empty
                }
                val lastOffset = (entry as? WindowEntry.Ready)
                    ?.artifact?.anchorIndex?.characterOffsets?.lastOrNull() ?: 0
                ContentAnchor(unitId, lastOffset)
            },
        )
    }
    val coroScope = rememberCoroutineScope()
    val coordinator = remember(windowStore, state) {
        WindowLoadCoordinator(windowStore, state, coroScope, bookId)
    }
    val loadChapterContentLatest by rememberUpdatedState(loadChapterContent)
    val loader = remember(engine) {
        ArtifactLoader({ idx -> loadChapterContentLatest(idx) }, engine)
    }

    // cur 章排版就绪：写投影 + reflow 锚点恢复 / 跨章 reset。
    fun applyCurrentLayout(layout: ScrollChapterLayout) {
        state.currentChapter = layout
        // 跨章 load 完毕：reset pageFactory.pageIndex + state.pageOffset 到章首 0。
        // V2 swap 路径 (ScrollPageFactory.moveToNext/Prev) 自身已 reset pageIndex；
        // 本路径专门处理 loadChapter / setExternalChapterIndex 跨章后 factory
        // 没人 reset 的 case —— 旧 pageIndex 若越界新 layout（如章 8 pageIndex=38
        // 切到只有 1 page 的章 0）→ curPage = EMPTY_PAGE → curPageH = 0 →
        // applyPageScrollDelta consume + 不动 = 卡死无法滑动 (P0 fix 2026-05-24).
        // Slider 拖动 in-place seek 的 restoreToken JUMP 路径会在 Host 层下一帧
        // 覆盖 pageIndex / pageOffset 到目标 progress（cp>0 或 prog>0 时），无副作用。
        val oldPageIdx = pageFactory.pageIndex
        val anchor = reflowAnchor
        if (anchor != null && anchor.chapterIndex == layout.chapterIndex) {
            val target = anchor.resolve(layout, horizontalPaged)
            settledPosition = target
            pageFactory.moveToPage(target.first)
            state.pageOffset = target.second
            AppLog.info("PageLevelCore", "  reflow restore cp=${anchor.position} → page=${target.first} off=${target.second}")
        } else if (oldPageIdx != 0 || state.pageOffset != 0f) {
            pageFactory.moveToPage(0)
            state.pageOffset = 0f
            AppLog.info("PageLevelCore", "  cross-ch reset pageIndex $oldPageIdx → 0, pageOffset → 0")
        }
        AppLog.info("PageLevelCore", "  cur READY pages=${layout.pages.size} totalH=${layout.totalHeight}")
    }

    SideEffect {
        coordinator.updateLoader(loader)
        coordinator.contentVersion = contentVersion
        coordinator.onCurrentReady = ::applyCurrentLayout
    }

    // chapterCount 同步（独立 effect，不参与 setExternal 决策）
    LaunchedEffect(chapterCount) {
        state.chapterCount = chapterCount
    }

    // token 和目标章同源，避免把新命令与旧的 currentChapterIndex 拼成第 0 章。
    // 即使当前已在目标章也消费 token；之后普通翻页的回报不再反向触发旧命令。
    LaunchedEffect(restoreToken, restoreChapterIndex) {
        if (restoreToken == 0L || restoreToken == appliedExternalJumpToken) return@LaunchedEffect
        appliedExternalJumpToken = restoreToken
        if (state.currentChapterIndex != restoreChapterIndex) {
            AppLog.info(
                "PageLevelCore",
                "[external jump] idx ${state.currentChapterIndex} → $restoreChapterIndex (token=$restoreToken)",
            )
            val reusedLayout = state.setExternalChapterIndex(restoreChapterIndex)
            if (reusedLayout) {
                // 邻章复用：layout 已就绪但 pageIndex 还是旧章的，立刻归零防越界
                // （EMPTY_PAGE 卡死，P0 2026-05-24）。Host 的 JUMP 随后按 cp/progress
                // 精确定位（按钮/目录跳转本就是章头语义，0 即终值）。
                pageFactory.moveToPage(0)
            }
        }
    }

    // page-level swap → 节流通知 VM。fling 期快速跨多章只触发最后一次。
    val onChapterIndexChangeUpdated by rememberUpdatedState(onChapterIndexChange)
    val readingLineYUpdated by rememberUpdatedState(readingLineY)
    val visibleChapterIndex = remember(state, pageFactory) {
        androidx.compose.runtime.derivedStateOf {
            readingLineYUpdated
                ?.let { pageFactory.readingLine(state.pageOffset, it)?.layout?.chapterIndex }
                ?: state.currentChapterIndex
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { visibleChapterIndex.value }
            .distinctUntilChanged()
            .debounce(150L)
            .collect {
                onChapterIndexChangeUpdated(it)
            }
    }

    LaunchedEffect(state, pageFactory) {
        snapshotFlow {
            val anchor = reflowAnchor ?: return@snapshotFlow false
            val target = settledPosition
            state.currentChapterIndex != anchor.chapterIndex || (target != null &&
                (pageFactory.pageIndex != target.first || state.pageOffset != target.second))
        }.collect { moved ->
            if (moved) {
                settledPosition = null
                reflowAnchor = null
            }
        }
    }

    // 边界补载自愈：翻到章末页 / 章首页时确保邻章在载。正常路径 ensureNeighbors 已经
    // 预载过，这里 requestLoad 撞上 Loading/Ready 都是 store 门控下的 no-op；真正的
    // 服务对象是 **Failed 条目**（网络书瞬时失败后没人重试，用户翻到章末就卡死 ——
    // 「页有时候加载不出来」）：ensure 对 Failed 返回 Started，翻到边界即重试一次。
    LaunchedEffect(state, pageFactory) {
        snapshotFlow { Triple(pageFactory.pageIndex, state.currentChapter, state.currentChapterIndex) }
            .collect { (pageIdx, cur, curIdx) ->
                if (cur == null || cur.chapterIndex != curIdx) return@collect
                if (pageIdx >= cur.pages.size - 1 && state.nextChapter == null && curIdx + 1 < state.chapterCount) {
                    coordinator.requestLoad(curIdx + 1)
                }
                if (pageIdx == 0 && state.prevChapter == null && curIdx > 0) {
                    coordinator.requestLoad(curIdx - 1)
                }
            }
    }

    // engine 引用变化（字号 / 字体 / padding 变）→ 已有 layout 失效，清掉触发重排。
    // store 失效与投影清理同门控：仅当存在「非空且 sig 失配」的槽位才 invalidateAll ——
    // 调色板类 engine 重建（颜色不进 signature）两边都不清，行为等价旧链路。
    LaunchedEffect(engine) {
        val sig = engine.computeStyleSignature()
        // 同章重排恢复：清 currentChapter 前先记下当前视口顶 cp。加载完成回调重排完
        // （chapterIndex 不变）按此 cp 定位，避免 cross-ch reset 把视野拉回章首（改字号跳章首根因）。
        val cur = state.currentChapter
        // 仅在「无锚点」时记录：连续快速切字体时锚点冻结在用户原始视口 cp，避免每次 reflow
        // 用「整页对齐后的新页首 cp」重记 → 页首单调递减、视口逐次漂移（用户报「切换字体每页
        // 都不同」根因：cp 4124→4028→3947→…）。翻页后由下方 snapshotFlow 清锚点再重记。
        if (cur != null && cur.styleSignature != sig && reflowAnchor == null) {
            reflowAnchor = cur.captureReflowAnchor(pageFactory.pageIndex, state.pageOffset)
        }
        val anyStale = listOf(state.currentChapter, state.prevChapter, state.nextChapter)
            .any { it != null && it.styleSignature != sig }
        if (anyStale) coordinator.invalidateAll()
        if (state.currentChapter?.styleSignature != sig) state.currentChapter = null
        if (state.prevChapter?.styleSignature != sig) state.prevChapter = null
        if (state.nextChapter?.styleSignature != sig) state.nextChapter = null
    }

    // 加载编排：cur 缺失即 ensure（Started 才真加载，Loading 表示已在飞 —— 完成回调负责
    // 投影与预载）；cur 已就绪则直接对齐邻窗 + 预载 prev/next。
    LaunchedEffect(state.currentChapterIndex, currentChapterIndex, engine, contentVersion, layoutInputsSettled) {
        // 输入未定稿（首帧临时 engine）不派发 —— settled 翻 true 时本 effect 重跑补派。
        if (!layoutInputsSettled) return@LaunchedEffect
        val curIdx = state.currentChapterIndex
        // 同章 TXT 写回时 external chapter index 不变，旧逻辑不会走 setExternalChapterIndex，
        // state.currentChapter 因而一直保留旧分页。正文版本变化后在这里显式失效三章布局；
        // 同章 Slider/搜索定位只改 restoreToken，不会误触发昂贵重排。
        if (
            contentVersion != 0L &&
            contentVersion != appliedContentVersion &&
            curIdx == currentChapterIndex
        ) {
            // 仅「同一章的正文重发布」才整窗失效；跨章导航只记账不失效 ——
            // loadChapter 的 contentVersion 每次都是新 nanoTime，正文并没有变，
            // 失效会把预载好的 prev/next 全部作废，按钮跳章从秒切退化成整屏重排（屏闪）。
            val sameChapterRepublish = appliedContentChapter == curIdx
            if (sameChapterRepublish) {
                val oldLayout = state.currentChapter
                if (oldLayout != null && reflowAnchor == null) {
                    reflowAnchor = oldLayout.captureReflowAnchor(pageFactory.pageIndex, state.pageOffset)
                }
                state.prevChapter = null
                state.currentChapter = null
                state.nextChapter = null
                coordinator.invalidateAll()
                AppLog.info("PageLevelCore", "content version changed -> invalidate layouts idx=$curIdx")
            }
            appliedContentVersion = contentVersion
            appliedContentChapter = curIdx
        }
        coordinator.alignCurrent(curIdx)
        if (state.currentChapter?.chapterIndex != curIdx) {
            AppLog.info("PageLevelCore", "HOST loadCur idx=$curIdx")
            coordinator.requestLoad(curIdx)
        } else {
            // A visible projection alone is insufficient: navigation also needs a Ready artifact.
            coordinator.requestLoad(curIdx)
        }
    }

    return remember(state, pageFactory, windowStore, session) {
        PageLevelCoreHandle(state, pageFactory, windowStore, session, visibleChapterIndex)
    }
}
