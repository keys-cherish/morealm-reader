package com.morealm.app.domain.sync

import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.ReadProgress
import com.morealm.app.domain.preference.AppPreferences
import com.morealm.app.domain.repository.BackupRepository
import com.morealm.app.domain.repository.BookRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.morealm.app.di.ApplicationScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-book reading progress sync over WebDav.
 *
 * Storage layout on remote: `<webDavDir>/bookProgress/<bookId>.json`.
 *
 * Two entry points:
 *  - [maybeUpload]    fired by the reader after a successful local save;
 *                     no-ops unless [AppPreferences.syncBookProgress] is
 *                     enabled, and skips the network round-trip when the
 *                     chapter index hasn't moved since the last upload
 *                     for the same book (so scrolling within a chapter
 *                     doesn't spam PUTs).
 *  - [downloadAll]    called once per app start; lists every progress
 *                     JSON, fetches each, and applies the merge rule
 *                     "remote wins iff strictly newer cursor AND newer
 *                     timestamp than local" — symmetrical to 参照实现.
 *
 * All work runs on the caller's dispatcher; both methods swallow their
 * own exceptions and log so a transient network blip doesn't propagate
 * up into the reader UI.
 */
@Singleton
class WebDavBookProgressSync @Inject constructor(
    private val prefs: AppPreferences,
    private val backupRepo: BackupRepository,
    private val bookRepo: BookRepository,
    private val contentIdentity: LocalBookContentIdentity,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * Per-book "last uploaded chapter index". Backed by a concurrent map
     * because the reader can switch books and call from different
     * coroutines. The map only holds bookIds active in the current
     * process — losing it on app restart is fine, [downloadAll] gets
     * called instead.
     */
    private val lastUploadedChapter = ConcurrentHashMap<String, Int>()
    private val lastUploadedAt = ConcurrentHashMap<String, Long>()

    /** Single-flight guard so two rapid chapter changes don't race a PUT. */
    private val uploadMutex = Mutex()

    /**
     * Reader hook: called from `ReaderProgressController.saveProgress()`
     * on every successful DB save. Cheap when sync is off.
     */
    fun scheduleUpload(book: Book, progress: ReadProgress, force: Boolean = false) {
        // 网络操作不占住本地进度保存锁，也不随阅读页面销毁而取消。
        appScope.launch(Dispatchers.IO) { maybeUpload(book, progress, force) }
    }

    suspend fun maybeUpload(book: Book, progress: ReadProgress, force: Boolean = false) {
        uploadMutex.withLock {
            if (!prefs.syncBookProgress.first()) return
            if (progress.updatedAt <= (lastUploadedAt[book.id] ?: Long.MIN_VALUE)) return
            if (!force && lastUploadedChapter[book.id] == progress.chapterIndex) return
            uploadLocked(book, progress)
        }
    }

    /** Force an upload regardless of the per-chapter throttle. */
    suspend fun upload(book: Book, progress: ReadProgress) = uploadMutex.withLock { uploadLocked(book, progress) }

    private suspend fun uploadLocked(book: Book, progress: ReadProgress) {
        val client = createClient() ?: return
        val dir = currentDir()
        val progressDir = WebDavLayout.subPath(dir, WebDavLayout.SUBDIR_BOOK_PROGRESS)
        try {
            client.mkdir(progressDir)
            val identity = contentIdentity.resolve(book)
            val payload = BookProgress.from(book, progress).copy(
                contentSha256 = identity?.sha256,
                contentSize = identity?.size,
            )
            val bytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
            client.upload(
                "$progressDir/${book.id}.json",
                bytes,
                "application/json",
            )
            lastUploadedChapter[book.id] = progress.chapterIndex
            lastUploadedAt[book.id] = progress.updatedAt
            AppLog.info("WebDAV", "Progress uploaded for ${book.title} @ ch ${progress.chapterIndex}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.error("WebDAV", "Progress upload failed for ${book.id}: ${e.message}", e)
        }
    }

    /**
     * App-start sweep: fetch every progress JSON, merge the ones that
     * represent strictly-fresher reading than what we have locally.
     *
     * @return number of books updated.
     */
    suspend fun downloadAll(): Int = uploadMutex.withLock { downloadLocked() }

    private suspend fun downloadLocked(): Int {
        if (!prefs.syncBookProgress.first()) return 0
        val client = createClient() ?: return 0
        val dir = currentDir()
        val progressDir = WebDavLayout.subPath(dir, WebDavLayout.SUBDIR_BOOK_PROGRESS)
        val files = client.listFiles(progressDir)
        var merged = 0
        val localBooks = bookRepo.getAllBooksSync()
        val fingerprints = HashMap<String, LocalBookContentIdentity.Fingerprint?>()
        for (file in files) {
            if (file.isDirectory || !file.name.endsWith(".json")) continue
            try {
                val raw = client.download("$progressDir/${file.name}")
                if (raw.isEmpty()) continue
                val remote = json.decodeFromString<BookProgress>(String(raw, Charsets.UTF_8))
                if (remote.chapterIndex < 0 || remote.chapterPosition < 0 || !remote.totalProgress.isFinite() ||
                    remote.totalProgress !in 0f..1f) continue
                val candidates = if (remote.contentSha256.isNullOrEmpty()) {
                    localBooks.filter { it.id == remote.bookId }
                } else {
                    if (!isContentSha256(remote.contentSha256)) continue
                    localBooks.filter { !it.localPath.isNullOrBlank() }
                }
                for (candidate in candidates) {
                    val identity = if (remote.contentSha256.isNullOrEmpty()) null else {
                        if (!fingerprints.containsKey(candidate.id)) {
                            // 尺寸只做预筛；最终身份始终由完整内容摘要决定。
                            val resolved = contentIdentity.resolve(candidate, remote.contentSize)
                            if (resolved != null) fingerprints[candidate.id] = resolved
                            resolved
                        } else fingerprints[candidate.id]
                    }
                    if (!progressIdentityMatches(candidate.id, identity?.sha256, remote)) continue
                    // 相同文件的多个本地副本都可合并，绝不按同名书或任意第一条猜配。
                    val changed = bookRepo.mergeRemoteProgress(candidate.id, remote.chapterIndex,
                        remote.chapterPosition, remote.totalProgress, remote.updatedAt)
                    if (changed > 0) {
                        lastUploadedChapter[candidate.id] = remote.chapterIndex
                        lastUploadedAt[candidate.id] = remote.updatedAt
                        merged++
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn("WebDAV", "Progress merge skipped for ${file.name}: ${e.message}")
            }
        }
        if (merged > 0) AppLog.info("WebDAV", "Merged $merged remote book progresses")
        return merged
    }

    /**
     * Merge predicate. The remote wins only when it represents strictly
     * fresher reading: a later chapter, OR same chapter but later
     * position, AND its wall-clock is newer than ours. The wall-clock
     * tiebreaker prevents an older device with stale progress from
     * silently rolling back a newer device's bookmark on app start.
     */
    private suspend fun createClient(): WebDavClient? {
        val url = prefs.webDavUrl.first()
        val user = prefs.webDavUser.first()
        val pass = prefs.webDavPass.first()
        if (url.isBlank()) return null
        return backupRepo.createWebDavClient(url, user, pass)
    }

    private suspend fun currentDir(): String =
        WebDavLayout.normalizeDir(prefs.webDavDir.first())
}
