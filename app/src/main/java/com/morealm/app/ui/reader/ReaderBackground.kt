package com.morealm.app.ui.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.morealm.app.domain.render.BgImageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberReaderBackground(uri: String, width: Int, height: Int): BgImageManager.BgEntry? {
    if (uri.isBlank() || width <= 0 || height <= 0) return null
    val context = LocalContext.current.applicationContext
    // 换主题或尺寸时不复用上一张图。解码和取色都不能阻塞翻页所在的主线程。
    var image by remember(uri, width, height) {
        mutableStateOf(BgImageManager.cachedBackground(uri, width, height))
    }
    LaunchedEffect(uri, width, height) {
        if (image == null) {
            image = withContext(Dispatchers.IO) {
                BgImageManager.getBgBitmap(context, uri, width, height)
            }
        }
    }
    return image
}
