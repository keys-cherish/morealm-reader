package com.morealm.app.domain.analyzeRule

import com.morealm.app.domain.analyzeRule.AnalyzeRule.Companion.setChapter

import android.app.Application
import androidx.room.Room
import com.morealm.app.domain.db.AppDatabase
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.http.CacheManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class SourceJavaBridgeContractTest {
    private lateinit var database: AppDatabase

    @Before
    fun setUpCache() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        CacheManager.init(database.cacheDao())
    }

    @After
    fun closeCache() {
        database.close()
    }

    @Test
    fun `real Rhino java put and get prefer the current chapter over its book`() {
        val book = Book(
            id = "https://source.test/book/1",
            title = "桥接测试书",
            bookUrl = "https://source.test/book/1",
        )
        val chapter = BookChapter(
            id = "${book.id}#0",
            bookId = book.id,
            index = 0,
            title = "第一章",
            url = "https://source.test/book/1/1",
        )
        book.putVariable("token", "book-value")
        chapter.putVariable("token", "chapter-value")

        val rule = AnalyzeRule(book)
            .setContent("<p>正文</p>")
            .setChapter(chapter)

        assertEquals("chapter-value", rule.evalJS("java.get('token')").toString())
        assertEquals("new-value", rule.evalJS("java.put('token', 'new-value'); java.get('token')").toString())
        assertEquals("new-value", chapter.getVariable("token"))
        assertEquals("book-value", book.getVariable("token"))
    }

    @Test
    fun `URL runtime chapter context is retained by the Java bridge`() {
        val book = Book(
            id = "https://source.test/book/2",
            title = "URL 上下文测试书",
            bookUrl = "https://source.test/book/2",
        )
        val chapter = BookChapter(
            id = "${book.id}#0",
            bookId = book.id,
            index = 0,
            title = "第二章",
            url = "https://source.test/book/2/2",
        )

        // AnalyzeUrl evaluates the <js> fragment while constructing the URL.
        // The request itself is never made; this only verifies that the URL
        // runtime carries chapter context and keeps the book as ruleData.
        AnalyzeUrl(
            "<js>java.put('urlToken', java.get('title')); java.get('urlToken')</js>https://source.test/book/2/2",
            source = BookSource(bookSourceUrl = "https://source.test"),
            ruleData = book,
            chapter = chapter,
        )

        assertEquals("第二章", chapter.getVariable("urlToken"))
        assertEquals("", book.getVariable("urlToken"))
    }

    @Test
    fun `chapter bookUrl follows current book URL when logical id is retained`() {
        val book = Book(
            id = "legacy-book-id",
            title = "换源后的书",
            bookUrl = "https://new-source.test/book/42",
        )
        val chapter = BookChapter(
            id = "legacy-book-id#0",
            bookId = book.id,
            index = 0,
            title = "第一章",
            url = "https://new-source.test/book/42/1",
        )

        val rule = AnalyzeRule(book).setChapter(chapter)

        assertEquals("https://new-source.test/book/42", chapter.bookUrl)
        assertEquals(
            "https://new-source.test/book/42",
            rule.evalJS("chapter.bookUrl").toString(),
        )
    }

    @Test
    fun `real Rhino source login helpers delegate to BookSource`() {
        val source = BookSource(
            bookSourceUrl = "https://source.test/login",
            bookSourceName = "登录桥接测试源",
        )

        val result = source.evalJS(
            "java.putLoginInfo('{\"user\":\"alice\"}'); java.getLoginInfo()",
        )

        assertEquals("{\"user\":\"alice\"}", result?.toString())
        assertEquals("{\"user\":\"alice\"}", source.getLoginInfo())
        assertTrue(source.evalJS("java.getLoginInfoMap().get('user') == 'alice'") as Boolean)
    }
}
