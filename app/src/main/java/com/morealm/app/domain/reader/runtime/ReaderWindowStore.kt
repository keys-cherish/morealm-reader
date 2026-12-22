package com.morealm.app.domain.reader.runtime

class ReaderWindowStore(
    initialCurrent: ReadingUnitId,
) {
    private var previousId: ReadingUnitId? = null
    private var nextId: ReadingUnitId? = null
    private var previousEntry: WindowEntry = WindowEntry.Empty
    private var currentEntry: WindowEntry = WindowEntry.Empty
    private var nextEntry: WindowEntry = WindowEntry.Empty
    private val entries = LinkedHashMap<ReadingUnitId, WindowEntry>()
    private var nextRequestId = 1L

    @get:Synchronized
    var currentId: ReadingUnitId = initialCurrent
        private set

    @get:Synchronized
    val snapshot: ReaderWindow
        get() = ReaderWindow(
            previous = previousId,
            current = currentId,
            next = nextId,
            previousEntry = previousEntry,
            currentEntry = currentEntry,
            nextEntry = nextEntry,
        )

    @Synchronized
    fun setCurrent(entry: WindowEntry.Ready) {
        require(entry.artifact.key.unitId == currentId) {
            "Current artifact does not match current unit"
        }
        currentEntry = entry
        entries[currentId] = entry
    }

    /** Replace the whole window before pruning, so an external jump retains adjacent artifacts. */
    @Synchronized
    fun moveTo(
        unitId: ReadingUnitId,
        previous: ReadingUnitId? = null,
        next: ReadingUnitId? = null,
    ) {
        currentId = unitId
        currentEntry = entries[unitId] ?: WindowEntry.Empty
        setNeighbors(previous, next)
    }

    @Synchronized
    fun setNeighbors(previous: ReadingUnitId?, next: ReadingUnitId?) {
        previousId = previous
        nextId = next
        previousEntry = entryFor(previous)
        nextEntry = entryFor(next)
        retainWindowEntries()
    }

    @Synchronized
    fun ensure(unitId: ReadingUnitId): EnsureResult {
        // A caller may hold a request from the previous window while navigation has
        // already replaced/pruned the window.  Do not let that caller create an entry
        // which cannot be projected into one of the three slots.  In particular,
        // `commitAdjacent` can evict an in-flight previous/next request before its
        // coroutine gets a chance to ask for a retry.
        if (!isInWindow(unitId)) return EnsureResult.OutsideWindow
        return when (val entry = entryFor(unitId)) {
            is WindowEntry.Ready -> EnsureResult.Ready(entry.artifact)
            is WindowEntry.Loading -> EnsureResult.Loading(entry.requestId)
            // 失败不缓存：再次 ensure 即重试（旧加载链路失败后由下次 effect 重启重试，语义对齐）
            is WindowEntry.Failed,
            WindowEntry.Empty,
            -> {
                val requestId = nextRequestId++
                updateEntry(unitId, WindowEntry.Loading(requestId))
                EnsureResult.Started(requestId)
            }
        }
    }

    @Synchronized
    fun invalidateAll() {
        entries.clear()
        previousEntry = WindowEntry.Empty
        currentEntry = WindowEntry.Empty
        nextEntry = WindowEntry.Empty
    }

    @Synchronized
    fun complete(
        unitId: ReadingUnitId,
        requestId: Long,
        artifact: LayoutArtifact,
    ): Boolean {
        if (!isInWindow(unitId)) return false
        if (artifact.key.unitId != unitId) return false
        if (entryFor(unitId) != WindowEntry.Loading(requestId)) return false
        updateEntry(unitId, WindowEntry.Ready(artifact))
        return true
    }

    @Synchronized
    fun fail(unitId: ReadingUnitId, requestId: Long, message: String): Boolean {
        if (!isInWindow(unitId)) return false
        if (entryFor(unitId) != WindowEntry.Loading(requestId)) return false
        updateEntry(unitId, WindowEntry.Failed(requestId, message))
        return true
    }

    /**
     * Release a matching in-flight request without publishing a failure.
     *
     * Cancellation is ownership-sensitive: an old job must not clear a newer
     * request for the same unit, and a job that was evicted by navigation is
     * already stale.  Both cases therefore return false and leave the current
     * window untouched.
     */
    @Synchronized
    fun cancel(unitId: ReadingUnitId, requestId: Long): Boolean {
        if (!isInWindow(unitId)) return false
        if (entryFor(unitId) != WindowEntry.Loading(requestId)) return false
        updateEntry(unitId, WindowEntry.Empty)
        return true
    }

    @Synchronized
    fun commitAdjacent(unitId: ReadingUnitId): Boolean {
        require(unitId == previousId || unitId == nextId) {
            "Only an adjacent unit can be committed"
        }
        val target = entryFor(unitId) as? WindowEntry.Ready ?: return false
        if (unitId == nextId) {
            previousId = currentId
            previousEntry = currentEntry
            currentId = unitId
            currentEntry = target
            nextId = null
            nextEntry = WindowEntry.Empty
        } else {
            nextId = currentId
            nextEntry = currentEntry
            currentId = unitId
            currentEntry = target
            previousId = null
            previousEntry = WindowEntry.Empty
        }
        // The old opposite neighbor is now outside the three-slot window.  It
        // must be pruned here as well as in setNeighbors/moveTo; otherwise a
        // delayed completion can still find its Loading entry in `entries` and
        // reach updateEntry's outside-window invariant.
        retainWindowEntries()
        return true
    }

    /**
     * 只按 id 查 [entries]。所有写入都经 [updateEntry] / [setCurrent] 同步进 map，槽位字段
     * 只是投影；回退去读槽位会在 [setNeighbors] 先改 id 后取条目时，把旧窗口同位置的
     * 产物（另一章的排版）认成新 id 的 —— 远跳后上一章显示成十章前的内容（#19）。
     */
    private fun entryFor(unitId: ReadingUnitId?): WindowEntry {
        if (unitId == null) return WindowEntry.Empty
        return entries[unitId] ?: WindowEntry.Empty
    }

    private fun updateEntry(unitId: ReadingUnitId, entry: WindowEntry) {
        check(isInWindow(unitId)) {
            "Unit is outside the current window"
        }
        entries[unitId] = entry
        when (unitId) {
            previousId -> previousEntry = entry
            currentId -> currentEntry = entry
            nextId -> nextEntry = entry
            else -> error("Unit is outside the current window")
        }
    }

    private fun isInWindow(unitId: ReadingUnitId): Boolean =
        unitId == previousId || unitId == currentId || unitId == nextId

    private fun retainWindowEntries() {
        val retained = setOfNotNull(previousId, currentId, nextId)
        entries.keys.retainAll(retained)
    }
}

sealed interface EnsureResult {
    data class Started(val requestId: Long) : EnsureResult
    data class Loading(val requestId: Long) : EnsureResult
    data class Ready(val artifact: LayoutArtifact) : EnsureResult

    /** The requested unit was evicted/replaced and cannot be loaded into this window. */
    data object OutsideWindow : EnsureResult
}
