package com.morealm.app.domain.parser

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TxtChapterBufferTest {
    @Test fun `chapter crossing the window boundary is returned in full`() {
        val bytes = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ".toByteArray()
        val cache = TxtChapterBuffer(capacity = 32)
        val result = cache.read("book", 28, 46, Charsets.UTF_8) { ByteArrayInputStream(bytes) }
        assertEquals(String(bytes, 28, 18), result)
    }

    @Test fun `chapter larger than the normal window is not truncated`() {
        val bytes = "正文内容".repeat(20).toByteArray()
        val cache = TxtChapterBuffer(capacity = 16)
        assertEquals(String(bytes), cache.read("book", 0, bytes.size.toLong(), Charsets.UTF_8) {
            ByteArrayInputStream(bytes)
        })
    }

    @Test fun `provider with zero skip still reads the requested chapter not file start`() {
        val bytes = "早期章节0123456789目标章节ABCDEFGHIJKLMNOPQRSTUVWXYZ".toByteArray()
        val cache = TxtChapterBuffer(capacity = 16)
        val start = "早期章节0123456789".toByteArray().size
        val end = start + "目标章节".toByteArray().size
        val result = cache.read("book", start.toLong(), end.toLong(), Charsets.UTF_8) {
            object : ByteArrayInputStream(bytes) {
                override fun skip(n: Long): Long = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 3))
            }
        }
        assertEquals("目标章节", result)
    }

    @Test fun `cache hits retain original bytes during a concurrent refill`() {
        val bytes = ByteArray(64) { if (it < 32) 'A'.code.toByte() else 'B'.code.toByte() }
        val cache = TxtChapterBuffer(capacity = 32)
        assertEquals("AAAAAAAA", cache.read("book", 0, 8, Charsets.UTF_8) { ByteArrayInputStream(bytes) })
        val filled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val next = worker.submit<String> {
                cache.read("book", 32, 40, Charsets.UTF_8) {
                    object : ByteArrayInputStream(bytes) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val count = super.read(b, off, len)
                            filled.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            return count
                        }
                    }
                }
            }
            assertTrue(filled.await(5, TimeUnit.SECONDS))
            // The refill has written B bytes but has not published its metadata.
            // Reusing the old array would return BBBBBBBB under the old A window.
            assertEquals("AAAAAAAA", cache.read("book", 0, 8, Charsets.UTF_8) { error("Expected cache hit") })
            release.countDown()
            assertEquals("BBBBBBBB", next.get(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun `clear during a load prevents old bytes being republished`() {
        val cache = TxtChapterBuffer(capacity = 16)
        val loaded = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val pending = worker.submit<String> {
                cache.read("book", 0, 3, Charsets.UTF_8) {
                    object : ByteArrayInputStream("old".toByteArray()) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val count = super.read(b, off, len)
                            if (count > 0) {
                                loaded.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                            }
                            return count
                        }
                    }
                }
            }
            assertTrue(loaded.await(5, TimeUnit.SECONDS))
            cache.clear()
            release.countDown()
            assertEquals("old", pending.get(5, TimeUnit.SECONDS))
            assertEquals("new", cache.read("book", 0, 3, Charsets.UTF_8) { ByteArrayInputStream("new".toByteArray()) })
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun `different books and EOF never reuse another chapter bytes`() {
        val cache = TxtChapterBuffer(capacity = 16)
        assertEquals("first", cache.read("one", 0, 5, Charsets.UTF_8) { ByteArrayInputStream("first".toByteArray()) })
        assertEquals("other", cache.read("two", 0, 5, Charsets.UTF_8) { ByteArrayInputStream("other".toByteArray()) })
        assertEquals("", cache.read("one", 32, 40, Charsets.UTF_8) { ByteArrayInputStream("short".toByteArray()) })
    }
}
