package com.morealm.app.ui.shelf

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Size
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookFormat
import com.morealm.app.domain.image.sourceImageModel
import com.morealm.app.presentation.shelf.ShelfReadingState
import com.morealm.app.presentation.shelf.shelfReadingState
import com.morealm.app.ui.theme.LocalMoRealmColors
import java.io.File

/** Resolve cover URL to a Coil-compatible data source */
private fun resolveCoverData(
    coverUrl: String?,
    sourceIdentity: String? = null,
    book: Book? = null,
): Any? {
    if (coverUrl == null) return null
    // Local file path — use File object for reliable Coil loading
    if (coverUrl.startsWith("/")) {
        val file = File(coverUrl)
        if (!file.exists()) return null
        return file
    }
    // Content URI or HTTP URL — use as-is
    return sourceImageModel(coverUrl, sourceIdentity, book = book, isCover = true)
}

// ── Generated cover for books without cover images ──

/**
 * MD3-aligned tonal cover palette.
 * Uses neutral/muted tones instead of random saturated colors.
 * All colors are dark enough for white icon/text overlay.
 */
private val coverColorPalette = listOf(
    Color(0xFF37474F), // Blue Grey 800
    Color(0xFF455A64), // Blue Grey 700
    Color(0xFF4E342E), // Brown 800
    Color(0xFF5D4037), // Brown 700
    Color(0xFF424242), // Grey 800
    Color(0xFF546E7A), // Blue Grey 600
    Color(0xFF3E2723), // Brown 900
    Color(0xFF616161), // Grey 700
)

/**
 * Stable color for a book — uses folderId (so all volumes in a folder match),
 * falls back to title with trailing digits stripped (so "vol 1" and "vol 2" match).
 */
private fun coverColorForBook(title: String, folderId: String?): Color {
    val key = folderId
        ?: title.replace(Regex("[\\d\\s._\\-]+$"), "").ifBlank { title }
    val hash = key.hashCode().let { if (it < 0) -it else it }
    return coverColorPalette[hash % coverColorPalette.size]
}

/**
 * 书架卡片左上角的阅读状态。它只由已有阅读进度派生，不新增数据库状态，
 * 因而在网格/列表切换、同步和重新解析后始终保持一致。
 */
@Composable
private fun ShelfStatusBadge(
    book: Book,
    modifier: Modifier = Modifier,
) {
    val moColors = LocalMoRealmColors.current
    val status = book.shelfReadingState()
    val label = when (status) {
        ShelfReadingState.FINISHED -> "已读"
        ShelfReadingState.READING -> "在读"
        ShelfReadingState.WANTED -> "想读"
    }
    val (containerColor, contentColor) = when {
        moColors.isEink -> {
            MaterialTheme.colorScheme.onBackground.copy(alpha = 0.78f) to
                MaterialTheme.colorScheme.background
        }
        moColors.isNight -> when (status) {
            ShelfReadingState.FINISHED -> MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.94f) to
                MaterialTheme.colorScheme.onSurfaceVariant
            ShelfReadingState.READING -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.94f) to
                MaterialTheme.colorScheme.onPrimaryContainer
            ShelfReadingState.WANTED -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.94f) to
                MaterialTheme.colorScheme.onSecondaryContainer
        }
        else -> when (status) {
            ShelfReadingState.FINISHED -> Color(0xFF6B7280).copy(alpha = 0.90f) to Color.White
            ShelfReadingState.READING -> Color(0xFFE7A44C).copy(alpha = 0.90f) to Color.White
            ShelfReadingState.WANTED -> Color(0xFF68A98B).copy(alpha = 0.90f) to Color.White
        }
    }
    Box(
        modifier = modifier
            .background(containerColor, RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = contentColor,
            fontSize = 10.sp,
            lineHeight = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

private fun formatIcon(format: BookFormat): ImageVector = when (format) {
    BookFormat.TXT -> Icons.Default.Description
    BookFormat.PDF -> Icons.Default.PictureAsPdf
    BookFormat.EPUB, BookFormat.MOBI, BookFormat.AZW3, BookFormat.UMD ->
        Icons.AutoMirrored.Filled.MenuBook
    BookFormat.CBZ -> Icons.Default.Image
    BookFormat.WEB -> Icons.Default.Language
    BookFormat.UNKNOWN -> Icons.AutoMirrored.Filled.InsertDriveFile
}

/** Generated gradient cover with centered icon — for TXT/unknown books without cover images */
@Composable
private fun GeneratedCover(
    title: String,
    format: BookFormat,
    folderId: String? = null,
    modifier: Modifier = Modifier,
    iconSize: Int = 36,
    showBadge: Boolean = true,
) {
    val baseColor = coverColorForBook(title, folderId)
    Box(
        modifier = modifier
            .background(
                Brush.linearGradient(
                    listOf(baseColor, baseColor.copy(alpha = 0.7f)),
                )
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            formatIcon(format),
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.55f),
            modifier = Modifier.size(iconSize.dp),
        )
        // Format badge (top-right)
        if (showBadge && format != BookFormat.UNKNOWN && format != BookFormat.WEB) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .background(
                        MaterialTheme.colorScheme.primary,
                        MaterialTheme.shapes.small,
                    )
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    if (format == BookFormat.WEB) "在线" else "本地",
                    fontSize = 8.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BookGridItem(
    book: Book,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selected: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val moColors = LocalMoRealmColors.current

    Column(
        modifier = modifier
            .clip(MaterialTheme.shapes.medium)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .then(if (selected) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)) else Modifier)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Cover — customCoverUrl 优先于 coverUrl（空时退回）
        Box(
            modifier = Modifier
                .aspectRatio(0.7f)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            val displayCover = book.displayCoverUrl
            if (displayCover != null) {
                val context = LocalContext.current
                val imageRequest = remember(
                    context,
                    displayCover,
                    book.sourceUrl,
                    book.sourceId,
                    book.origin,
                    book.id,
                ) {
                    ImageRequest.Builder(context)
                        .data(resolveCoverData(
                            displayCover,
                            book.sourceUrl ?: book.sourceId ?: book.origin,
                            book,
                        ))
                        .size(240, 340)
                        .crossfade(80)
                        .memoryCachePolicy(CachePolicy.ENABLED)
                        .diskCachePolicy(CachePolicy.ENABLED)
                        .allowHardware(true)
                        .build()
                }
                AsyncImage(
                    model = imageRequest,
                    contentDescription = book.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                // Text-based cover for local books
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.fillMaxSize().padding(10.dp),
                ) {
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = book.title,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            lineHeight = 16.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (book.author.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = book.author,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = book.format.name,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                    )
                    Spacer(Modifier.height(2.dp))
                }
            }

            ShelfStatusBadge(
                book = book,
                modifier = Modifier.align(Alignment.TopStart).padding(5.dp),
            )

            // Progress indicator
            if (book.readProgress > 0f) {
                LinearProgressIndicator(
                    progress = { book.readProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                )
            }
            // Selection checkmark
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .size(22.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Check, null,
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(14.dp))
                }
            } else if (book.lastCheckCount > 0) {
                // The new-chapter badge is rendered at the cover's top end only when
                // batch refresh discovered new chapters since the user last opened
                // the book. Cleared when user navigates into the reader.
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .background(
                            MaterialTheme.colorScheme.error,
                            RoundedCornerShape(8.dp),
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (book.lastCheckCount > 99) "99+" else "${book.lastCheckCount} 新",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = MaterialTheme.colorScheme.onError,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        // UX-6 (亲密性): cover 与 文字块视为两个语义区, 6dp 偏紧 → 8dp 让封面"独立成块"
        Spacer(Modifier.height(8.dp))

        Text(
            text = book.title,
            style = MaterialTheme.typography.bodySmall.copy(
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp,
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        if (book.author.isNotBlank()) {
            Text(
                text = book.author,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
fun ContinueReadingCard(
    book: Book,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val moColors = LocalMoRealmColors.current

    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Cover —— 比旧版 48x64 大一圈，对齐 Image 9 设计的视觉权重；
            // 让封面成为视觉主角而非 18dp 内的小占位
            Box(
                modifier = Modifier
                    .size(56.dp, 76.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center,
            ) {
                val displayCover = book.displayCoverUrl
                if (displayCover != null) {
                    val context = LocalContext.current
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                        .data(resolveCoverData(
                            displayCover,
                            book.sourceUrl ?: book.sourceId ?: book.origin,
                            book,
                        ))
                            .size(112, 152)
                            .crossfade(80)
                            .memoryCachePolicy(CachePolicy.ENABLED)
                            .diskCachePolicy(CachePolicy.ENABLED)
                            .allowHardware(true)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        Icons.AutoMirrored.Filled.MenuBook,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }

            Spacer(Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                // ── Top group: 「继续阅读」+ 书名 ──
                // UX-6 (亲密性): label + title 同组识别信息，行间紧凑；与下方进度条用 10dp 分组
                Text(
                    "继续阅读",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    book.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(10.dp))

                // ── Bottom: 进度条 + 百分比同行 ──
                // 不再单独占一行；通过 Row(spacedBy) 让百分比贴在进度条右侧。
                // drawStopIndicator = {} 关掉 Material3 1.4 默认的「末端圆点」
                // —— Image 9 是无圆点的扁平进度条。
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LinearProgressIndicator(
                        progress = { book.readProgress },
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                        drawStopIndicator = {},
                    )
                    // 百分比保留 1 位小数 —— 整数粒度 (33%) 与小数 (33.8%) 信息密度差距大
                    // 但不到两位 (33.85%) 那么噪。fontFeatureSettings tnum 让数字等宽，
                    // 防止滚动 32.0/33.5/34.1 时数字宽度抖动 → 进度条宽度也跟着抖。
                    Text(
                        text = "%.1f%%".format(book.readProgress * 100f),
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontFeatureSettings = "tnum",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
fun EmptyShelf(
    onImportFile: () -> Unit,
    onImportFolder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "📚",
            fontSize = 48.sp,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            "书架空空如也",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f),
        )
        Spacer(Modifier.height(8.dp))
        // UX-4 (新用户引导): 副标题原本只提"本地书籍", 漏掉"网络书源"路径,
        // 让纯网文用户以为这 App 不能用. 拆成两行: 主行说明本地导入, 辅行
        // 指明书源入口在「我的」, 用户至少不会卡死在书架页面.
        Text(
            "选个本地文件, 或文件夹批量导入",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.4f),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "想看网络书? 在「我的 → 书源管理」添加书源后搜索",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.35f),
        )
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onImportFile) {
                Text("选择文件")
            }
            Button(onClick = onImportFolder) {
                Text("导入文件夹")
            }
        }
    }
}

/** Folder list item — left cover + right name/count, matching BookListItem style */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FolderListItem(
    name: String,
    bookCount: Int,
    coverUrl: String? = null,
    /** 文件夹自定义封面，非空时优先于成员书封面 [coverUrl]（与网格 FolderCard 一致）。 */
    customCoverUrl: String? = null,
    /**
     * 分组内任意书 lastCheckCount > 0 时为 true — UI 在右上角画一颗 8dp 红点。
     * 颜色统一走 colorScheme.error 保证暗色 / 浅色都明显。
     */
    hasUpdate: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    /** 分组多选模式下当前分组是否被选中 — 选中时整行加 primary alpha 0.08 背景。 */
    selected: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val moColors = LocalMoRealmColors.current
    val subColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.45f)
    val subStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .then(
                if (selected) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f), MaterialTheme.shapes.medium)
                else Modifier
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Cover — same size as BookListItem
        Box(
            modifier = Modifier
                .size(60.dp, 84.dp)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            val cover = customCoverUrl?.takeIf { it.isNotBlank() } ?: coverUrl
            if (cover != null) {
                val context = LocalContext.current
                // remember 同 BookGridItem / FolderCard 修复 — 滚动时不重建 ImageRequest
                val req = remember(context, cover) {
                    ImageRequest.Builder(context)
                        .data(resolveCoverData(cover))
                        .size(180, 252)
                        .crossfade(80)
                        .memoryCachePolicy(CachePolicy.ENABLED)
                        .diskCachePolicy(CachePolicy.ENABLED)
                        .allowHardware(true)
                        .build()
                }
                AsyncImage(
                    model = req,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    Icons.Default.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                    modifier = Modifier.size(32.dp),
                )
            }
            // 选中标记 / 红点（互斥；selected 优先级高）：分组多选模式下右上角对勾；
            // 否则按"分组内任意书有待读新章节"显示红点。
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .size(20.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Check, null,
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(12.dp))
                }
            } else if (hasUpdate) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .size(10.dp)
                        .background(MaterialTheme.colorScheme.surface, CircleShape)
                        .padding(1.dp)
                        .background(MaterialTheme.colorScheme.error, CircleShape),
                )
            }
        }

        Spacer(Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                "$bookCount 本书",
                style = subStyle,
                color = subColor,
            )
        }

        Icon(
            Icons.Default.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.3f),
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Folder card — shows a mosaic of book cover thumbnails */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FolderCard(
    name: String,
    bookCount: Int,
    coverUrls: List<String?> = emptyList(),
    /**
     * 用户自定义分组封面（file:// URI）。非空时**完全覆盖** mosaic，单图全格显示。
     * 这样：1) 用户体感"我设置了它就显示我的"；2) 不需要把单张图塞进九宫格让它变小。
     */
    customCoverUrl: String? = null,
    /** 分组内任意书 lastCheckCount > 0 时为 true — 与 [FolderListItem] 同款 8dp 红点。 */
    hasUpdate: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    /** 分组多选模式下当前分组是否被选中 — 选中时整卡加 primary alpha 0.12 背景，封面右上角显示对勾。 */
    selected: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val moColors = LocalMoRealmColors.current
    val context = LocalContext.current

    Column(
        modifier = modifier
            .clip(MaterialTheme.shapes.medium)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .then(if (selected) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)) else Modifier)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .aspectRatio(0.7f)
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            // 自定义封面优先级最高 — 跳过 mosaic 路径直接画单图
            if (!customCoverUrl.isNullOrBlank()) {
                val req = remember(context, customCoverUrl) {
                    ImageRequest.Builder(context)
                        .data(resolveCoverData(customCoverUrl)).size(360, 510).crossfade(80)
                        .memoryCachePolicy(CachePolicy.ENABLED).diskCachePolicy(CachePolicy.ENABLED)
                        .allowHardware(true).build()
                }
                AsyncImage(
                    model = req,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                // 数量徽章下沉到 Column 末尾，逻辑统一保持
            } else {
            val validCovers = coverUrls.filterNotNull().take(4)
            if (validCovers.isNotEmpty()) {
                // Show cover mosaic: 1 cover = full, 2 = side by side, 3-4 = 2x2 grid
                //
                // 性能要点：每个 AsyncImage 的 ImageRequest 用 remember 缓存。
                // 之前每次重组都重新 build()，滚动时一屏 4 个 folder × 4 张图 = 16 个
                // 新对象/帧，主线程构建 + Coil pipeline 检查导致明显卡顿。
                // BookGridItem 早就用了同样的 remember 模式，FolderCard 这里漏了。
                when (validCovers.size) {
                    1 -> {
                        val req = remember(context, validCovers[0]) {
                            ImageRequest.Builder(context)
                                .data(resolveCoverData(validCovers[0])).size(240, 340).crossfade(80)
                                .memoryCachePolicy(CachePolicy.ENABLED).diskCachePolicy(CachePolicy.ENABLED)
                                .allowHardware(true).build()
                        }
                        AsyncImage(
                            model = req,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    else -> {
                        // 2x2 grid (or 2x1 for 2 covers)
                        val req0 = remember(context, validCovers[0]) {
                            ImageRequest.Builder(context)
                                .data(resolveCoverData(validCovers[0])).size(120, 170).crossfade(80)
                                .memoryCachePolicy(CachePolicy.ENABLED).diskCachePolicy(CachePolicy.ENABLED)
                                .allowHardware(true).build()
                        }
                        val req1 = remember(context, validCovers[1]) {
                            ImageRequest.Builder(context)
                                .data(resolveCoverData(validCovers[1])).size(120, 170).crossfade(80)
                                .memoryCachePolicy(CachePolicy.ENABLED).diskCachePolicy(CachePolicy.ENABLED)
                                .allowHardware(true).build()
                        }
                        val req2 = if (validCovers.size >= 3) {
                            remember(context, validCovers[2]) {
                                ImageRequest.Builder(context)
                                    .data(resolveCoverData(validCovers[2])).size(120, 170).crossfade(80)
                                    .memoryCachePolicy(CachePolicy.ENABLED).diskCachePolicy(CachePolicy.ENABLED)
                                    .allowHardware(true).build()
                            }
                        } else null
                        val req3 = if (validCovers.size >= 4) {
                            remember(context, validCovers[3]) {
                                ImageRequest.Builder(context)
                                    .data(resolveCoverData(validCovers[3])).size(120, 170).crossfade(80)
                                    .memoryCachePolicy(CachePolicy.ENABLED).diskCachePolicy(CachePolicy.ENABLED)
                                    .allowHardware(true).build()
                            }
                        } else null
                        Column(Modifier.fillMaxSize()) {
                            Row(Modifier.weight(1f).fillMaxWidth()) {
                                AsyncImage(
                                    model = req0,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.weight(1f).fillMaxHeight().padding(end = 0.5.dp),
                                )
                                AsyncImage(
                                    model = req1,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.weight(1f).fillMaxHeight().padding(start = 0.5.dp),
                                )
                            }
                            if (validCovers.size >= 3) {
                                Row(Modifier.weight(1f).fillMaxWidth().padding(top = 1.dp)) {
                                    AsyncImage(
                                        model = req2!!,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.weight(1f).fillMaxHeight().padding(end = 0.5.dp),
                                    )
                                    if (validCovers.size >= 4) {
                                        AsyncImage(
                                            model = req3!!,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.weight(1f).fillMaxHeight().padding(start = 0.5.dp),
                                        )
                                    } else {
                                        Box(
                                            Modifier.weight(1f).fillMaxHeight()
                                                .padding(start = 0.5.dp)
                                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                "+${bookCount - 3}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                // Overlay: book count badge
                if (bookCount > 1) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .background(
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                                MaterialTheme.shapes.small
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            "$bookCount 本",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                    }
                }
            } else {
                // No covers — fallback to folder icon
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        Icons.Default.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                        modifier = Modifier.size(36.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "$bookCount 本",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    )
                }
            }
            } // end else（非自定义封面分支）
            // 红点 / 选中标记（互斥；selected 优先级高）：Box scope 是 FolderCard 顶层封面 Box，
            // 所以 align(TopEnd) 落在分组卡封面右上角；customCoverUrl 路径也覆盖到，
            // 因为这一段在 customCoverUrl if/else 之外。
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .size(22.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Check, null,
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(14.dp))
                }
            } else if (hasUpdate) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(12.dp)
                        .background(MaterialTheme.colorScheme.surface, CircleShape)
                        .padding(1.5.dp)
                        .background(MaterialTheme.colorScheme.error, CircleShape),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            name,
            style = MaterialTheme.typography.bodySmall.copy(
                fontWeight = FontWeight.Medium, fontSize = 12.sp,
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/** List item containing cover, title, author, chapter and progress. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BookListItem(
    book: Book,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selected: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val moColors = LocalMoRealmColors.current
    val subColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.45f)
    val subStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .then(
                if (selected) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f), MaterialTheme.shapes.medium)
                else Modifier
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // Cover size balances list density and text space in the Compose layout.
        Box(
            modifier = Modifier
                .size(60.dp, 84.dp)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            val displayCover = book.displayCoverUrl
            if (displayCover != null) {
                val context = LocalContext.current
                val imageRequest = remember(
                    context,
                    displayCover,
                    book.sourceUrl,
                    book.sourceId,
                    book.origin,
                    book.id,
                ) {
                    ImageRequest.Builder(context)
                            .data(resolveCoverData(
                                displayCover,
                                book.sourceUrl ?: book.sourceId ?: book.origin,
                                book,
                            ))
                        .size(180, 252)
                        .crossfade(80)
                        .memoryCachePolicy(CachePolicy.ENABLED)
                        .diskCachePolicy(CachePolicy.ENABLED)
                        .allowHardware(true)
                        .build()
                }
                AsyncImage(
                    model = imageRequest,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.fillMaxSize().padding(4.dp),
                ) {
                    Text(
                        book.title.take(6),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            ShelfStatusBadge(
                book = book,
                modifier = Modifier.align(Alignment.TopStart).padding(3.dp),
            )
            // Progress bar at bottom of cover
            if (book.readProgress > 0f) {
                LinearProgressIndicator(
                    progress = { book.readProgress },
                    modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                )
            }
            // Selection checkmark
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .size(18.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Check, null,
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(12.dp))
                }
            } else if (book.lastCheckCount > 0) {
                // 与 BookGridItem 一致的 "N 新" 徽章 — 列表视图也得有，否则用户切到列表
                // 视图就看不到更新提示了。size 比 grid 略小，因为列表里封面就 60×84。
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .background(
                            MaterialTheme.colorScheme.error,
                            RoundedCornerShape(6.dp),
                        )
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (book.lastCheckCount > 99) "99+" else "${book.lastCheckCount} 新",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                        color = MaterialTheme.colorScheme.onError,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        Spacer(Modifier.width(14.dp))

        // Right side: title + author + chapter info + last read time
        Column(modifier = Modifier.weight(1f)) {
            // UX-6 (亲密性): 4 行原本同等 3dp 间距, 视觉上没有「身份块」与「状态块」之分.
            // 重排为: title↘author·format (身份, 紧密 3dp) ⇣ 10dp ⇣ progress↘time (状态, 紧密 2dp).
            // Row 1: Book title
            Text(
                book.title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))

            // Row 2: Author · Format
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (book.author.isNotBlank()) {
                    Text(book.author, style = subStyle, color = subColor, maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false))
                    Text(" · ", style = subStyle, color = subColor.copy(alpha = 0.5f))
                }
                Text(
                    book.format.name,
                    style = subStyle,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                )
            }
            // 身份块 → 状态块 的语义分隔
            Spacer(Modifier.height(10.dp))

            // Row 3: Reading progress (chapter position)
            val chapterInfo = when {
                book.totalChapters > 0 && book.lastReadChapter > 0 ->
                    "读到第 ${book.lastReadChapter + 1}/${book.totalChapters} 章"
                book.readProgress > 0f ->
                    "已读 ${(book.readProgress * 100).toInt()}%"
                else -> "未开始阅读"
            }
            Text(chapterInfo, style = subStyle, color = subColor, maxLines = 1)
            // 进度与时间是「状态块」内部, 紧密
            Spacer(Modifier.height(2.dp))

            // Row 4: Last read time
            val timeText = if (book.lastReadAt > 0) {
                formatTimeAgo(book.lastReadAt)
            } else ""
            if (timeText.isNotEmpty()) {
                Text(timeText, style = subStyle.copy(fontSize = 11.sp),
                    color = subColor.copy(alpha = 0.6f), maxLines = 1)
            }
        }
    }
}

/** Format timestamp to relative time string */
private fun formatTimeAgo(timestamp: Long): String {
    val now = System.currentTimeMillis()
    val diff = now - timestamp
    return when {
        diff < 60_000 -> "刚刚"
        diff < 3600_000 -> "${diff / 60_000} 分钟前"
        diff < 86400_000 -> "${diff / 3600_000} 小时前"
        diff < 2592000_000 -> "${diff / 86400_000} 天前"
        else -> {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            sdf.format(java.util.Date(timestamp))
        }
    }
}
