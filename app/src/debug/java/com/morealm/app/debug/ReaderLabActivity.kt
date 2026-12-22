package com.morealm.app.debug

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import com.morealm.app.domain.entity.BuiltinThemes
import com.morealm.app.domain.preference.AppPreferences
import com.morealm.app.ui.navigation.FileOpenActivity
import com.morealm.app.ui.profile.ChangelogScreen
import com.morealm.app.ui.profile.ProfileSettingsCategory
import com.morealm.app.ui.profile.ProfileSettingsScreen
import com.morealm.app.ui.theme.MoRealmTheme
import java.io.File
import kotlinx.coroutines.launch

/** 测试和出片共用真实页面。书只从当前测试包自己的目录接收，不开放任意路径或导航。 */
class ReaderLabActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scene = intent.getStringExtra("scene") ?: "reader"
        if (scene != "reader") {
            val category = ProfileSettingsCategory.entries.firstOrNull {
                it.name.equals(scene, ignoreCase = true) && it != ProfileSettingsCategory.About
            }
            if (category == null && scene != "changelog") {
                finish()
                return
            }
            val theme = if (intent.getBooleanExtra("night", false)) BuiltinThemes.moRealm else BuiltinThemes.paper
            setContent {
                MoRealmTheme(theme) {
                    if (category != null) ProfileSettingsScreen(category, ::finish) {}
                    else ChangelogScreen(::finish)
                }
            }
            return
        }

        val mode = intent.getStringExtra("mode") ?: "cover"
        val sample = File(filesDir, "reader-lab.epub")
        if (mode !in setOf("cover", "slide", "simulation", "scroll") || !sample.isFile) {
            Log.e("ReaderLab", "Invalid mode or missing sample")
            finish()
            return
        }
        lifecycleScope.launch {
            val prefs = AppPreferences(applicationContext)
            // 与阅读页菜单保持一致，避免上一次 scroll 设置盖过本次动画。
            prefs.setPageAnim(if (mode == "scroll") "vertical" else mode)
            prefs.setPageTurnMode(if (mode == "scroll") "scroll" else "swipe_lr")
            prefs.setScreenOrientation(0)
            Log.i("ReaderLab", "open mode=$mode bytes=${sample.length()}")
            startActivity(Intent(this@ReaderLabActivity, FileOpenActivity::class.java).apply {
                setDataAndType(Uri.fromFile(sample), "application/epub+zip")
            })
            finish()
        }
    }
}
