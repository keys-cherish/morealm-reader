package com.morealm.app.ui.reader.vertical

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.webkit.*
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.Keep
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.ReaderStyle
import com.morealm.app.domain.parser.EpubVerticalDocument
import com.morealm.app.presentation.reader.ReaderHostRestoreTarget
import com.morealm.app.ui.reader.page.animation.PageAnimType
import com.morealm.app.ui.reader.renderer.ReaderPageDirection
import com.morealm.app.ui.reader.renderer.SimulationReadView
import com.morealm.app.ui.reader.renderer.scroll.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLConnection

/** 原书 CSS 竖排交给系统排版器；应用控制导航、资源访问、进度和既有仿真翻页。 */
@Composable
internal fun EpubVerticalReaderView(
    book: Book, chapter: BookChapter, style: ReaderStyle, direction: String,
    foreground: Color, background: Color, backgroundImage: String, customFont: String,
    info: ScrollCanvasInfoBarConfig, target: ReaderHostRestoreTarget, contentVersion: Long,
    mode: PageAnimType, enabled: Boolean, overrideTypography: Boolean, hideImages: Boolean, blockedImages: Set<String>,
    traditional: Boolean, startFromLastPage: Boolean,
    transformText: (String) -> String,
    onProgress: (Int, Int, String) -> Unit, onRestored: () -> Unit,
    onMenu: () -> Unit, onNext: () -> Unit, onPrevious: () -> Unit,
    onLink: (String) -> Unit, onImage: (String) -> Unit,
    onImageLongPress: (String, Offset) -> Unit,
    pageTurnCommand: ReaderPageDirection?, onCommandConsumed: () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val bookUri = remember(book.localPath) { Uri.parse(book.localPath) }
    var error by remember(book.id, chapter.url) { mutableStateOf<String?>(null) }
    val document by produceState<EpubVerticalDocument?>(null, book.id, chapter.url, contentVersion) {
        try {
            value = withContext(Dispatchers.IO) { EpubVerticalDocument.load(context, bookUri, chapter, transformText) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.localizedMessage ?: "章节加载失败" }
    }
    val native = remember(book.id) { VerticalEpubView(context, bookUri) }
    DisposableEffect(native) { onDispose { native.close() } }
    var page by remember(chapter.url) { mutableIntStateOf(0) }
    var pages by remember(chapter.url) { mutableIntStateOf(1) }
    val topExtra = if (info.headerHasContent()) 28 + with(density) { WindowInsets.statusBars.getTop(this).toDp().value.toInt() } else 0
    val bottomExtra = if (info.footerHasContent()) 28 + with(density) { WindowInsets.navigationBars.getBottom(this).toDp().value.toInt() } else 0
    Box(Modifier.fillMaxSize()) {
        val currentDocument = document?.takeIf { it.baseUrl == "${EpubVerticalDocument.ORIGIN}/${chapter.url.substringBefore('#').trimStart('/')}" &&
            it.fragment == Uri.decode(chapter.url.substringAfter('#', "")) }
        AndroidView(factory = { native }, modifier = Modifier.fillMaxSize(), update = { view ->
            view.readerEnabled = enabled && currentDocument != null
            view.onMenu = onMenu; view.onNext = onNext; view.onPrevious = onPrevious; view.onLink = onLink
            view.onRestored = { if (currentDocument != null) onRestored() }
            view.onPosition = { cp, p, count, snippet ->
                if (currentDocument != null) {
                    page = p; pages = count
                    onProgress(cp, if (count <= 1) 100 else p * 100 / (count - 1), snippet)
                }
            }
            view.onImage = { src, point, long -> scope.launch {
                val local = withContext(Dispatchers.IO) { EpubVerticalDocument.exportImage(context, bookUri, src) }
                local?.let { if (long) onImageLongPress(it, point) else onImage(it) }
            } }
            currentDocument?.let { doc ->
                val key = listOf(doc, style, direction, foreground, background, backgroundImage, customFont,
                    topExtra, bottomExtra, overrideTypography, hideImages, blockedImages, target.token, mode, traditional, density.fontScale)
                val config = JSONObject().apply {
                    put("left", style.paddingLeft); put("right", style.paddingRight)
                    put("top", style.paddingTop + topExtra); put("bottom", style.paddingBottom + bottomExtra)
                    put("fontSize", style.textSize * density.fontScale); put("lineHeight", style.lineHeight)
                    put("letterSpacing", style.letterSpacing); put("indent", style.paragraphIndent.length)
                    put("paragraphSpacing", style.paragraphSpacing / 10f)
                    put("direction", if (direction == "vertical_lr") "vertical-lr" else "vertical-rl")
                    put("foreground", cssColor(foreground)); put("background", cssColor(background))
                    put("overrideTypography", overrideTypography); put("hideImages", hideImages)
                    put("continuous", mode == PageAnimType.SCROLL)
                    put("blockedImages", org.json.JSONArray(blockedImages.toList()))
                    put("customFont", customFont.isNotBlank()); put("backgroundImage", backgroundImage.isNotBlank())
                    put("language", if (traditional) "zh-Hant" else "")
                    put("fragment", doc.fragment); put("endFragment", doc.endFragment)
                    put("position", target.chapterPosition); put("progress", target.chapterProgress)
                    put("snippet", target.anchorSnippet); put("lastPage", startFromLastPage)
                }
                view.display(key, doc, config, target.token, mode, customFont, backgroundImage, background.toArgb())
            }
        })
        VerticalReaderInfoBars(info, chapter.title, chapter.index, page, pages)
        error?.let { Text(it, modifier = Modifier.align(Alignment.Center).padding(24.dp), color = foreground) }
    }
    LaunchedEffect(pageTurnCommand) {
        pageTurnCommand?.let { native.turn(it == ReaderPageDirection.NEXT); onCommandConsumed() }
    }
}

private fun cssColor(color: Color): String = "#%06X".format(color.toArgb() and 0xffffff)

@SuppressLint("SetJavaScriptEnabled")
private class VerticalEpubView(context: Context, private val bookUri: Uri) : FrameLayout(context) {
    private val web = WebView(context)
    private val veil = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY; visibility = GONE }
    private val curl = SimulationReadView(context).apply { visibility = GONE }
    var readerEnabled = true
    var onMenu: () -> Unit = {}
    var onNext: () -> Unit = {}
    var onPrevious: () -> Unit = {}
    var onLink: (String) -> Unit = {}
    var onImage: (String, Offset, Boolean) -> Unit = { _, _, _ -> }
    var onRestored: () -> Unit = {}
    var onPosition: (Int, Int, Int, String) -> Unit = { _, _, _, _ -> }
    private var renderKey: Any? = null
    private var documentDirectory = ""
    private var version = ""
    private var mode = PageAnimType.NONE
    private var rightToLeft = true
    private var token = 0L
    private var appliedToken = 0L
    private var ready = false
    private var closed = false
    private var preparing = false
    private var snapshotVersion = 0
    private var page = 0
    private var pageCount = 1
    private var position = 0
    private var snippet = ""
    private var customFont = ""
    private var backgroundImage = ""
    private var down = Offset.Zero
    private val snapshots = linkedMapOf<Int, Bitmap>()

    init {
        addView(web, LayoutParams(-1, -1)); addView(veil, LayoutParams(-1, -1)); addView(curl, LayoutParams(-1, -1))
        // 只执行随应用打包的排版桥。书籍脚本、事件属性、嵌入浏览器在解析阶段移除。
        web.settings.javaScriptEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.settings.defaultTextEncodingName = "UTF-8"
        web.settings.setSupportZoom(false)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
        web.addJavascriptInterface(Bridge(), "MorealmReader")
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    com.morealm.app.core.log.AppLog.warn("VerticalEpub", "${message.lineNumber()}: ${message.message()}")
                }
                return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest): WebResourceResponse? {
                if (request.url.host != "epub.morealm.invalid") return null
                val path = request.url.path.orEmpty().removePrefix("/")
                val bytes = runCatching {
                    when (path) {
                        "__reader/vertical.js" -> context.assets.open("reader/vertical-epub.js").use { it.readBytes() }
                        "__reader/font" -> selectedBytes(customFont)
                        "__reader/background" -> selectedBytes(backgroundImage)
                        else -> EpubVerticalDocument.resource(context, bookUri, path)
                    }
                }.getOrNull() ?: return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                val mime = when (path) {
                    "__reader/vertical.js" -> "application/javascript"
                    "__reader/font" -> "font/ttf"
                    "__reader/background" -> "image/jpeg"
                    else -> URLConnection.guessContentTypeFromName(path) ?: "application/octet-stream"
                }
                return WebResourceResponse(mime, "UTF-8", ByteArrayInputStream(bytes))
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.host == "epub.morealm.invalid") {
                    // ReaderLinkHandler resolves links against chapter.url. WebView already
                    // resolved them once: convert back to a relative path before dispatch.
                    val path = uri.encodedPath.orEmpty().trimStart('/')
                    val relative = if (path.startsWith(documentDirectory)) path.removePrefix(documentDirectory)
                        else "../".repeat(documentDirectory.count { it == '/' }) + path
                    onLink(relative + (uri.encodedFragment?.let { "#$it" } ?: ""))
                } else if (uri.scheme == "https" || uri.scheme == "http") onLink(uri.toString())
                return true
            }
        }
        val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val hit = web.hitTestResult
                if (hit.type == WebView.HitTestResult.IMAGE_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                    hit.extra?.let { onImage(it, Offset(e.x, e.y), false) }; return true
                }
                if (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) return false
                when {
                    e.x < width / 3f -> turn(false)
                    e.x > width * 2f / 3f -> turn(true)
                    else -> onMenu()
                }
                return true
            }
            override fun onFling(start: MotionEvent?, end: MotionEvent, vx: Float, vy: Float): Boolean {
                if (mode == PageAnimType.SCROLL) return false
                turn(if (rightToLeft) vx > 0 else vx < 0); return true
            }
        })
        web.setOnTouchListener { _, event ->
            if (!readerEnabled || !ready || preparing) true else {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) down = Offset(event.x, event.y)
                val consumed = gestures.onTouchEvent(event) &&
                    (event.actionMasked == MotionEvent.ACTION_UP ||
                        mode != PageAnimType.SCROLL && event.actionMasked == MotionEvent.ACTION_MOVE)
                // WebView saw DOWN. Consuming its UP without CANCEL leaves a pending long press
                // that selects text on the page we just turned to.
                if (consumed && event.actionMasked == MotionEvent.ACTION_UP) {
                    val cancel = MotionEvent.obtain(event)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    web.onTouchEvent(cancel)
                    cancel.recycle()
                }
                consumed
            }
        }
        web.setOnLongClickListener {
            val hit = web.hitTestResult
            if (hit.type == WebView.HitTestResult.IMAGE_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                hit.extra?.let { onImage(it, down, true) }; true
            } else false
        }
        curl.onTapCenter = { onMenu() }; curl.onTapNext = { onNext() }; curl.onTapPrev = { onPrevious() }
        curl.canTurnNext = { page + 1 < pageCount }; curl.canTurnPrev = { page > 0 }
        curl.shouldGateTouch = { !readerEnabled || preparing || !ready }
        curl.bitmapProvider = { offset, _, _ -> snapshots[page + offset] }
        curl.onPageTurnCompleted = { next ->
            page = (page + if (next) 1 else -1).coerceIn(0, pageCount - 1)
            web.evaluateJavascript("MorealmPage.show($page,false,false)") { prepareSnapshots() }
        }
    }

    private fun selectedBytes(value: String): ByteArray? {
        if (value.isBlank()) return null
        val uri = Uri.parse(value)
        return if (uri.scheme == null || uri.scheme == "file") File(requireNotNull(uri.path)).readBytes()
        else context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (ready && oldw > 0 && oldh > 0 && (w != oldw || h != oldh)) {
            snapshots.clear(); snapshotVersion++
            web.postOnAnimation {
                if (!closed) web.evaluateJavascript("if(window.MorealmPage) MorealmPage.relayout($position,${JSONObject.quote(snippet)})", null)
            }
        }
    }

    fun display(key: Any, document: EpubVerticalDocument, config: JSONObject, restoreToken: Long,
        animation: PageAnimType, font: String, background: String, color: Int) {
        if (renderKey == key || closed) return
        if (ready) snapshot()?.let { veil.setImageBitmap(it); veil.visibility = VISIBLE }
        documentDirectory = Uri.parse(document.baseUrl).encodedPath.orEmpty().trimStart('/').let {
            it.take(it.lastIndexOf('/') + 1)
        }
        renderKey = key; mode = animation; token = restoreToken; ready = false
        rightToLeft = config.optString("direction") == "vertical-rl"
        snapshotVersion++; preparing = false; snapshots.clear(); curl.visibility = GONE
        customFont = font; backgroundImage = background
        web.setBackgroundColor(color); setBackgroundColor(color); curl.bgMeanColor = color
        if (restoreToken == appliedToken && appliedToken != 0L) {
            config.put("position", position); config.put("snippet", snippet); config.put("lastPage", false)
        }
        version = java.util.UUID.randomUUID().toString()
        config.put("version", version)
        val encoded = config.toString().replace("<", "\\u003c").replace(">", "\\u003e")
        val bridge = "<meta http-equiv=\"Content-Security-Policy\" content=\"script-src 'nonce-$version'; object-src 'none'; frame-src 'none'\">" +
            "<script id=\"morealm-reader-config\" nonce=\"$version\" type=\"application/json\">$encoded</script>" +
            "<script nonce=\"$version\" src=\"${EpubVerticalDocument.ORIGIN}/__reader/vertical.js\" defer></script>"
        web.loadDataWithBaseURL(document.baseUrl, document.html.replace("</head>", "$bridge</head>"), "text/html", "UTF-8", null)
    }

    fun turn(next: Boolean) {
        if (!readerEnabled || !ready || preparing) return
        val target = page + if (next) 1 else -1
        if (target !in 0 until pageCount) { if (next) onNext() else onPrevious(); return }
        if (mode == PageAnimType.SIMULATION) { curl.keyTurnPage(next); return }
        if (mode == PageAnimType.COVER) snapshot()?.let { veil.setImageBitmap(it); veil.translationX = 0f; veil.visibility = VISIBLE }
        val smooth = mode == PageAnimType.SLIDE || mode == PageAnimType.SCROLL || mode == PageAnimType.SLIDE_VERTICAL
        web.evaluateJavascript("MorealmPage.show($target,false,$smooth)") {
            if (mode == PageAnimType.COVER) visualReady {
                veil.animate().translationX(if (next) -width.toFloat() else width.toFloat()).setDuration(180)
                    .withEndAction { veil.visibility = GONE; veil.translationX = 0f; veil.setImageDrawable(null) }.start()
            }
        }
    }

    private fun snapshot(): Bitmap? = if (width <= 0 || height <= 0) null else
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { web.draw(android.graphics.Canvas(it)) }

    private fun visualReady(action: () -> Unit) {
        val current = version
        if (Build.VERSION.SDK_INT >= 23) web.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) { if (!closed && version == current) action() }
        }) else web.postOnAnimation { if (!closed && version == current) action() }
    }

    private fun prepareSnapshots() {
        if (mode != PageAnimType.SIMULATION || !ready) return
        preparing = true
        val sequence = ++snapshotVersion
        val center = page
        val targets = listOf(center, center - 1, center + 1).filter { it in 0 until pageCount }
        snapshots.keys.retainAll(targets.toSet())
        fun collect(index: Int) {
            if (closed || sequence != snapshotVersion) return
            if (index == targets.size) {
                web.evaluateJavascript("MorealmPage.show($center,true,false)") { visualReady {
                    if (sequence == snapshotVersion) {
                        preparing = false; curl.visibility = VISIBLE
                        curl.setIdleBitmap(version to center, true) { snapshots[center] }
                        veil.visibility = GONE; veil.setImageDrawable(null)
                    }
                } }
                return
            }
            val target = targets[index]
            if (snapshots.containsKey(target)) { collect(index + 1); return }
            web.evaluateJavascript("MorealmPage.show($target,true,false)") { visualReady {
                snapshot()?.let { snapshots[target] = it }
                collect(index + 1)
            } }
        }
        collect(0)
    }

    fun close() {
        closed = true; snapshotVersion++
        veil.animate().cancel(); snapshots.clear()
        web.stopLoading(); web.removeJavascriptInterface("MorealmReader"); web.destroy()
    }

    @Keep
    inner class Bridge {
        @JavascriptInterface fun onPosition(id: String, cp: Int, p: Int, count: Int, text: String) {
            post {
                if (closed || id != version) return@post
                position = cp.coerceAtLeast(0); pageCount = count.coerceAtLeast(1); page = p.coerceIn(0, pageCount - 1); snippet = text
                this@VerticalEpubView.onPosition(position, page, pageCount, snippet)
            }
        }
        @JavascriptInterface fun onReady(id: String) {
            post {
                if (closed || id != version) return@post
                ready = true; appliedToken = token; onRestored()
                if (mode == PageAnimType.SIMULATION) prepareSnapshots()
                else visualReady { veil.visibility = GONE; veil.setImageDrawable(null) }
            }
        }
    }
}
