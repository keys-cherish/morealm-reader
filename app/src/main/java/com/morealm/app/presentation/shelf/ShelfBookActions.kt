package com.morealm.app.presentation.shelf

import android.content.Context
import android.net.Uri
import com.morealm.app.domain.cover.CoverCatalog
import com.morealm.app.domain.cover.CoverChoice
import com.morealm.app.domain.cover.CoverKind
import com.morealm.app.domain.cover.CoverStorage
import com.morealm.app.domain.cover.OnlineCovers
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.repository.BookRepository
import com.morealm.app.domain.storage.LocalFileFingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/** 从书架编辑只修改该书的展示字段，不改原文件、阅读进度或分组。 */
class ShelfBookActions(
    private val context: Context,
    private val books: BookRepository,
    private val covers: CoverStorage,
) {
    suspend fun fileDetails(book: Book): Pair<Long, Long> = withContext(Dispatchers.IO) {
        val fingerprint = book.localPath?.let { LocalFileFingerprint.of(context, Uri.parse(it)) }
        (fingerprint?.size ?: book.fileSize) to (fingerprint?.mtime?.takeIf { it > 0 } ?: book.fileMtime)
    }

    suspend fun saveDetails(id: String, title: String, author: String) = books.updateLocalDetails(id, title, author)

    suspend fun search(catalog: CoverCatalog, query: String) = OnlineCovers.search(catalog, query)

    suspend fun download(book: Book, choice: CoverChoice) = withContext(Dispatchers.IO) {
        val file = File.createTempFile("cover-", ".download", context.cacheDir)
        try {
            OnlineCovers.download(choice, file)
            ensureActive()
            saveCover(book, Uri.fromFile(file))
        } finally {
            file.delete()
        }
    }

    // 每次写入使用新 URI，既不会污染 Coil 的旧缓存，写库失败也不会覆盖用户原图。
    // 只在本地落盘和交换引用时保证清理完成；联网阶段仍可随时取消。
    suspend fun saveCover(book: Book, source: Uri?) = withContext(Dispatchers.IO + NonCancellable) {
        val owner = "cover-${UUID.randomUUID()}"
        val uri = source?.let { covers.saveCover(it, CoverKind.BOOK, owner) ?: throw IOException() }
        var committed = false
        try {
            committed = books.replaceCover(book.id, book.customCoverUrl, uri)
            if (!committed) throw IOException("Book or cover changed")
        } finally {
            if (!committed && uri != null) covers.deleteCover(CoverKind.BOOK, owner)
        }
        discardCover(book)
    }

    internal suspend fun discardCover(book: Book) {
        // 只回收自己生成的目录和文件，兼容旧版按书籍 ID 命名的封面。
        val previous = book.customCoverUrl ?: return
        val name = Uri.decode(previous).substringAfterLast('/').substringAfterLast('\\').removeSuffix(".webp")
        val owner = if (name.startsWith("cover-")) name else book.id
        val file = covers.getCoverFile(CoverKind.BOOK, owner) ?: return
        if (Uri.fromFile(file).toString() == previous) covers.deleteCover(CoverKind.BOOK, owner)
    }
}
