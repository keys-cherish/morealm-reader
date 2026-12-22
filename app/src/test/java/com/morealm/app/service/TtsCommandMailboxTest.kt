package com.morealm.app.service

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsCommandMailboxTest {
    @Test
    fun `commands sent before service subscription retain order`() = runTest {
        val mailbox = TtsCommandMailbox()
        val meta = TtsEventBus.Command.UpdateMeta("书", "第一章")
        val load = TtsEventBus.Command.LoadAndPlay(
            bookTitle = "书",
            chapterTitle = "第一章",
            coverUrl = null,
            content = "正文",
            paragraphPositions = null,
            startChapterPosition = 0,
        )
        mailbox.offer(meta)
        mailbox.offer(load)

        val received = async { mailbox.flow().take(2).toList() }.await()

        assertEquals(listOf(meta, load), received)
    }

    @Test
    fun `consumed command is not replayed after a new service consumer starts`() = runTest {
        val mailbox = TtsCommandMailbox()
        val first = TtsEventBus.Command.SetSpeed(1.2f)
        mailbox.offer(first)
        assertEquals(listOf(first), mailbox.flow().take(1).toList())

        val next = TtsEventBus.Command.SetVoice("voice")
        mailbox.offer(next)
        assertEquals(listOf(next), mailbox.flow().take(1).toList())
    }

    @Test
    fun `stop removes pending playback so late subscription cannot start it`() = runTest {
        val mailbox = TtsCommandMailbox()
        mailbox.offer(TtsEventBus.Command.UpdateMeta("书", "第一章"))
        mailbox.offer(
            TtsEventBus.Command.LoadAndPlay(
                bookTitle = "书",
                chapterTitle = "第一章",
                coverUrl = null,
                content = "正文",
                paragraphPositions = null,
                startChapterPosition = 0,
            ),
        )
        mailbox.offer(TtsEventBus.Command.StopService)

        assertEquals(
            listOf(TtsEventBus.Command.StopService),
            mailbox.flow().take(1).toList(),
        )
    }

    @Test
    fun `pause removes pending load and play commands`() = runTest {
        val mailbox = TtsCommandMailbox()
        mailbox.offer(TtsEventBus.Command.Play)
        mailbox.offer(
            TtsEventBus.Command.LoadAndPlay(
                bookTitle = "书",
                chapterTitle = "第一章",
                coverUrl = null,
                content = "正文",
                paragraphPositions = null,
                startChapterPosition = 0,
            ),
        )
        mailbox.offer(TtsEventBus.Command.Pause)

        assertEquals(listOf(TtsEventBus.Command.Pause), mailbox.flow().take(1).toList())
    }

    @Test
    fun `new play after consumed stop works before new service subscribes`() = runTest {
        val mailbox = TtsCommandMailbox()
        mailbox.offer(TtsEventBus.Command.StopService)
        assertEquals(
            listOf(TtsEventBus.Command.StopService),
            mailbox.flow().take(1).toList(),
        )

        mailbox.prepareForPlayback()
        val fresh = TtsEventBus.Command.LoadAndPlay(
            bookTitle = "新书",
            chapterTitle = "第一章",
            coverUrl = null,
            content = "正文",
            paragraphPositions = null,
            startChapterPosition = 0,
        )
        mailbox.offer(fresh)

        assertEquals(listOf(fresh), mailbox.flow().take(1).toList())
    }

    @Test
    fun `stop stays ahead when play request arrives before old consumer exits`() = runTest {
        val mailbox = TtsCommandMailbox()
        mailbox.offer(TtsEventBus.Command.StopService)
        mailbox.prepareForPlayback()
        val meta = TtsEventBus.Command.UpdateMeta("新书", "第一章")
        val load = TtsEventBus.Command.LoadAndPlay(
            bookTitle = "新书",
            chapterTitle = "第一章",
            coverUrl = null,
            content = "正文",
            paragraphPositions = null,
            startChapterPosition = 0,
        )
        mailbox.offer(meta)
        mailbox.offer(load)

        assertEquals(
            listOf(TtsEventBus.Command.StopService, meta, load),
            mailbox.flow().take(3).toList(),
        )
    }

    @Test
    fun `failed startup cancels its pending generation before a later request`() = runTest {
        val mailbox = TtsCommandMailbox()
        val failed = mailbox.prepareForPlayback()
        mailbox.offer(TtsEventBus.Command.UpdateMeta("旧书", "旧章"))
        mailbox.offer(
            TtsEventBus.Command.LoadAndPlay(
                bookTitle = "旧书",
                chapterTitle = "旧章",
                coverUrl = null,
                content = "旧正文",
                paragraphPositions = null,
                startChapterPosition = 0,
            ),
        )
        mailbox.cancelPlaybackGeneration(failed.id)

        mailbox.prepareForPlayback()
        val fresh = TtsEventBus.Command.SpeakOneShot("新请求")
        mailbox.offer(fresh)

        assertEquals(listOf(fresh), mailbox.flow().take(1).toList())
    }

    @Test
    fun `stop handoff detects a newer playback generation`() = runTest {
        val mailbox = TtsCommandMailbox()
        mailbox.offer(TtsEventBus.Command.StopService)
        val waiting = async { mailbox.awaitPlaybackAfterStop(timeoutMs = 1_000L) }
        val generation = mailbox.prepareForPlayback()
        mailbox.offer(TtsEventBus.Command.LoadAndPlay(
            bookTitle = "新书",
            chapterTitle = "第一章",
            coverUrl = null,
            content = "正文",
            paragraphPositions = null,
            startChapterPosition = 0,
        ))

        assertTrue(waiting.await())
        assertTrue(generation.restartService)
    }

    @Test
    fun `stop handoff ends when newer startup generation is cancelled`() = runTest {
        val mailbox = TtsCommandMailbox()
        mailbox.offer(TtsEventBus.Command.StopService)
        val waiting = async { mailbox.awaitPlaybackAfterStop(timeoutMs = 1_000L) }
        val generation = mailbox.prepareForPlayback()
        mailbox.cancelPlaybackGeneration(generation.id)

        assertFalse(waiting.await())
    }
}
