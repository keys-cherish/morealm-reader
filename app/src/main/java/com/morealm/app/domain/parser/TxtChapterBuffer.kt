package com.morealm.app.domain.parser

import java.io.InputStream
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicReference

/** An immutable byte window shared by foreground reading, prefetch and TTS. */
internal class TxtChapterBuffer(private val capacity: Int = 8 * 1024 * 1024) {
    init { require(capacity > 0) }

    private class Window(val key: String, val start: Long, val bytes: ByteArray, val size: Int) {
        fun contains(key: String, start: Long, end: Long): Boolean =
            this.key == key && start >= this.start && end - this.start <= size

        fun text(start: Long, length: Int, charset: Charset): String {
            val offset = (start - this.start).toInt()
            val available = minOf(length, size - offset)
            return if (available > 0) String(bytes, offset, available, charset) else ""
        }
    }

    private class State(val window: Window?)
    private val state = AtomicReference(State(null))
    private val refillLock = Any()

    fun read(key: String, start: Long, end: Long, charset: Charset, open: () -> InputStream?): String {
        require(start >= 0 && end >= start) { "Invalid TXT chapter byte range: $start..$end" }
        val span = end - start
        require(span <= Int.MAX_VALUE) { "TXT chapter is too large: $span bytes" }
        if (span == 0L) return ""
        val length = span.toInt()
        state.get().window?.takeIf { it.contains(key, start, end) }?.let {
            return it.text(start, length, charset)
        }

        return synchronized(refillLock) {
            val before = state.get()
            before.window?.takeIf { it.contains(key, start, end) }?.let {
                return@synchronized it.text(start, length, charset)
            }

            // An aligned window is useful for adjacent chapters, but it must
            // contain the entire requested chapter, including boundary crossings.
            val aligned = start / capacity * capacity
            val windowStart = if (end - aligned <= capacity) aligned else start
            val bufferSize = maxOf(capacity, length)
            val loaded = open()?.use { input ->
                if (!input.skipExactly(windowStart)) return@use null
                // Never refill a previously published array. Cache hits may be
                // reading it while another book/chapter is loaded on this thread.
                val bytes = ByteArray(bufferSize)
                var count = 0
                while (count < bytes.size) {
                    val n = input.read(bytes, count, bytes.size - count)
                    if (n < 0) break
                    if (n == 0) {
                        val byte = input.read()
                        if (byte < 0) break
                        bytes[count++] = byte.toByte()
                    } else {
                        count += n
                    }
                }
                Window(key, windowStart, bytes, count)
            } ?: return@synchronized ""

            // clear() replaces the state object even if it was already empty.
            // A load started before invalidation cannot republish stale bytes.
            state.compareAndSet(before, State(loaded))
            loaded.text(start, length, charset)
        }
    }

    fun clear() {
        state.set(State(null))
    }

    private fun InputStream.skipExactly(target: Long): Boolean {
        var remaining = target
        var discard: ByteArray? = null
        while (remaining > 0) {
            val skipped = skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
                continue
            }
            val buffer = discard ?: ByteArray(8192).also { discard = it }
            val read = read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read < 0) return false
            if (read == 0) {
                if (read() < 0) return false
                remaining--
            } else {
                remaining -= read
            }
        }
        return true
    }
}
