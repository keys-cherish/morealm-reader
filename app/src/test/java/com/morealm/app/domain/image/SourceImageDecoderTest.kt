package com.morealm.app.domain.image

import android.app.Application
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.rule.ContentRule
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class SourceImageDecoderTest {
    @Test
    fun `AES cover decoder accepts raw encrypted response bytes`() {
        val key = "0123456789abcdef"
        val iv = "fedcba9876543210"
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8l0AAAAASUVORK5CYII=")
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"),
            javax.crypto.spec.IvParameterSpec(iv.toByteArray(Charsets.UTF_8)))
        val source = BookSource(
            bookSourceUrl = "https://cover.test",
            coverDecodeJs = "java.createSymmetricCrypto('AES/CBC/PKCS5Padding', '$key', '$iv').decrypt(result)",
        )
        assertArrayEquals(png, SourceImageDecoder.decode(
            SourceImageData("https://cover.test/image", source.bookSourceUrl, source, isCover = true),
            cipher.doFinal(png),
        ))
    }


    @Test
    fun `rhino decoder receives book chapter result and src and transforms bytes`() {
        val source = BookSource(
            bookSourceUrl = "aggregate://book-mix",
            coverDecodeJs = """
                result[0] = result[0] + 1;
                if (book.title != 'Decoded book') throw 'book context missing';
                if (chapter.title != 'Chapter 1') throw 'chapter context missing';
                if (src != 'https://img.test/encoded') throw 'src context missing';
                result;
            """.trimIndent(),
        )
        val book = Book(id = "book-1", title = "Decoded book")
        val chapter = BookChapter(
            id = "chapter-1",
            bookId = book.id,
            index = 0,
            title = "Chapter 1",
        )
        val data = SourceImageData(
            src = "https://img.test/encoded",
            sourceIdentity = source.bookSourceUrl,
            source = source,
            book = book,
            chapter = chapter,
            isCover = true,
        )

        assertArrayEquals(
            byteArrayOf(2, 9),
            SourceImageDecoder.decode(data, byteArrayOf(1, 9)),
        )
    }

    @Test
    fun `missing decoder rule is a byte no-op`() {
        val source = BookSource(bookSourceUrl = "aggregate://plain")
        val data = SourceImageData(
            src = "https://img.test/plain",
            sourceIdentity = source.bookSourceUrl,
            source = source,
        )
        val bytes = byteArrayOf(4, 5, 6)

        assertSame(bytes, SourceImageDecoder.decode(data, bytes))
    }

    @Test
    fun `content decoder selects imageDecode instead of coverDecodeJs`() {
        val source = BookSource(
            bookSourceUrl = "aggregate://content",
            coverDecodeJs = "result[0] = 99; result;",
            ruleContent = ContentRule(imageDecode = "result[0] = result[0] + 2; result;"),
        )
        val data = SourceImageData(
            src = "https://img.test/chapter",
            sourceIdentity = source.bookSourceUrl,
            source = source,
            isCover = false,
        )

        assertArrayEquals(byteArrayOf(3), SourceImageDecoder.decode(data, byteArrayOf(1)))
    }

    @Test
    fun `decode failure is explicit and does not return original bytes`() {
        val source = BookSource(
            bookSourceUrl = "aggregate://broken",
            coverDecodeJs = "throw 'bad image';",
        )
        val data = SourceImageData(
            src = "https://img.test/broken",
            sourceIdentity = source.bookSourceUrl,
            source = source,
            isCover = true,
        )

        val failure = assertThrows(SourceImageDecodeException::class.java) {
            SourceImageDecoder.decode(data, byteArrayOf(1))
        }
        assertEquals("image decode script failed for source='aggregate://broken' src='https://img.test/broken'", failure.message)
    }

    @Test
    fun `cache identity includes explicit source and image kind`() {
        val first = BookSource(bookSourceUrl = "aggregate://first")
        val second = BookSource(bookSourceUrl = "aggregate://second")
        val firstCover = SourceImageData("https://cdn.test/a", first.bookSourceUrl, first, isCover = true)
        val firstRawCover = SourceImageData(
            "https://cdn.test/a",
            first.bookSourceUrl,
            first,
            isCover = true,
            applyDecodeRules = false,
        )
        val secondCover = SourceImageData("https://cdn.test/a", second.bookSourceUrl, second, isCover = true)
        val firstContent = SourceImageData("https://cdn.test/a", first.bookSourceUrl, first, isCover = false)

        assertEquals(false, firstCover.cacheKey() == secondCover.cacheKey())
        assertEquals(false, firstCover.cacheKey() == firstRawCover.cacheKey())
        assertEquals(false, firstCover.cacheKey() == firstContent.cacheKey())

        val bookWithVariable = Book(id = "book", title = "book", variable = "{\"token\":\"a\"}")
        val bookWithOtherVariable = bookWithVariable.copy(variable = "{\"token\":\"b\"}")
        val variableA = SourceImageData("https://cdn.test/a", first.bookSourceUrl, first, bookWithVariable)
        val variableB = SourceImageData("https://cdn.test/a", first.bookSourceUrl, first, bookWithOtherVariable)
        assertEquals(false, variableA.cacheKey() == variableB.cacheKey())

        val bookWithOtherTitle = bookWithVariable.copy(title = "other title")
        val titleA = SourceImageData("https://cdn.test/a", first.bookSourceUrl, first, bookWithVariable)
        val titleB = SourceImageData("https://cdn.test/a", first.bookSourceUrl, first, bookWithOtherTitle)
        assertEquals(false, titleA.cacheKey() == titleB.cacheKey())

        val chapterA = BookChapter("chapter-a", bookWithVariable.id, 0, "Chapter A", "https://book.test/a")
        val chapterB = chapterA.copy(title = "Chapter B", url = "https://book.test/b")
        val chapterDataA = SourceImageData(
            "https://cdn.test/a",
            first.bookSourceUrl,
            first,
            bookWithVariable,
            chapterA,
        )
        val chapterDataB = SourceImageData(
            "https://cdn.test/a",
            first.bookSourceUrl,
            first,
            bookWithVariable,
            chapterB,
        )
        assertEquals(false, chapterDataA.cacheKey() == chapterDataB.cacheKey())
    }

    @Test
    fun `verification image bypasses configured decoder while retaining source context`() {
        val source = BookSource(
            bookSourceUrl = "aggregate://verification",
            coverDecodeJs = "throw 'captcha must not be decoded';",
            ruleContent = ContentRule(imageDecode = "throw 'captcha must not be decoded';"),
        )
        val data = SourceImageData(
            src = "https://img.test/captcha",
            sourceIdentity = source.bookSourceUrl,
            source = source,
            isCover = true,
            applyDecodeRules = false,
        )
        val bytes = byteArrayOf(7, 8, 9)

        assertSame(bytes, SourceImageDecoder.decode(data, bytes))
    }

    @Test
    fun `registry resolves the explicit aggregate identity without a host lookup`() {
        val source = BookSource(
            bookSourceUrl = "aggregate://same-host-source",
            coverDecodeJs = "result[0] = 8; result;",
        )
        SourceImageContext.clear()
        try {
            SourceImageContext.register(source)
            val data = SourceImageData(
                src = "https://shared-cdn.test/cover",
                sourceIdentity = source.bookSourceUrl,
                isCover = true,
            )
            assertArrayEquals(byteArrayOf(8), SourceImageDecoder.decode(data, byteArrayOf(1)))
        } finally {
            SourceImageContext.clear()
        }
    }

    @Test
    fun `missing source identity fails instead of guessing by host`() {
        val data = SourceImageData(
            src = "https://shared-cdn.test/cover",
            sourceIdentity = "aggregate://not-registered",
            isCover = true,
        )
        assertThrows(SourceImageContext.MissingSourceException::class.java) {
            SourceImageDecoder.decode(data, byteArrayOf(1))
        }
    }
}
