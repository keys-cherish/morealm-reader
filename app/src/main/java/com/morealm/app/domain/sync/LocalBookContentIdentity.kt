package com.morealm.app.domain.sync

import android.content.Context
import android.net.Uri
import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.repository.BookRepository
import com.morealm.app.domain.storage.LocalFileFingerprint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** 仅进度同步按需使用全文件身份，不改变导入的零复制/零全文件扫描契约。 */
@Singleton
class LocalBookContentIdentity @Inject constructor(
    @ApplicationContext private val context: Context,
    private val books: BookRepository,
) {
    data class Fingerprint(val sha256: String, val size: Long)

    suspend fun resolve(book: Book, expectedSize: Long? = null): Fingerprint? {
        val current = books.getById(book.id) ?: book
        val path = current.localPath?.takeIf { it.isNotBlank() } ?: return null
        try {
            val uri = Uri.parse(path)
            val before = LocalFileFingerprint.of(context, uri)
            if (expectedSize != null && before != null && before.size != expectedSize) return null
            val extras = runCatching { Json.parseToJsonElement(current.extras).jsonObject }
                .getOrDefault(JsonObject(emptyMap()))
            val cached = extras[EXTRAS_KEY] as? JsonObject
            // mtime 缺失时仅比较大小会误认同大小的不同文件，必须重新计算。
            if (before != null && before.mtime > 0 && cached != null &&
                cached["path"]?.jsonPrimitive?.contentOrNull == path &&
                cached["size"]?.jsonPrimitive?.longOrNull == before.size &&
                cached["mtime"]?.jsonPrimitive?.longOrNull == before.mtime
            ) {
                cached["sha256"]?.jsonPrimitive?.contentOrNull?.takeIf(::isContentSha256)?.let {
                    return Fingerprint(it, before.size)
                }
            }
            val stream = if (uri.scheme == null || uri.scheme == "file") {
                File(requireNotNull(uri.path)).inputStream()
            } else {
                context.contentResolver.openInputStream(uri) ?: return null
            }
            val fingerprint = stream.use { hashContent(it) }
            val after = LocalFileFingerprint.of(context, uri)
            check(before == after) { "File changed while computing progress identity" }
            if (expectedSize != null && fingerprint.size != expectedSize) return null
            if (after != null && after.mtime > 0) {
                val updated = JsonObject(extras + (EXTRAS_KEY to buildJsonObject {
                    put("path", path); put("size", fingerprint.size); put("mtime", after.mtime)
                    put("sha256", fingerprint.sha256)
                }))
                // 缓存失败只影响下次重算；不覆盖其它写入方刚更新的 extras 或阅读进度。
                books.updateExtrasIfUnchanged(current.id, current.extras, updated.toString())
            }
            return fingerprint
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn("WebDAV", "Local progress identity unavailable for ${book.id}: ${e.message}")
            return null
        }
    }

    companion object {
        private const val EXTRAS_KEY = "progressContentIdentity"

        internal suspend fun hashContent(input: InputStream): Fingerprint {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var size = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) {
                    val byte = input.read()
                    if (byte < 0) break
                    digest.update(byte.toByte()); size++
                } else {
                    digest.update(buffer, 0, count); size += count
                }
            }
            return Fingerprint(digest.digest().joinToString("") { "%02x".format(it) }, size)
        }
    }
}

internal fun isContentSha256(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

internal fun progressIdentityMatches(bookId: String, sha256: String?, remote: BookProgress): Boolean =
    if (remote.contentSha256.isNullOrEmpty()) bookId == remote.bookId
    else isContentSha256(remote.contentSha256) && sha256 == remote.contentSha256
