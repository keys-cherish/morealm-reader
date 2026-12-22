package com.morealm.app.ui.reader.vertical

import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.render.*
import com.morealm.app.ui.reader.page.animation.CoverPager
import com.morealm.app.ui.reader.page.animation.PageAnimType
import com.morealm.app.ui.reader.page.animation.SlidePager
import com.morealm.app.ui.reader.renderer.ReaderInfoBar
import com.morealm.app.ui.reader.renderer.ReaderPageDirection
import com.morealm.app.ui.reader.renderer.SimulationReadView
import com.morealm.app.ui.reader.renderer.drawPageContentVertical
import com.morealm.app.ui.reader.renderer.rememberBatteryStatus
import com.morealm.app.ui.reader.renderer.scroll.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 竖排几何独立；翻页复用现有 pager 和仿真 View，不再把用户动画静默降为平移。 */
@Composable
fun VerticalReaderView(
    chapterTitle: String, chapterIndex: Int, chaptersSize: Int, content: String,
    backgroundColor: Color, textColor: Color, accentColor: Color,
    fontSize: Float, lineHeight: Float, letterSpacing: Float, typeface: Typeface,
    paddingLeft: Int, paddingRight: Int, paddingTop: Int, paddingBottom: Int,
    initialChapterPosition: Int, restoreToken: Long, pageAnimType: PageAnimType,
    onProgressRestored: () -> Unit, onTapCenter: () -> Unit, onProgress: (Int) -> Unit,
    onVisiblePageChanged: (Int, String, String, Int) -> Unit,
    onNextChapter: () -> Unit, onPrevChapter: () -> Unit,
    direction: ReadingDirection = ReadingDirection.VERTICAL_RL,
    bgImageUri: String? = null,
    paragraphIndent: String = "　　", paragraphSpacing: Int = 8,
    titleMode: Int = 0, titleTopSpacing: Int = 0, titleBottomSpacing: Int = 0,
    initialProgress: Int = 0, startFromLastPage: Boolean = false,
    gesturesEnabled: Boolean = true,
    infoBar: ScrollCanvasInfoBarConfig? = null,
    pageTurnCommand: ReaderPageDirection? = null,
    onPageTurnCommandConsumed: () -> Unit = {},
    onImageTap: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    var livePosition by remember(chapterIndex) { mutableIntStateOf(initialChapterPosition) }
    var consumedToken by remember { mutableLongStateOf(0L) }
    val contentPaint = remember(fontSize, density.density, density.fontScale, typeface, letterSpacing) {
        TextPaint().apply {
            textSize = with(density) { fontSize.sp.toPx() }
            isAntiAlias = true
            this.typeface = typeface
            this.letterSpacing = letterSpacing.coerceIn(-0.2f, 1f)
        }
    }.apply { color = textColor.toArgb() }
    val titlePaint = remember(contentPaint) {
        TextPaint(contentPaint).apply { textSize *= 1.15f; isFakeBoldText = true }
    }.apply { color = accentColor.toArgb() }
    BoxWithConstraints(modifier.fillMaxSize().background(backgroundColor)) {
        val widthPx = with(density) { maxWidth.toPx().toInt() }
        val pageWidthDp = maxWidth
        val heightPx = with(density) { maxHeight.toPx().toInt() }
        val infoHeight = with(density) { 28.dp.roundToPx() }
        val top = with(density) { paddingTop.dp.roundToPx() } +
            if (infoBar?.headerHasContent() == true) infoHeight + WindowInsets.statusBars.getTop(density) else 0
        val bottom = with(density) { paddingBottom.dp.roundToPx() } +
            if (infoBar?.footerHasContent() == true) infoHeight + WindowInsets.navigationBars.getBottom(density) else 0
        val provider = remember(widthPx, heightPx, paddingLeft, paddingRight, top, bottom,
            contentPaint, titlePaint, lineHeight, paragraphIndent, paragraphSpacing,
            titleMode, titleTopSpacing, titleBottomSpacing) {
            ChapterProvider(widthPx, heightPx, with(density) { paddingLeft.dp.roundToPx() },
                with(density) { paddingRight.dp.roundToPx() }, top, bottom,
                titlePaint, contentPaint, TextMeasure(contentPaint), paragraphIndent = paragraphIndent,
                paragraphSpacing = paragraphSpacing, lineSpacingExtra = lineHeight,
                titleMode = titleMode, titleTopSpacing = titleTopSpacing, titleBottomSpacing = titleBottomSpacing)
        }
        val layout by produceState<Pair<TextChapter, ChapterProvider>?>(null, provider, chapterIndex, chapterTitle, content, direction) {
            try {
                value = withContext(Dispatchers.Default) {
                    provider.layoutChapter(chapterTitle, content, chapterIndex, chaptersSize,
                        readingDirection = direction) to provider
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { AppLog.error("VerticalReader", "Chapter layout failed", e) }
        }
        val ready = layout
        if (ready == null) {
            CircularProgressIndicator(Modifier.align(Alignment.Center), color = textColor)
            return@BoxWithConstraints
        }
        val chapter = ready.first
        val drawing = ready.second
        val pageCount = chapter.pageSize.coerceAtLeast(1)
        val bg = com.morealm.app.ui.reader.rememberReaderBackground(bgImageUri.orEmpty(), widthPx, heightPx)?.bitmap
        if (bg != null) Image(bg.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        key(chapter) {
            fun targetPage(): Int = when {
                consumedToken == restoreToken -> chapter.getPageIndexByCharIndex(livePosition)
                startFromLastPage -> pageCount - 1
                initialChapterPosition > 0 -> chapter.getPageIndexByCharIndex(initialChapterPosition)
                else -> (initialProgress.coerceIn(0, 100) * (pageCount - 1) / 100)
            }.coerceIn(0, pageCount - 1)
            val pager = rememberPagerState(initialPage = targetPage()) { pageCount }
            val scroll = rememberLazyListState(initialFirstVisibleItemIndex = targetPage())
            val continuous = pageAnimType == PageAnimType.SCROLL
            var readyToken by remember { mutableLongStateOf(0L) }
            var simulation by remember { mutableStateOf<SimulationReadView?>(null) }
            val currentPage = if (continuous) scroll.firstVisibleItemIndex else pager.currentPage
            LaunchedEffect(restoreToken, pageAnimType) {
                if (chapter.chapterIndex != chapterIndex) return@LaunchedEffect
                val target = targetPage()
                pager.scrollToPage(target)
                scroll.scrollToItem(target)
                consumedToken = restoreToken
                readyToken = restoreToken
                onProgressRestored()
            }
            LaunchedEffect(restoreToken, pageAnimType) {
                snapshotFlow { if (readyToken == restoreToken) {
                    if (continuous) scroll.firstVisibleItemIndex else pager.currentPage
                } else -1 }.distinctUntilChanged().collect { index ->
                    if (index < 0 || chapter.chapterIndex != chapterIndex) return@collect
                    val page = chapter.getPage(index)
                    livePosition = page?.lines?.firstOrNull()?.chapterPosition ?: 0
                    onProgress(if (pageCount == 1) 100 else index * 100 / (pageCount - 1))
                    onVisiblePageChanged(chapterIndex, chapterTitle, "${index + 1}/$pageCount", livePosition)
                }
            }
            fun turn(next: Boolean) {
                if (!gesturesEnabled) return
                val target = currentPage + if (next) 1 else -1
                if (target !in 0 until pageCount) {
                    if (next) onNextChapter() else onPrevChapter()
                } else if (pageAnimType == PageAnimType.SIMULATION) {
                    simulation?.keyTurnPage(next)
                } else scope.launch {
                    if (continuous) scroll.animateScrollToItem(target)
                    else if (pageAnimType == PageAnimType.NONE) pager.scrollToPage(target)
                    else pager.animateScrollToPage(target)
                }
            }
            LaunchedEffect(pageTurnCommand) {
                pageTurnCommand?.let { turn(it == ReaderPageDirection.NEXT); onPageTurnCommandConsumed() }
            }
            val tap = Modifier.pointerInput(gesturesEnabled, currentPage, pageAnimType, direction) {
                if (!gesturesEnabled || pageAnimType == PageAnimType.SIMULATION) return@pointerInput
                detectTapGestures { point: Offset ->
                    val image = chapter.getPage(currentPage)?.lines?.firstOrNull { line ->
                        line.isImage && point.y in line.lineTop..line.lineBottom
                    }?.columns?.filterIsInstance<ImageColumn>()?.firstOrNull { point.x in it.start..it.end }
                    if (image != null) onImageTap(image.src)
                    else when {
                        point.x < size.width / 3f -> turn(false)
                        point.x > size.width * 2f / 3f -> turn(true)
                        else -> onTapCenter()
                    }
                }
            }
            val pageContent: @Composable (Int) -> Unit = { index ->
                Canvas(Modifier.fillMaxSize()) {
                    chapter.getPage(index)?.let { page ->
                        drawPageContentVertical(drawContext.canvas.nativeCanvas, page,
                            drawing.titlePaint, drawing.contentPaint, bmColorArgb = accentColor.toArgb())
                    }
                }
            }
            Box(Modifier.fillMaxSize().then(tap)) {
                val rtl = direction == ReadingDirection.VERTICAL_RL
                when (pageAnimType) {
                    PageAnimType.COVER -> CoverPager(pagerState = pager, modifier = Modifier.fillMaxSize(),
                        reverseLayout = rtl, userScrollEnabled = gesturesEnabled, pageContent = pageContent)
                    PageAnimType.NONE -> HorizontalPager(state = pager, modifier = Modifier.fillMaxSize(),
                        reverseLayout = rtl, userScrollEnabled = gesturesEnabled) { pageContent(it) }
                    PageAnimType.SLIDE_VERTICAL -> VerticalPager(state = pager, modifier = Modifier.fillMaxSize(),
                        userScrollEnabled = gesturesEnabled) { pageContent(it) }
                    PageAnimType.SCROLL -> LazyRow(state = scroll, modifier = Modifier.fillMaxSize(),
                        reverseLayout = rtl, userScrollEnabled = gesturesEnabled) {
                        items(pageCount) { index -> Box(Modifier.width(pageWidthDp).fillMaxHeight()) { pageContent(index) } }
                    }
                    PageAnimType.SIMULATION -> {
                        val bitmaps = remember(chapter, backgroundColor, bg, textColor, accentColor) { android.util.LruCache<Int, Bitmap>(3) }
                        fun bitmap(index: Int, width: Int, height: Int): Bitmap? {
                            val page = chapter.getPage(index) ?: return null
                            if (width <= 0 || height <= 0) return null
                            return bitmaps[index] ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { result ->
                                val canvas = android.graphics.Canvas(result)
                                canvas.drawColor(backgroundColor.toArgb())
                                bg?.let { canvas.drawBitmap(it, null, android.graphics.Rect(0, 0, width, height), null) }
                                drawPageContentVertical(canvas, page, drawing.titlePaint, drawing.contentPaint)
                                bitmaps.put(index, result)
                            }
                        }
                        AndroidView(factory = { SimulationReadView(it).also { view -> simulation = view } },
                            modifier = Modifier.fillMaxSize(), update = { view ->
                                view.shouldGateTouch = { !gesturesEnabled }
                                view.bgMeanColor = backgroundColor.toArgb()
                                view.canTurnNext = { pager.currentPage + 1 < pageCount }
                                view.canTurnPrev = { pager.currentPage > 0 }
                                view.onTapCenter = onTapCenter
                                view.onTapNext = onNextChapter
                                view.onTapPrev = onPrevChapter
                                view.onPageTurnCompleted = { next -> scope.launch {
                                    pager.scrollToPage((pager.currentPage + if (next) 1 else -1).coerceIn(0, pageCount - 1))
                                } }
                                view.bitmapProvider = { relative, w, h -> bitmap(pager.currentPage + relative, w, h) }
                                // 异步背景到达后页面像素已变；复用位图缓存本身作为绘制代次。
                                val generation = bitmaps to restoreToken
                                val force = view.tag != generation
                                view.tag = generation
                                view.setIdleBitmap(generation to currentPage, force) {
                                    bitmap(currentPage, widthPx, heightPx)
                                }
                            })
                    }
                    else -> SlidePager(pagerState = pager, modifier = Modifier.fillMaxSize(),
                        reverseLayout = rtl, userScrollEnabled = gesturesEnabled, pageContent = pageContent)
                }
            }
            infoBar?.let { VerticalReaderInfoBars(it, chapterTitle, chapterIndex, currentPage, pageCount) }
        }
    }
}

/** 同一套页眉页脚槽位用于两种竖排宿主，显隐与排版预留遵循相同规则。 */
@Composable
internal fun VerticalReaderInfoBars(info: ScrollCanvasInfoBarConfig, title: String, chapterIndex: Int,
    page: Int, pageCount: Int) {
    val context = LocalContext.current
    val battery by rememberBatteryStatus(context)
    var time by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val format = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        while (true) { time = format.format(java.util.Date()); delay(30_000) }
    }
    Box(Modifier.fillMaxSize()) {
        listOf(true, false).forEach { header ->
            val slots = if (header) listOf(info.headerLeft, info.headerCenter, info.headerRight)
                else listOf(info.footerLeft, info.footerCenter, info.footerRight)
            val gated = slots.map { gateInfoSlot(it, info.showChapterName, info.showTimeBattery) }
            ReaderInfoBar(gated[0], gated[1], gated[2], title, page, pageCount,
                chapterIndex = chapterIndex, chaptersSize = info.chaptersSize,
                batteryLevel = battery.level, batteryCharging = battery.charging,
                currentTime = time, textColor = info.textColor,
                modifier = Modifier.align(if (header) Alignment.TopCenter else Alignment.BottomCenter)
                    .fillMaxWidth().then(if (header) Modifier.statusBarsPadding() else Modifier.navigationBarsPadding())
                    .background(if (info.hasBgImage) Color.Transparent else info.backgroundColor)
                    .padding(horizontal = info.paddingHorizontal.dp, vertical = 6.dp))
        }
    }
}
