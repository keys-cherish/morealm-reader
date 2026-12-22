package com.morealm.app.presentation.reader

import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsContentPreparationTest {
    @Test
    fun `empty initial chapter requests a reload`() {
        assertTrue(TtsContentPreparation.needsChapterReload("", "chapter.xhtml"))
    }

    @Test
    fun `reader empty placeholder requests a reload instead of being spoken`() {
        assertTrue(
            TtsContentPreparation.needsChapterReload(
                EMPTY_CONTENT_PLACEHOLDER,
                "chapter.xhtml",
            ),
        )
    }

    @Test
    fun `html text is considered readable after tts cleaning`() {
        val cleaned = TtsContentPreparation.clean("<p>第一段正文</p><br><p>第二段</p>")

        assertTrue(TtsContentPreparation.hasReadableText(cleaned))
        assertFalse(TtsContentPreparation.needsChapterReload(cleaned, "chapter.xhtml"))
    }

    @Test
    fun `reader error chapter is never used as tts input`() {
        assertTrue(
            TtsContentPreparation.needsChapterReload(
                "正文加载失败\n\n网络超时",
                "morealm:error:book",
            ),
        )
    }

    @Test
    fun `local parser empty marker is not treated as readable text`() {
        assertTrue(
            TtsContentPreparation.needsChapterReload(
                "（本章暂无内容）\n该章节可能是分隔页。",
                "local-chapter",
            ),
        )
    }

    @Test
    fun `media source marker is not treated as chapter prose`() {
        assertTrue(
            TtsContentPreparation.needsChapterReload(
                "（该书源返回的是音频、图片、视频或临时媒体链接，不是可阅读的文本内容）",
                "chapter",
            ),
        )
    }

    @Test
    fun `single character line matches host paragraph filtering`() {
        assertTrue(TtsContentPreparation.needsChapterReload("啊", "chapter"))
    }

    @Test
    fun `reload identity rejects a source switch with the same book and chapter index`() {
        val book = Book(
            id = "book",
            title = "书",
            sourceUrl = "https://source-a.test",
            bookUrl = "https://source-a.test/book",
        )
        val chapter = BookChapter(
            id = "book#0",
            bookId = book.id,
            index = 0,
            title = "第一章",
            url = "https://source-a.test/chapter-1",
        )
        val identity = TtsRequestIdentity.from(book, 0, chapter)
        val switchedBook = book.copy(
            sourceUrl = "https://source-b.test",
            bookUrl = "https://source-b.test/book",
        )

        assertTrue(identity.matches(book, 0, chapter))
        assertFalse(identity.matches(switchedBook, 0, chapter))
    }
}
