package com.morealm.app.domain.cover

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.room.Room
import com.morealm.app.domain.db.AppDatabase
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.repository.BookRepository
import com.morealm.app.domain.sync.LocalBookContentIdentityTest.LocalFilesProvider
import com.morealm.app.presentation.shelf.ShelfBookActions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class ShelfBookActionsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun catalogEscapesSearchAndSkipsUnusableImages() {
        val term = "瓦尔登湖 & A+B"
        assertEquals(term, CoverCatalog.APPLE.searchUrl(term).queryParameter("term"))
        assertEquals(term, CoverCatalog.OPEN_LIBRARY.searchUrl(term).queryParameter("q"))
        val apple = CoverCatalog.APPLE.parse("""{"results":[{},
            {"artworkUrl100":"https://invalid.example/image.jpg"},
            {"artistName":"作者","trackName":"书名","artworkUrl100":"https://is1-ssl.mzstatic.com/book/100x100bb.jpg"}]}
        """)
        assertEquals(CoverChoice("书名", "作者", "https://is1-ssl.mzstatic.com/book/600x600bb.jpg"), apple.single())
        val library = CoverCatalog.OPEN_LIBRARY.parse("""{"docs":[{"cover_i":0},
            {"cover_i":12,"title":"Walden","author_name":["Thoreau"]},{"cover_i":12}]}""")
        assertEquals("Thoreau", library.single().author)
        assertTrue(library.single().url.endsWith("/12-L.jpg?default=false"))
    }

    @Test fun detailsAndCoversNeverRevertProgressOrReplaceTheSourceFile() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val repo = BookRepository(db.bookDao(), db.chapterDao(), db.readProgressDao(), db.bookGroupDao())
        val storage = DefaultCoverStorage(context)
        val actions = ShelfBookActions(context, repo, storage)
        val txt = tmp.newFile("Walden.txt").apply { writeText("test chapter") }
        val book = Book("local", "Walden", localPath = "content://covers.documents/book", coverUrl = "original.jpg")
        val file = tmp.newFile("cover.png")
        val provider = LocalFilesProvider(mapOf("book" to txt, "image" to file)).apply {
            attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "covers.documents" })
        }
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("covers.documents", provider)
        val image = Uri.parse("content://covers.documents/image")
        file.outputStream().use { Bitmap.createBitmap(60, 90, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        try {
            val oldSnapshot = book.copy(lastReadPosition = 321, folderId = "group")
            repo.insert(oldSnapshot)
            assertEquals(txt.length(), actions.fileDetails(book).first)
            assertFalse(actions.saveDetails(book.id, "  ", "x"))
            assertTrue(actions.saveDetails(book.id, "  湖  ", " 作者 "))
            actions.saveCover(book, image)
            assertTrue(repo.changeFolder(oldSnapshot, "new"))
            assertFalse(repo.changeFolder(oldSnapshot, "stale"))
            val first = repo.getById(book.id)!!
            assertEquals("湖", first.title)
            assertEquals("作者", first.author)
            assertEquals(321, first.lastReadPosition)
            assertEquals("new", first.folderId)
            assertEquals("test chapter", txt.readText())
            fun savedFile(b: Book) = storage.getCoversRoot().walkTopDown().single { Uri.fromFile(it).toString() == b.displayCoverUrl }
            val firstFile = savedFile(first)
            assertTrue(firstFile.length() > 0)
            assertTrue(runCatching { actions.saveCover(book, image) }.isFailure)
            assertTrue(runCatching { actions.saveCover(first, Uri.parse("content://covers.documents/missing")) }.isFailure)
            assertEquals(first.customCoverUrl, repo.getById(book.id)?.customCoverUrl)
            assertTrue(firstFile.exists())
            actions.saveCover(first, image)
            val second = repo.getById(book.id)!!
            val secondFile = savedFile(second)
            assertNotEquals(first.customCoverUrl, second.customCoverUrl)
            assertFalse(firstFile.exists())
            val removed = repo.removeWithSnapshot(setOf(book.id)).single()
            assertEquals(second.customCoverUrl, removed.customCoverUrl)
            assertTrue(secondFile.exists())
            repo.insert(removed)
            actions.saveCover(second, null)
            assertEquals("original.jpg", repo.getById(book.id)?.displayCoverUrl)
            assertFalse(secondFile.exists())
        } finally { db.close() }
    }
}
