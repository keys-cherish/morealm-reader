package com.morealm.app.presentation.source

import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.db.ChapterDao
import com.morealm.app.domain.db.SearchBookCacheDao
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.ReadProgress
import com.morealm.app.domain.entity.SearchBook
import com.morealm.app.domain.entity.SearchBookCache
import com.morealm.app.domain.preference.AppPreferences
import com.morealm.app.domain.repository.BookRepository
import com.morealm.app.domain.repository.SearchRepository
import com.morealm.app.domain.repository.SourceRepository
import com.morealm.app.domain.webbook.ChapterMatcher
import com.morealm.app.domain.webbook.ChapterResult
import com.morealm.app.domain.webbook.WebBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap

private const val TEXT_BOOK_SOURCE_TYPE = 0
// SOURCE_SEARCH_TIMEOUT_MS / SEARCH_PARALLELISM 已迁移到 AppPreferences —
// 详情见 SearchViewModel 顶部注释。
/** 缓存老化阈值：7 天前的换源候选缓存清掉，避免库无限增长。 */
private const val SEARCH_CACHE_TTL_MS = 7L * 24 * 3600 * 1000

/**
 * 缓存新鲜度阈值：30 分钟内的搜索结果直接复用，不再发起新一轮全源网络搜索。
 *
 * 选 30 分钟的依据：
 * - 书源更新章节频率一般以小时为单位，30 分钟内的书源候选差异极小；
 * - 单次全源搜索按 50+ 源算，平均要 5-15 秒、几十个 HTTP 请求，反复点详情页代价巨大；
 * - 用户如果真想强制刷新（新加了书源 / 怀疑结果过期），有刷新按钮兜底。
 */
private const val SEARCH_CACHE_FRESH_MS = 30L * 60 * 1000

/**
 * 换源候选结果（封装 SearchBook + 进度状态 + 排序键）。
 *
 * `originOrder` 来自 BookSource.customOrder，越小越靠前；
 * `responseTime` 是搜索耗时，作为同源同序的次级 tiebreaker。
 * `fromCache` 表示该候选是从 db 缓存复活而非本次搜索得来 — UI 可加角标提示「上次结果」。
 */
data class ChangeSourceCandidate(
    val sourceUrl: String,
    val sourceName: String,
    val searchBook: SearchBook,
    val originOrder: Int = 0,
    val responseTime: Long = 0L,
    val fromCache: Boolean = false,
)

/** 单源搜索进度 — 与 SearchViewModel 同形态便于 UI 复用 */
data class ChangeSourceProgress(
    val sourceUrl: String,
    val sourceName: String,
    val status: SearchStatus,
    val errorMessage: String? = null,
)

enum class SearchStatus { WAITING, SEARCHING, DONE, FAILED }

/**
 * 换源功能的可复用 controller —— 同时被 BookDetailViewModel（书详情页）和
 * ReaderViewModel（阅读器内）持有。每个 ViewModel 持自己的实例（不共享 state），
 * 因为：
 *  - 详情页的换源对话框和阅读器内的换源对话框是独立 UX，不应该串扰。
 *  - 如果用户在详情页搜了一半切换到阅读器，应当独立重新搜，而不是带过去半成品。
 *
 * Lifecycle 由调用方的 [scope] 决定：当 ViewModel `onCleared` 时它的 viewModelScope
 * 被取消，本 controller 内的 `changeSourceJob` 也会随之取消。
 *
 * 所有副作用（DB 读写、网络）都在 [Dispatchers.IO] 上跑；StateFlow 暴露给 UI 时
 * 主线程订阅即可，Compose 会自动处理。
 */
class ChangeSourceController(
    private val scope: CoroutineScope,
    private val bookRepo: BookRepository,
    private val sourceRepo: SourceRepository,
    private val searchRepo: SearchRepository,
    private val searchBookCacheDao: SearchBookCacheDao,
    private val chapterDao: ChapterDao,
    private val prefs: AppPreferences,
) {
    // ── Public state ──────────────────────────────────────────────────────

    private val _isPickerVisible = MutableStateFlow(false)
    val isPickerVisible: StateFlow<Boolean> = _isPickerVisible.asStateFlow()

    private val _candidates = MutableStateFlow<List<ChangeSourceCandidate>>(emptyList())
    val candidates: StateFlow<List<ChangeSourceCandidate>> = _candidates.asStateFlow()

    private val _progress = MutableStateFlow<List<ChangeSourceProgress>>(emptyList())
    val progress: StateFlow<List<ChangeSourceProgress>> = _progress.asStateFlow()

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()

    /**
     * 用户可见的错误提示流（典型：换源 Step 1 找不到源、Step 2 toc 拉不到 / 为空）。
     *
     * 为什么用 SharedFlow 而非 StateFlow：
     * - 同一类错误可能连续触发（用户连点 N 次都失败），需要"每次都通知 UI"语义；
     *   StateFlow 重复值会被去重，UI 收不到第二次。
     * - replay = 0 + onBufferOverflow = DROP_OLDEST：UI 没在监听时（对话框已关）就把
     *   错误丢弃，不会在重新打开对话框时弹一堆陈年 toast。
     */
    private val _errorEvents = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val errorEvents: SharedFlow<String> = _errorEvents.asSharedFlow()

    // ── Internal state ────────────────────────────────────────────────────

    private var changeSourceJob: Job? = null
    private val mergeMutex = Mutex()

    /**
     * 候选源 toc 内存缓存 — 在 [applyCandidate] 时优先复用，避免再发一次
     * `getChapterListAwait`。 key = origin + bookUrl。生命周期与对话框同步：
     * [closePicker] 清空。
     *
     * 注意：v1 不在搜索阶段预拉所有候选 toc（与参照实现 changeSourceLoadToc 配置项不同），
     * 只在用户选定某候选后即时拉一次并写入此 cache —— 既减少无效请求，也保证应用换源时有 toc。
     */
    private val tocCache = ConcurrentHashMap<String, List<ChapterResult>>()

    /**
     * 排序：有最新章节 → 含字数 → originOrder ASC → responseTime ASC。
     * 「有最新章节」放第一位，因为这是用户最在乎的「换源后能跟上进度」信号。
     */
    private val candidateComparator = compareBy<ChangeSourceCandidate>(
        { it.searchBook.latestChapterTitle.isNullOrBlank() },
        { it.searchBook.wordCount.isNullOrBlank() },
        { it.originOrder },
        { it.responseTime },
    )

    // ── Public API ────────────────────────────────────────────────────────

    /** 打开换源对话框并启动跨源搜索（默认走缓存窗口）。 */
    fun openPicker(book: Book) {
        _isPickerVisible.value = true
        startSearch(book, force = false)
    }

    /** 强制重新搜索（忽略缓存窗口）—— UI 上的「刷新」按钮调用。 */
    fun refresh(book: Book) {
        startSearch(book, force = true)
    }

    /** 关闭对话框 + 取消搜索 + 清 toc cache。 */
    fun closePicker() {
        _isPickerVisible.value = false
        cancelSearch()
        tocCache.clear()
    }

    /** 仅取消搜索协程，不动对话框可见性。 */
    fun cancelSearch() {
        changeSourceJob?.cancel()
        changeSourceJob = null
        _searching.value = false
    }

    /**
     * 真正应用换源 — 「换完接着读不跳章」的关键路径。
     *
     * 流程（任意一步失败都不破坏旧状态：换源会被取消并保留原书数据）：
     *  1. 拉新源的 BookSource（必须存在）
     *  2. 拉新源 toc（优先复用 [tocCache]，没命中就现拉一次并落 cache）
     *  3. 读旧源章节列表（chapter db），拿到 oldChapters + oldIndex
     *  4. [ChapterMatcher.findBestMatch] 计算新源中应当落到的章节序号
     *  5. 把新 toc 写到 chapter db（清旧 + 插新），id 保持 `${bookId}_$index` 兼容现有 reader
     *  6. Book.copy(...) 写回 — origin/bookUrl/tocUrl/lastReadChapter/totalChapters 一并更新
     *  7. 通过 [onApplied] 回调把更新后的 Book 交给调用方（详情页刷新 _book / 阅读器重载章节）
     *
     * 失败回退：只要 1/2 失败（典型：源被禁用、网络超时），整个换源动作中止 + UI 提示。
     */
    fun applyCandidate(
        book: Book,
        candidate: ChangeSourceCandidate,
        onApplied: (Book) -> Unit,
    ) {
        AppLog.info(
            "ChangeSource",
            "applyCandidate enter: book='${book.title}' (origin=${book.origin}) → " +
                "candidate sourceUrl=${candidate.sourceUrl} sourceName=${candidate.sourceName} " +
                "fromCache=${candidate.fromCache} bookUrl=${candidate.searchBook.bookUrl}"
        )
        scope.launch(Dispatchers.IO) {
            val sb = candidate.searchBook

            // Step 1: 找新源
            val newSource = sourceRepo.getByUrl(candidate.sourceUrl) ?: run {
                AppLog.warn(
                    "ChangeSource",
                    "applyCandidate Step 1 abort: BookSource '${candidate.sourceUrl}' not in DB. " +
                        "Likely cache stale or source was deleted/re-imported with different URL."
                )
                _errorEvents.tryEmit("书源「${candidate.sourceName}」已不存在或被删除")
                return@launch
            }

            // Step 2: 拉/复用新 toc。
            //
            // **不包整体 withTimeout**（2026-06-02 修「换源总返回空目录」）：原先用
            // getSourceSearchTimeoutMs()（30s，语义是单源「搜索」超时）裹住整本目录抓取。但目录
            // 常分几十页（如某书 1530 章 ≈ 77 页），逐页累加必然 > 30s → withTimeout 到点抛
            // TimeoutCancellationException → 已抓到的上千章被整体丢弃 + 不写 tocCache → 用户反复
            // 点反复重抓反复超时，表现为「换源永远空目录」。
            // 关键：withTimeout 抛异常时局部 chapterList 丢失，拿不到「已抓的部分」；只有**不包它**，
            // BookChapterList 内部「单页失败 break → return 已抓章节」的容错才能真正生效。
            // 单请求不会无限挂：全局 okHttpClient 已配 callTimeout(60s)/readTimeout(60s) 兜底，
            // 翻页有 nextUrlList 去重防死循环。
            val cacheKey = candidate.sourceUrl + "|" + sb.bookUrl
            val newToc: List<ChapterResult> = try {
                tocCache[cacheKey] ?: run {
                    // 根因：搜索结果 sb.tocUrl 永远为空（BookList 不读 tocUrl，搜索规则也没有这字段），
                    // 很多源详情页 URL ≠ 目录页 URL（详情 /book/123，目录 /book/123/chapters）。
                    // 直接拿 bookUrl 当 tocUrl 跑 chapterList 规则会大概率匹配不到元素 → 空目录。
                    // 修复：与 CheckSource.check() 一致，先 getBookInfoAwait 让 infoRule.tocUrl 把真目录 URL 填进 sb.tocUrl。
                    //
                    // 最优化：仅当 source 有 infoRule.tocUrl 规则时才发起 bookInfo 请求 ——
                    // 若 infoRule.tocUrl 为空/null，BookInfo 也只会把 sb.tocUrl 兜底为 baseUrl（=bookUrl），
                    // 等于没变化，此时调 getBookInfoAwait 纯属浪费 1 次 HTTP。
                    val hasTocRule = !newSource.getBookInfoRule().tocUrl.isNullOrBlank()
                    if (sb.tocUrl.isBlank() && hasTocRule) {
                        runCatching { WebBook.getBookInfoAwait(newSource, sb) }
                            .onFailure {
                                AppLog.warn(
                                    "ChangeSource",
                                    "getBookInfoAwait failed on '${newSource.bookSourceName}': " +
                                        "${it.message?.take(100)} — 用 bookUrl 兜底继续"
                                )
                            }
                    }
                    val effectiveTocUrl = sb.tocUrl.ifBlank { sb.bookUrl }
                    WebBook.getChapterListAwait(
                        newSource,
                        sb.bookUrl,
                        effectiveTocUrl,
                        book = sb,
                    )
                }.also { tocCache[cacheKey] = it }
            } catch (e: Exception) {
                AppLog.warn(
                    "ChangeSource",
                    "applyCandidate Step 2 abort: failed to fetch toc on new source " +
                        "'${newSource.bookSourceName}' bookUrl=${sb.bookUrl}: ${e.message}"
                )
                _errorEvents.tryEmit("拉取目录失败：${e.message?.take(60) ?: "未知错误"}")
                return@launch
            }
            if (newToc.isEmpty()) {
                AppLog.warn(
                    "ChangeSource",
                    "applyCandidate Step 2 abort: empty toc from '${newSource.bookSourceName}' " +
                        "bookUrl=${sb.bookUrl}"
                )
                _errorEvents.tryEmit("「${newSource.bookSourceName}」返回空目录，换源中止")
                return@launch
            }

            // Step 3: 读旧章节，跑章节智能匹配
            val oldChapters = runCatching { chapterDao.getChaptersList(book.id) }
                .getOrDefault(emptyList())
            val oldIndex = book.lastReadChapter
            val newIndex = ChapterMatcher.findBestMatch(oldChapters, oldIndex, newToc)
            AppLog.info(
                "ChangeSource",
                "Chapter remap: old[$oldIndex/${oldChapters.size}] → new[$newIndex/${newToc.size}]"
            )

            // Step 4: 持久化新 toc 到 chapter db，避免 reader 重拉一次。
            //   id 规则与 ReaderChapterController.fetchTocFromWeb 一致："${bookId}_$i"，
            //   reader 在 onCreate 后能直接通过 chapterDao.getChaptersList(bookId) 复用。
            val newChapters = newToc.mapIndexed { i, ch ->
                BookChapter(
                    id = "${book.id}_$i",
                    bookId = book.id,
                    index = i,
                    title = ch.title,
                    url = ch.url,
                    nextUrl = newToc.getOrNull(i + 1)?.url,
                    isVolume = ch.isVolume,
                    variable = ch.variable,
                )
            }
            runCatching { bookRepo.saveChapters(book.id, newChapters) }
                .onFailure { AppLog.warn("ChangeSource", "saveChapters failed: ${it.message}") }

            // Step 5: 写回 Book
            //   sb.tocUrl 此时已被 Step 2 中的 getBookInfoAwait 回填（或保持空走 bookUrl 兜底路径）。
            //   写回 null 表示「下次刷新走 bookUrl」，避免存了无效空串。
            val updated = book.copy(
                bookUrl = sb.bookUrl,
                tocUrl = sb.tocUrl.ifBlank { null },
                origin = sb.origin,
                originName = sb.originName.ifBlank { candidate.sourceName },
                sourceId = sb.origin,
                sourceUrl = sb.origin,
                coverUrl = sb.coverUrl ?: book.coverUrl,
                description = sb.intro?.ifBlank { null } ?: book.description,
                kind = sb.kind ?: book.kind,
                wordCount = sb.wordCount ?: book.wordCount,
                variable = sb.variable ?: book.variable,
                totalChapters = newToc.size,
                lastReadChapter = newIndex,
                // 章节序号变了，章内字偏移失效 → 归零。让 reader 落到新章节首屏。
                lastReadPosition = 0,
                lastReadOffset = 0f,
                hasDetail = true,
            )
            bookRepo.update(updated)

            // Step 5.1: 同步覆写 read_progress —— 少了这一步，上面的章节匹配等于没做。
            //   恢复游标（resolveReaderResumeCursor）按 `progress.updatedAt >= book.lastReadAt`
            //   整份二选一。换源只写 Book 而不动进度表时，进度表仍留着换源前的时间戳，
            //   于是 useProgress=true → 取旧 progress.chapterIndex，newIndex 被丢弃；
            //   兜底的 chapterId 自校验也救不回来（存的是旧源章 url，新目录里找不到）。
            //   净效果：换源后停在旧序号。
            //   顺带清掉两个跨源无意义的残留：chapterPosition（旧章字符偏移）与
            //   anchorSnippet（旧源正文快照，留着会让锚点自愈拿旧文本去新正文里搜）。
            //   saveProgress 内部事务会把位置镜像回 books 表，与上面的 update 同值不冲突。
            val newChapterId = newChapters.getOrNull(newIndex)?.url.orEmpty()
            runCatching {
                bookRepo.saveProgress(
                    ReadProgress(
                        bookId = book.id,
                        chapterIndex = newIndex,
                        chapterPosition = 0,
                        chapterOffset = 0f,
                        totalProgress = newIndex.toFloat() / newToc.size.coerceAtLeast(1),
                        chapterId = newChapterId,
                        anchorSnippet = "",
                    ),
                    totalChapters = newToc.size,
                )
            }.onFailure {
                // 换源主流程已成功，进度覆写失败不该让整次换源失败回滚。
                AppLog.warn("ChangeSource", "saveProgress after switch failed: ${it.message}")
            }

            _isPickerVisible.value = false
            cancelSearch()
            tocCache.clear()
            AppLog.info(
                "ChangeSource",
                "Switched '${updated.title}' to ${updated.originName} (${updated.bookUrl}); " +
                    "chapter $oldIndex → $newIndex (${newToc.size} total); " +
                    "progress chapterId='${newChapterId.take(60)}'"
            )
            onApplied(updated)
        }
    }

    /**
     * 老化清理：把 7 天前的搜索缓存清掉。调用方应在合适的时机（如详情页/阅读器初始化）
     * 触发一次。失败不抛错。
     */
    suspend fun pruneStaleCache() {
        runCatching {
            searchBookCacheDao.deleteOlderThan(System.currentTimeMillis() - SEARCH_CACHE_TTL_MS)
        }
    }

    // ── Internal helpers ──────────────────────────────────────────────────

    private fun startSearch(book: Book, force: Boolean) {
        cancelSearch()
        _candidates.value = emptyList()
        _progress.value = emptyList()
        _searching.value = true

        val keyword = book.title
        if (keyword.isBlank()) {
            _searching.value = false
            return
        }

        changeSourceJob = scope.launch(Dispatchers.IO) {
            try {
                // ── Phase 1: 立刻从 db 缓存吐出上次结果，让用户秒看到列表。 ──
                val cached = runCatching {
                    searchBookCacheDao.getByBook(book.title, book.author)
                }.getOrDefault(emptyList())
                if (cached.isNotEmpty()) {
                    val asCandidates = cached
                        .filter { it.origin != book.origin }  // 排除当前源
                        .map { it.toCandidate(fromCache = true) }
                    mergeMutex.withLock {
                        _candidates.value = asCandidates.sortedWith(candidateComparator)
                    }
                }

                // ── 缓存窗口：30 分钟内的搜索结果直接复用，不重跑 Phase 2。 ──
                // 取「最新一条 cache 的 time」做判定 —— 因为 Phase 2 是并发批量写
                // （每个源命中后单独 insert），最新 time 能反映上一轮全源搜索的完成时间。
                // force=true 时（用户点刷新按钮）跳过这条短路。
                if (!force && cached.isNotEmpty()) {
                    val newestTime = cached.maxOf { it.time }
                    val ageMs = System.currentTimeMillis() - newestTime
                    if (ageMs in 0..SEARCH_CACHE_FRESH_MS) {
                        AppLog.info(
                            "ChangeSource",
                            "Reuse cache for '$keyword': ${cached.size} entries, " +
                                "age=${ageMs / 1000}s (< ${SEARCH_CACHE_FRESH_MS / 1000}s)"
                        )
                        _searching.value = false
                        return@launch
                    }
                }

                // ── Phase 2: 拉所有启用文本源做新一轮搜索。 ──
                val sources = sourceRepo.getEnabledSourcesList()
                    .filter { it.bookSourceType == TEXT_BOOK_SOURCE_TYPE }
                if (sources.isEmpty()) {
                    _searching.value = false
                    return@launch
                }
                _progress.value = sources.map {
                    ChangeSourceProgress(
                        sourceUrl = it.bookSourceUrl,
                        sourceName = it.bookSourceName,
                        status = SearchStatus.WAITING,
                    )
                }
                val parallelism = prefs.getSearchParallelism()
                val timeoutMs = prefs.getSourceSearchTimeoutMs()
                val semaphore = Semaphore(parallelism.coerceAtMost(sources.size).coerceAtLeast(1))
                supervisorScope {
                    val jobs = sources.map { source ->
                        launch {
                            semaphore.withPermit {
                                searchOne(source, keyword, book, timeoutMs)
                            }
                        }
                    }
                    jobs.joinAll()
                }
                AppLog.info("ChangeSource", "Found ${_candidates.value.size} candidates for '$keyword'")
            } finally {
                _searching.value = false
            }
        }
    }

    private suspend fun searchOne(source: BookSource, keyword: String, book: Book, timeoutMs: Long) {
        updateProgress(source.bookSourceUrl, SearchStatus.SEARCHING)
        val startTime = System.currentTimeMillis()
        try {
            val results = withTimeout(timeoutMs) {
                searchRepo.searchOnlineSource(source, keyword)
            }
            val elapsed = System.currentTimeMillis() - startTime
            // 候选过滤策略 —— 与参照实现 MD3 行为对齐，比旧实现更宽松：
            //
            // 旧版 bug：
            //   1) `it.name.contains(keyword) || keyword.contains(it.name)` 反向 contains
            //      会把 it.name="圣"、""、单字碎片也算作匹配，引入垃圾候选；
            //   2) `(book.author.isBlank() || it.author.contains(book.author) ||
            //       book.author.contains(it.author))` 当 book.author 非空但 it.author
            //      是不同作者（典型："未知"、错误别名、源解析失败兜底值）时，整本被滤掉。
            //      这是用户报"50 个源里有 1 本，候选只剩 1 个"的主因。
            //
            // 新策略：
            //   - 书名：单向 forward `it.name.contains(keyword)`，去掉反向；
            //   - 作者：双向缺失任一都通过，仅当两边都填且都对不上才滤掉；
            //   - 类型 + 排除当前源：保持不变。
            val filtered = results.filter {
                if (it.type != TEXT_BOOK_SOURCE_TYPE) return@filter false
                if (it.origin == book.origin) return@filter false
                val nameMatch = it.name.equals(keyword, ignoreCase = true) ||
                    it.name.contains(keyword, ignoreCase = true)
                if (!nameMatch) return@filter false
                val authorMatch = book.author.isBlank() || it.author.isBlank() ||
                    it.author.contains(book.author, ignoreCase = true) ||
                    book.author.contains(it.author, ignoreCase = true)
                authorMatch
            }
            if (results.isNotEmpty() && filtered.size < results.size) {
                AppLog.debug(
                    "ChangeSource",
                    "Filter on '${source.bookSourceName}': ${results.size} -> ${filtered.size} " +
                        "(name='$keyword' author='${book.author}')"
                )
            }
            if (filtered.isNotEmpty()) {
                // 1. 写 db cache 持久化（先写库再 merge UI，避免崩溃丢候选）。
                val cacheRows = filtered.map {
                    SearchBookCache(
                        bookUrl = it.bookUrl,
                        origin = it.origin,
                        originName = it.originName.ifBlank { source.bookSourceName },
                        bookName = book.title,
                        author = book.author,
                        type = it.type,
                        coverUrl = it.coverUrl,
                        intro = it.intro,
                        kind = it.kind,
                        wordCount = it.wordCount,
                        latestChapterTitle = it.latestChapterTitle,
                        tocUrl = it.tocUrl,
                        originOrder = source.customOrder,
                        responseTime = elapsed,
                    )
                }
                runCatching { searchBookCacheDao.insertAll(cacheRows) }
                    .onFailure { AppLog.warn("ChangeSource", "Cache insert failed: ${it.message}") }

                // 2. 合并到 candidates StateFlow（替换旧 cache 项 + 排序）。
                mergeMutex.withLock {
                    val current = _candidates.value.toMutableList()
                    for (sb in filtered) {
                        // 同 (origin, bookUrl) 去重 — 替换旧 cache 项为最新搜索结果（fromCache=false）。
                        current.removeAll {
                            it.searchBook.bookUrl == sb.bookUrl && it.sourceUrl == sb.origin
                        }
                        current.add(
                            ChangeSourceCandidate(
                                sourceUrl = sb.origin,
                                sourceName = sb.originName.ifBlank { source.bookSourceName },
                                searchBook = sb,
                                originOrder = source.customOrder,
                                responseTime = elapsed,
                                fromCache = false,
                            )
                        )
                    }
                    _candidates.value = current.sortedWith(candidateComparator)
                }
            }
            updateProgress(source.bookSourceUrl, SearchStatus.DONE)
        } catch (_: TimeoutCancellationException) {
            updateProgress(source.bookSourceUrl, SearchStatus.FAILED, "超时")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            updateProgress(source.bookSourceUrl, SearchStatus.FAILED, e.message?.take(80))
        }
    }

    private fun updateProgress(sourceUrl: String, status: SearchStatus, errorMessage: String? = null) {
        _progress.update { list ->
            list.map {
                if (it.sourceUrl == sourceUrl) it.copy(status = status, errorMessage = errorMessage) else it
            }
        }
    }
}

/** SearchBookCache → ChangeSourceCandidate 转换：把持久化字段还原为运行时候选项。 */
private fun SearchBookCache.toCandidate(fromCache: Boolean): ChangeSourceCandidate {
    val sb = SearchBook(
        bookUrl = bookUrl,
        origin = origin,
        originName = originName,
        type = type,
        name = bookName,
        author = author,
        kind = kind,
        coverUrl = coverUrl,
        intro = intro,
        wordCount = wordCount,
        latestChapterTitle = latestChapterTitle,
        tocUrl = tocUrl,
        time = time,
    )
    return ChangeSourceCandidate(
        sourceUrl = origin,
        sourceName = originName,
        searchBook = sb,
        originOrder = originOrder,
        responseTime = responseTime,
        fromCache = fromCache,
    )
}
