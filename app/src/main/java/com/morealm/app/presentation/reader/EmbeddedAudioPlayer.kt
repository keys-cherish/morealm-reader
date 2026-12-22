package com.morealm.app.presentation.reader

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import com.morealm.app.domain.parser.EpubParser
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class EmbeddedAudioPlayer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val feedback: (String) -> Unit,
) {
    private var pending: Job? = null
    private var player: MediaPlayer? = null
    private var current: String? = null
    private var ready = false

    fun stop() {
        pending?.cancel()
        pending = null
        current = null
        ready = false
        player?.release()
        player = null
    }

    fun toggle(book: Uri, href: String) {
        val previous = player
        if (current == href && previous != null) {
            if (!ready) return
            if (previous.isPlaying) {
                previous.pause()
                feedback("音频已暂停")
            } else {
                previous.start()
                feedback("继续播放")
            }
            return
        }
        stop()
        current = href
        val next = MediaPlayer()
        player = next
        next.setOnPreparedListener {
            if (player === it) {
                ready = true
                it.start()
                feedback("音频播放中，再次点击暂停")
            }
        }
        next.setOnCompletionListener { if (player === it) stop() }
        next.setOnErrorListener { mp, _, _ ->
            if (player === mp) {
                stop()
                feedback("无法播放书内音频")
            }
            true
        }
        pending = scope.launch {
            var file: File? = null
            try {
                // 压缩的音轨不能直接 seek。流式落到私有临时文件，避免整段音频常驻堆内存。
                withContext(Dispatchers.IO) {
                    val name = requireNotNull(EpubParser.audioEntry(context, book, href))
                    val tmp = File.createTempFile("epub-audio-", ".tmp", context.cacheDir)
                    file = tmp
                    ZipInputStream(requireNotNull(context.contentResolver.openInputStream(book))).use { zip ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val entry = requireNotNull(zip.nextEntry)
                            if (entry.name == name) break
                        }
                        tmp.outputStream().use { output ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = zip.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                }
                requireNotNull(file).inputStream().use { next.setDataSource(it.fd) }
                next.prepareAsync()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (player === next) {
                    stop()
                    feedback("无法读取书内音频")
                }
            } finally {
                file?.delete()
            }
        }
    }
}
