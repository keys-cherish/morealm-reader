package com.morealm.app.ui.profile

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.morealm.app.presentation.profile.ProfileStatsViewModel
import com.morealm.app.presentation.profile.formatReadingDuration
import com.morealm.app.widget.WidgetPinHelper

@Composable
internal fun WidgetSettingsScreen(
    onBack: () -> Unit,
    profileViewModel: ProfileStatsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val widgetSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
    val todayReadMs by profileViewModel.todayReadMs.collectAsStateWithLifecycle()
    var showWidgetGuide by rememberSaveable { mutableStateOf(false) }

    ProfileSettingsPage("桌面小组件", "在桌面继续上次阅读", onBack) {
        SettingsSection("继续阅读") {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("把「继续阅读」放到桌面，一键回到上次位置。")
                Text("今日已读 ${formatReadingDuration(todayReadMs)}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(
                    enabled = widgetSupported,
                    onClick = {
                        // 桌面接管成功后的确认框由系统展示，避免重复提示。
                        if (!WidgetPinHelper.requestPin(context)) showWidgetGuide = true
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Outlined.Widgets, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (widgetSupported) "添加到桌面" else "需要 Android 6.0 或以上系统")
                }
            }
        }
    }
    if (showWidgetGuide) {
        AlertDialog(
            onDismissRequest = { showWidgetGuide = false },
            title = { Text("手动添加小组件") },
            text = {
                Text("你的桌面 Launcher 不支持一键添加。请：\n" +
                    "1. 长按桌面空白处\n" +
                    "2. 选择「小组件」/「Widgets」\n" +
                    "3. 找到「墨境·继续阅读」，拖到桌面")
            },
            confirmButton = { TextButton(onClick = { showWidgetGuide = false }) { Text("知道了") } },
        )
    }
}
