package com.morealm.app.domain.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [28])
class LocalBookContentIdentityTest {
    @Test fun `real local files with different ids merge progress without changing metadata`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.morealm.app.domain.db.AppDatabase::class.java)
            .allowMainThreadQueries().build()
        val messages = mutableListOf<String>()
        com.morealm.app.core.log.AppLog.addSink(object : com.morealm.app.core.log.LogSink {
            override val name = "identity-test"
            override var minLevel = com.morealm.app.core.log.LogLevel.WARN
            override fun write(record: com.morealm.app.core.log.LogRecord) { messages += record.message }
        })
        try {
            val firstFile = java.io.File(context.cacheDir, "identity-a.txt").apply { writeText("相同正文甲", Charsets.UTF_8) }
            val secondFile = java.io.File(context.cacheDir, "identity-b.txt").apply { writeText("相同正文甲", Charsets.UTF_8) }
            val provider = LocalFilesProvider(mapOf("a" to firstFile, "b" to secondFile)).apply {
                attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "identity.documents" })
            }
            org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("identity.documents", provider)
            val first = com.morealm.app.domain.entity.Book("device-a", "原设备名称",
                localPath = "content://identity.documents/a")
            val second = com.morealm.app.domain.entity.Book("device-b", "本机改名",
                localPath = "content://identity.documents/b", extras = "{\"keep\":7}")
            db.bookDao().insertAll(listOf(first, second))
            val repository = com.morealm.app.domain.repository.BookRepository(db.bookDao(), db.chapterDao(), db.readProgressDao(), db.bookGroupDao())
            val identity = LocalBookContentIdentity(context, repository)
            val a = requireNotNull(identity.resolve(first)) { messages.joinToString("\n") }
            val b = requireNotNull(identity.resolve(second)) { messages.joinToString("\n") }
            val remote = BookProgress(first.id, first.title, "", 3, 120, 0.4f, updatedAt = 100,
                contentSha256 = a.sha256, contentSize = a.size)
            assertTrue(progressIdentityMatches(second.id, b.sha256, remote))
            assertEquals(1, repository.mergeRemoteProgress(second.id, remote.chapterIndex,
                remote.chapterPosition, remote.totalProgress, remote.updatedAt))
            val merged = requireNotNull(repository.getById(second.id))
            assertEquals("本机改名", merged.title)
            assertEquals(3, merged.lastReadChapter)
            assertEquals(120, merged.lastReadPosition)
            assertTrue(merged.extras.contains("\"keep\":7"))
            secondFile.writeText("相同正文乙", Charsets.UTF_8)
            secondFile.setLastModified(secondFile.lastModified() + 2000)
            val changed = requireNotNull(identity.resolve(merged))
            assertFalse(progressIdentityMatches(second.id, changed.sha256, remote))
        } finally { db.close(); com.morealm.app.core.log.AppLog.removeSink("identity-test") }
    }
    @Test fun `different ids match only the complete same file`() = runBlocking {
        val bytes = "同一本地书籍".toByteArray(Charsets.UTF_8)
        val first = LocalBookContentIdentity.hashContent(bytes.inputStream())
        val second = LocalBookContentIdentity.hashContent(bytes.inputStream())
        val remote = BookProgress("device-a", "同名", "作者", 3, 40, 0.4f,
            contentSha256 = first.sha256, contentSize = first.size)
        assertTrue(progressIdentityMatches("device-b", second.sha256, remote))
        assertFalse(progressIdentityMatches("device-b", "0".repeat(64), remote))
        assertFalse(progressIdentityMatches("device-a", "0".repeat(64), remote))
    }

    @Test fun `digest includes bytes after the old sampled prefix`() = runBlocking {
        val first = ByteArray(300 * 1024) { 7 }
        val second = first.copyOf().also { it[it.lastIndex] = 8 }
        assertNotEquals(LocalBookContentIdentity.hashContent(first.inputStream()).sha256,
            LocalBookContentIdentity.hashContent(second.inputStream()).sha256)
    }

    @Test fun `legacy records retain same id matching without title guessing`() {
        val old = Json.decodeFromString<BookProgress>("""{"bookId":"old-id","name":"同名","author":"作者","chapterIndex":1,"chapterPosition":2,"totalProgress":0.2}""")
        assertNull(old.contentSha256)
        assertTrue(progressIdentityMatches("old-id", null, old))
        assertFalse(progressIdentityMatches("another-id", null, old))
    }

    /** 用实际文件支撑 SAF，避免把 Windows 主机路径伪装成 Android 的 file URI。 */
    internal class LocalFilesProvider(private val files: Map<String, java.io.File>) : android.content.ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: android.net.Uri) = "text/plain"
        override fun openFile(uri: android.net.Uri, mode: String): android.os.ParcelFileDescriptor =
            android.os.ParcelFileDescriptor.open(files.getValue(uri.lastPathSegment!!), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        override fun query(uri: android.net.Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): android.database.Cursor {
            val file = files.getValue(uri.lastPathSegment!!)
            val fields = requireNotNull(projection)
            return android.database.MatrixCursor(fields).apply { addRow(fields.map {
                when (it) {
                    android.provider.OpenableColumns.SIZE -> file.length()
                    android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                    else -> null
                }
            }.toTypedArray()) }
        }
        override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
        override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
