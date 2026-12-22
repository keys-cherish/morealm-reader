package com.morealm.app.presentation.shelf

/** 文件夹和书共享同一分页顺序，切换布局不重复或遗漏跨界项。 */
internal data class ShelfPageWindow(
    val page: Int,
    val pageCount: Int,
    val folderIndices: IntRange,
    val bookIndices: IntRange,
)

internal fun shelfPageWindow(folderCount: Int, bookCount: Int, requestedPage: Int, pageSize: Int): ShelfPageWindow {
    require(pageSize > 0)
    val total = folderCount + bookCount
    val count = if (total == 0) 1 else (total - 1) / pageSize + 1
    val page = requestedPage.coerceIn(0, count - 1)
    val start = page * pageSize
    val end = (start.toLong() + pageSize).coerceAtMost(total.toLong()).toInt()
    return ShelfPageWindow(page, count,
        start.coerceAtMost(folderCount) until end.coerceAtMost(folderCount),
        (start - folderCount).coerceAtLeast(0) until (end - folderCount).coerceAtLeast(0))
}
