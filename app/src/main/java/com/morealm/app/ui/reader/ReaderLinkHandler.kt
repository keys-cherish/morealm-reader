package com.morealm.app.ui.reader

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.morealm.app.presentation.reader.EmbeddedAudioPlayer
import com.morealm.app.presentation.reader.ReaderViewModel
import kotlinx.coroutines.launch

/** 横排、滚动和竖排共用命中分流；切换书籍时释放上一册的音轨。 */
@Composable
internal fun rememberReaderLinkHandler(
    viewModel: ReaderViewModel,
    localPath: String?,
    centerToast: CenterToastState,
    showFootnote: (String) -> Unit,
): (String) -> Unit {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val screenScope = rememberCoroutineScope()
    val embeddedAudio = remember(localPath) {
        EmbeddedAudioPlayer(context.applicationContext, screenScope) { centerToast.show(it) }
    }
    DisposableEffect(embeddedAudio, lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) embeddedAudio.stop()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            embeddedAudio.stop()
        }
    }
    return fun(href: String) {
        if (href.startsWith("epub-audio:")) {
            val path = localPath ?: return
            embeddedAudio.toggle(Uri.parse(path), href.removePrefix("epub-audio:"))
            return
        }
        if (href.startsWith("http://", ignoreCase = true) ||
            href.startsWith("https://", ignoreCase = true)
        ) {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(href)))
            }.onFailure { centerToast.show("无法打开链接") }
            return
        }
        // 无 fragment 的整章链接 / 精确 navPoint 链接 = 目录超链接 → 跳章
        viewModel.chapter.resolveEpubLinkChapterIndex(href)?.let { idx ->
            viewModel.loadChapter(idx)
            return
        }
        screenScope.launch {
            val text = viewModel.chapter.resolveEpubLinkText(href)
            if (text != null) {
                showFootnote(text)
                return@launch
            }
            val fallbackIdx = viewModel.chapter.resolveEpubLinkChapterIndex(href, fallbackToFile = true)
            if (fallbackIdx != null) {
                viewModel.loadChapter(fallbackIdx)
            } else {
                centerToast.show("未找到链接目标")
            }
        }
    }
}
