package com.morealm.app.ui.profile

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.morealm.app.domain.entity.BuiltinThemes
import com.morealm.app.domain.entity.ThemeEntity
import com.morealm.app.presentation.theme.ThemeViewModel
import com.morealm.app.ui.theme.toComposeColor
import com.morealm.app.ui.widget.ThemedSnackbarHost
import kotlinx.coroutines.launch

@Composable
internal fun ThemeSettingsScreen(
    themeViewModel: ThemeViewModel,
    onBack: () -> Unit,
    onNavigateThemeEditor: () -> Unit,
) {
    val activeTheme by themeViewModel.activeTheme.collectAsStateWithLifecycle()
    val allThemes by themeViewModel.allThemes.collectAsStateWithLifecycle()
    // 「跟随系统」开启时，给用户配置日 / 夜默认主题的选择对话框可见性。
    // 两个独立 state 而非一个 enum，是为了允许（极端情况下）两个 dialog 同时
    // 出现不会互相干扰；常规用户从一个流程进，互不影响。
    var showAutoDayPicker by rememberSaveable { mutableStateOf(false) }
    var showAutoNightPicker by rememberSaveable { mutableStateOf(false) }

    val themeExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri?.let { themeViewModel.exportTheme(it) }
    }

    // 「导出全部自定义主题」走单独 launcher：和单主题导出共用一个 launcher 时，
    // CreateDocument 的回调拿不到「用户点的是哪个按钮」，混在一起容易把 bundle
    // 写到「单主题」文件名上。两个 launcher 各管各的更直观。
    val themeExportAllLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri?.let { themeViewModel.exportAllCustomThemes(it) }
    }

    val themeImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { themeViewModel.importThemeFromUri(it) }
    }

    // UX-1: Snackbar host 用于「删除主题」的撤销窗口
    val snackbarHost = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // 主题导入消息订阅 —— ViewModel 的 importMessage SharedFlow 通过 snackbar 提示用户：
    //   - 成功："已导入主题：XXX"
    //   - ReadConfig 命中："检测到「阅读样式配置」..."（关键 toast，告知用户 JSON 类型识别情况）
    //   - 失败："主题导入失败：XXX"
    // 用 snackbarHost 而非 Toast：与现有「删除主题撤销」共用一个 host，UI 上不重叠
    androidx.compose.runtime.LaunchedEffect(themeViewModel) {
        themeViewModel.importMessage.collect { msg ->
            snackbarHost.showSnackbar(msg)
        }
    }


    ProfileSettingsPage(
        title = "主题与配色",
        subtitle = "跟随系统、日夜主题与自定义",
        onBack = onBack,
        snackbarHost = { ThemedSnackbarHost(snackbarHost) },
    ) {
        SettingsSection("主题选择") {
            Column(modifier = Modifier.padding(16.dp)) {
                // 「跟随系统」开关 —— 开启后系统暗色模式变化（用户改了 Android
                // 系统设置 → 显示 → 深色主题，或日落自动切换）会驱动这里在内置
                // 日间 / 夜间主题之间切。手动点下面任何主题瓦片都会自动关掉这个
                // 开关（switchTheme 内部会调 setFollowSystemTheme(false)），
                // 把主题选择权交还用户。
                run {
                    val follow by themeViewModel.followSystemTheme.collectAsStateWithLifecycle()
                    val systemIsDark = androidx.compose.foundation.isSystemInDarkTheme()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("跟随系统主题",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium)
                            Text(
                                if (follow) "已开启 · 系统切到${if (systemIsDark) "深色" else "浅色"}时自动切换"
                                else "关闭 · 用下方瓦片手动选择主题",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            )
                        }
                        Switch(
                            checked = follow,
                            onCheckedChange = { enabled ->
                                themeViewModel.setFollowSystemTheme(enabled, systemIsDark)
                            },
                        )
                    }
                    // 跟随系统打开后才暴露日 / 夜默认主题选择 —— 关闭时这两行没意义
                    // 而且会让 Card 永久长高，加重 profile 拥挤问题。用简单 if 而非
                    // AnimatedVisibility，避免引入新的 import 和动画时序耦合。
                    if (follow) {
                        Spacer(Modifier.height(12.dp))
                        AutoThemePickerRow(
                            label = "白天默认主题",
                            currentThemeName = run {
                                val id by themeViewModel.autoDayThemeId.collectAsStateWithLifecycle()
                                allThemes.find { it.id == id }?.name ?: "内置 · 米色书页"
                            },
                            onClick = { showAutoDayPicker = true },
                        )
                        Spacer(Modifier.height(8.dp))
                        AutoThemePickerRow(
                            label = "夜晚默认主题",
                            currentThemeName = run {
                                val id by themeViewModel.autoNightThemeId.collectAsStateWithLifecycle()
                                allThemes.find { it.id == id }?.name ?: "内置 · 墨境"
                            },
                            onClick = { showAutoNightPicker = true },
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Spacer(Modifier.height(12.dp))
                }
                Text("点击切换主题，实时预览效果",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                Spacer(Modifier.height(12.dp))
                val builtinThemes = remember { BuiltinThemes.all() }
                val customThemes = allThemes.filter { !it.isBuiltin }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    builtinThemes.take(3).forEach { theme ->
                        ThemeGridItem(theme = theme, isActive = activeTheme?.id == theme.id,
                            onClick = { themeViewModel.switchTheme(theme.id) },
                            modifier = Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    builtinThemes.drop(3).forEach { theme ->
                        ThemeGridItem(theme = theme, isActive = activeTheme?.id == theme.id,
                            onClick = { themeViewModel.switchTheme(theme.id) },
                            modifier = Modifier.weight(1f))
                    }
                }
                // Custom themes section
                Spacer(Modifier.height(12.dp))
                Text("自定义主题（长按删除）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                Spacer(Modifier.height(8.dp))
                if (customThemes.isEmpty()) {
                    Text("暂无自定义主题，可点击下方创建或导入。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f))
                } else {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(customThemes, key = { it.id }) { theme ->
                            ThemeGridItem(theme = theme, isActive = activeTheme?.id == theme.id,
                                onClick = { themeViewModel.switchTheme(theme.id) },
                                onLongClick = {
                                    // UX-1: 长按 → 立即删 + Snackbar 撤销，不再弹 AlertDialog。
                                    // customThemes 来源已过滤 isBuiltin = false，repo 也有兜底。
                                    val snapshot = theme
                                    themeViewModel.deleteCustomTheme(theme.id)
                                    scope.launch {
                                        val r = snackbarHost.showSnackbar(
                                            message = "已删除主题「${snapshot.name}」",
                                            actionLabel = "撤销",
                                            duration = SnackbarDuration.Short,
                                            withDismissAction = true,
                                        )
                                        if (r == SnackbarResult.ActionPerformed) {
                                            themeViewModel.restoreCustomTheme(snapshot)
                                        }
                                    }
                                },
                                modifier = Modifier.width(80.dp))
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = onNavigateThemeEditor,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Icon(Icons.Default.Palette, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("自定义主题")
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val name = activeTheme?.name ?: "theme"
                            themeExportLauncher.launch("${name}.json")
                        },
                        modifier = Modifier.weight(1f),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Icon(Icons.Default.Upload, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("导出主题", style = MaterialTheme.typography.labelSmall)
                    }
                    OutlinedButton(
                        onClick = { themeImportLauncher.launch(arrayOf("application/json", "application/octet-stream", "text/plain")) },
                        modifier = Modifier.weight(1f),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Icon(Icons.Default.Download, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("导入主题", style = MaterialTheme.typography.labelSmall)
                    }
                }
                // 「导出全部自定义主题」入口：仅在用户已有 ≥1 个自定义主题时显示，
                // 否则按钮按下去会得到一个空 bundle（ViewModel 也会直接 return），
                // 没有意义还制造点错觉。
                if (customThemes.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            themeExportAllLauncher.launch("morealm-themes.json")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "→ 导出全部自定义主题（${customThemes.size}）",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

    }

    // 「跟随系统主题」日 / 夜默认主题选择对话框。candidates 按 isNightTheme 过滤，
    // 用户选「使用内置默认」时写入空串 = ThemeViewModel 会 fallback 到 paper / moRealm。
    if (showAutoDayPicker) {
        val selectedId by themeViewModel.autoDayThemeId.collectAsStateWithLifecycle()
        AutoThemePickerDialog(
            title = "选择白天默认主题",
            candidates = allThemes.filter { !it.isNightTheme },
            currentSelectedId = selectedId,
            fallbackLabel = "使用内置默认（米色书页）",
            onPick = { id ->
                themeViewModel.setAutoDayThemeId(id)
                showAutoDayPicker = false
            },
            onDismiss = { showAutoDayPicker = false },
        )
    }
    if (showAutoNightPicker) {
        val selectedId by themeViewModel.autoNightThemeId.collectAsStateWithLifecycle()
        AutoThemePickerDialog(
            title = "选择夜晚默认主题",
            candidates = allThemes.filter { it.isNightTheme },
            currentSelectedId = selectedId,
            fallbackLabel = "使用内置默认（墨境）",
            onPick = { id ->
                themeViewModel.setAutoNightThemeId(id)
                showAutoNightPicker = false
            },
            onDismiss = { showAutoNightPicker = false },
        )
    }

}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ThemeGridItem(
    theme: ThemeEntity, isActive: Boolean, onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null, modifier: Modifier = Modifier,
) {
    val bgColor = theme.backgroundColor.toComposeColor()
    val accentColor = theme.accentColor.toComposeColor()
    Card(
        modifier = modifier
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(
            width = if (isActive) 2.dp else 1.dp,
            color = if (isActive) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outlineVariant,
        ),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        // Bug 1 修复：原本 Column 没 fillMaxWidth + horizontalAlignment=CenterHorizontally，
        // 导致 Column 宽度被最宽子节点决定 —— "墨境/纸上" 等 2 字主题文字 ≤ 28dp 圆点，圆点
        // 视觉贴左；而 "赛博朋克" 4 字撑宽 Column，圆点 CenterHorizontally 居中于"文字宽度"
        // 而非"卡片宽度"，导致它和其他卡片不对齐。改 fillMaxWidth + Start 后所有圆点都贴左。
        Column(
            Modifier.padding(10.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.Start,
        ) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(bgColor), contentAlignment = Alignment.Center) {
                Box(Modifier.size(12.dp).clip(CircleShape).background(accentColor))
            }
            Spacer(Modifier.height(6.dp))
            Text(theme.name, style = MaterialTheme.typography.labelSmall,
                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
        }
    }
}

/** 日夜默认主题入口保留在主题子页，和手动选择共用同一个 ViewModel。 */
@Composable
private fun AutoThemePickerRow(
    label: String,
    currentThemeName: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                currentThemeName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * 主题选择对话框 —— 列出按日夜筛选后的所有主题（内置 + 自定义）+ 一项
 * 「使用内置默认」让用户能取消自定义回退到默认值。
 *
 * 不用 BottomSheet：profile 是滚动页面，BottomSheet 在长滚动场景下手势容易冲突，
 * AlertDialog 是 ProfileScreen 现有 UX 已采用的统一选择 pattern（年度报告 / 删除
 * 确认都是 AlertDialog），保持一致比追求新颖更重要。
 */
@Composable
private fun AutoThemePickerDialog(
    title: String,
    candidates: List<com.morealm.app.domain.entity.ThemeEntity>,
    currentSelectedId: String,
    fallbackLabel: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            // heightIn 限高 + 内部 Column.verticalScroll —— 与换源对话框同款套路。
            // M3 AlertDialog text slot 不会自动滚动，必须自己包 verticalScroll，否则
            // 候选超出可视区会被裁掉无法滑（这是 BookDetailScreen 已经踩过的坑）。
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ThemePickerOption(
                    name = fallbackLabel,
                    selected = currentSelectedId.isBlank(),
                    onClick = { onPick("") },
                )
                for (theme in candidates) {
                    ThemePickerOption(
                        name = theme.name,
                        selected = theme.id == currentSelectedId,
                        onClick = { onPick(theme.id) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun ThemePickerOption(name: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                name,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (selected) {
                Icon(
                    Icons.Default.Check, null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
