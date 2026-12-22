package com.morealm.app.ui.profile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.morealm.app.BuildConfig
import com.morealm.app.presentation.update.UpdateViewModel

internal enum class ProfileSettingsCategory(
    val route: String,
    val title: String,
    val description: String,
    val icon: ImageVector,
    val group: String,
) {
    Appearance("profile_settings/appearance", "外观与主题", "主题配色、背景与桌面小组件", Icons.Outlined.Palette, "偏好设置"),
    Reading("profile_settings/reading", "阅读与听书", "阅读界面、翻页与朗读", Icons.AutoMirrored.Outlined.MenuBook, "偏好设置"),
    Sources("profile_settings/sources", "书源与搜索", "书源管理与网络搜索", Icons.Outlined.Extension, "内容与数据"),
    Library("profile_settings/library", "书架与内容", "书签、缓存与自动分组", Icons.Outlined.LocalLibrary, "内容与数据"),
    Backup("profile_settings/backup", "备份与恢复", "本地备份、WebDAV 同步与迁移", Icons.Outlined.Backup, "内容与数据"),
    About("profile_settings/about", "关于与帮助", "版本更新、应用日志与支持", Icons.Outlined.Info, "更多"),
}

@Composable
internal fun ProfileSettingsMenus(onNavigate: (String) -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp)) {
        ProfileSettingsCategory.entries.groupBy { it.group }.forEach { (title, categories) ->
            SettingsSection(title) {
                categories.forEachIndexed { index, category ->
                    if (index > 0) SettingsDivider()
                    SettingsItem(category.icon, category.title, category.description) {
                        onNavigate(category.route)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ProfileSettingsScreen(
    category: ProfileSettingsCategory,
    onBack: () -> Unit,
    onNavigate: (String) -> Unit,
) {
    ProfileSettingsPage(category.title, category.description, onBack) {
        when (category) {
            ProfileSettingsCategory.Appearance -> {
                SettingsSection("外观") {
                    SettingsItem(Icons.Outlined.Palette, "主题与配色", "跟随系统、日夜主题与自定义") { onNavigate("profile_themes") }
                    SettingsDivider()
                    SettingsItem(Icons.Outlined.Wallpaper, "全局背景", "背景图片、透明度与模糊度") { onNavigate("appearance") }
                }
                SettingsSection("桌面") {
                    SettingsItem(Icons.Outlined.Widgets, "桌面小组件", "在桌面继续上次阅读") { onNavigate("profile_widget") }
                }
            }
            ProfileSettingsCategory.Reading -> {
                SettingsSection("阅读体验") {
                    SettingsItem(Icons.Outlined.Tune, "阅读设置", "翻页、按键、屏幕与选区") { onNavigate("reading_settings") }
                    SettingsDivider()
                    SettingsItem(Icons.Outlined.Palette, "阅读配色", "文字、背景与日夜样式") { onNavigate("theme_editor") }
                    SettingsDivider()
                    SettingsItem(Icons.Outlined.FindReplace, "正文替换净化", "正文去广告与正则替换") { onNavigate("replace_rules") }
                }
                SettingsSection("朗读") {
                    SettingsItem(Icons.Outlined.Headphones, "TTS 朗读", "HTTP 朗读服务与音色管理") { onNavigate("http_tts_manage") }
                }
            }
            ProfileSettingsCategory.Sources -> {
                SettingsSection("书源") {
                    SettingsItem(Icons.Outlined.Extension, "书源管理", "导入、分组、检测与编辑") { onNavigate("source_manage") }
                }
                SettingsSection("搜索") {
                    SettingsItem(Icons.Outlined.Search, "搜索设置", "并发数量与单源超时") { onNavigate("search_settings") }
                }
            }
            ProfileSettingsCategory.Library -> {
                SettingsSection("我的阅读") {
                    SettingsItem(Icons.Outlined.BookmarkBorder, "我的书签", "跨书查看、筛选与分组") { onNavigate("bookmarks") }
                }
                SettingsSection("内容整理") {
                    SettingsItem(Icons.Outlined.CloudDownload, "离线缓存", "批量下载章节，随时离线阅读") { onNavigate("cache_book") }
                    SettingsDivider()
                    SettingsItem(Icons.Outlined.AutoAwesomeMosaic, "自动分组规则", "题材关键词、阈值与忽略列表") { onNavigate("auto_group_rules") }
                }
            }
            ProfileSettingsCategory.Backup -> {
                SettingsSection("本地备份") {
                    SettingsItem(Icons.Outlined.Upload, "导出备份", "选择数据，保存为 ZIP 文件") { onNavigate("backup_export") }
                    SettingsDivider()
                    SettingsItem(Icons.Outlined.Download, "导入备份", "选择 ZIP 文件，按类别恢复") { onNavigate("backup_import") }
                }
                SettingsSection("云端同步") {
                    SettingsItem(Icons.Outlined.Cloud, "WebDAV 同步", "同步进度、书架、书源与主题") { onNavigate("webdav") }
                }
                SettingsSection("数据迁移") {
                    SettingsItem(Icons.Outlined.ImportExport, "备份迁移", "从兼容备份迁入书架、书源与进度") { onNavigate("legado_import") }
                }
            }
            ProfileSettingsCategory.About -> {
                val updateViewModel: UpdateViewModel = hiltViewModel()
                val updateState by updateViewModel.state.collectAsStateWithLifecycle()
                SettingsSection("应用") {
                    SettingsItem(Icons.Outlined.Info, "关于墨境", "版本信息、开源许可与贡献者") { onNavigate("about") }
                    SettingsDivider()
                    SettingsItem(Icons.Outlined.SystemUpdate, "检查更新", "当前 v${BuildConfig.VERSION_NAME} · 查看下载渠道", updateViewModel::showChannels)
                }
                SettingsSection("帮助与支持") {
                    SettingsItem(Icons.Outlined.BugReport, "应用日志", "查看运行记录与错误信息") { onNavigate("app_log") }
                    SettingsDivider()
                    SettingsItem(Icons.Outlined.FavoriteBorder, "请作者喝杯咖啡", "支持墨境继续成长") { onNavigate("donate") }
                }
                UpdateDialogHost(state = updateState, onDismiss = updateViewModel::dismiss)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProfileSettingsPage(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    snackbarHost: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        // 导航壳已预留系统栏区域，子页不再次叠加相同 inset。
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(title, fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回上一级") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                windowInsets = WindowInsets(0, 0, 0, 0),
            )
        },
        snackbarHost = snackbarHost,
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(bottom = 32.dp),
        ) {
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
internal fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(24.dp))
    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(12.dp))
    // 只围合内容，标题与边框之间留白；透明底避免叠成多层实心卡片。
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = Color.Transparent,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) { Column(content = content) }
}

@Composable
internal fun SettingsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 52.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
    )
}

@Composable
internal fun SettingsItem(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
    }
}
