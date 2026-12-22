package com.morealm.app.presentation.theme

import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.morealm.app.domain.entity.ThemeEntity
import com.morealm.app.domain.preference.AppPreferences
import com.morealm.app.domain.repository.ThemeRepository
import com.morealm.app.domain.entity.BuiltinThemes
import com.morealm.app.core.log.AppLog
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

private data class ThemeSyncState(
    val systemIsDark: Boolean,
    val followSystem: Boolean,
    val autoDayThemeId: String,
    val autoNightThemeId: String,
    val activeThemeId: String?,
    val availableThemes: List<ThemeEntity>,
)

@HiltViewModel
class ThemeViewModel @Inject constructor(
    private val themeRepo: ThemeRepository,
    private val prefs: AppPreferences,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    // encodeDefaults=true：format/version 判别符是默认值字段，encodeDefaults=false
    // 会把它们从导出 JSON 吞掉，导致自家 bundle 导不回来（与排版预设同根，2026-07-28）。
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * 主题导入提示流 —— ViewModel 向 UI 单向广播一次性 toast 消息。replay=0 保证只送给
     * 当前订阅者（UI 重建后不收到 stale 消息），extraBufferCapacity=4 防 emit 阻塞。
     *
     * 内容场景：
     *   - "已导入主题：XXX" — 普通成功
     *   - "检测到这是参照实现阅读样式配置..." — ReadConfig 命中、配上 inaccessibleBgPaths 数量提示
     *   - "主题导入失败：XXX" — 解析报错
     */
    private val _importMessage = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 4)
    val importMessage: SharedFlow<String> = _importMessage.asSharedFlow()

    /** Last OS mode reported by the activity; context mode covers cold-start calls before composition. */
    private val systemDarkMode = kotlinx.coroutines.flow.MutableStateFlow<Boolean?>(isSystemInNightMode())

    /** Serializes automatic reconciliation with every manual theme mutation. */
    private val themeMutationMutex = Mutex()

    /** Synchronously pick the correct initial theme to avoid dark→light flash.
     *  Reads from SharedPreferences (instant) instead of guessing by time. */
    private val initialTheme: ThemeEntity = run {
        val followSystem = prefs.getFollowSystemThemeSync()
        if (followSystem) {
            // 「跟随系统」开启时冷启动直接按 OS uiMode 决定日/夜，不读保存的 themeId
            // —— 否则上次手动选的主题会先一闪然后被切回系统色。
            val sysIsNight = isSystemInNightMode()
            // 优先用用户配置的「日 / 夜默认主题」，找不到再 fallback 到内置。
            // initialTheme 在 ViewModel 构造期同步执行，没法 await DB —— 所以
            // 自定义主题这里只能给个 builtin fallback。activeTheme StateFlow 一旦
            // 收到 DB 真值会立刻覆盖（initialValue），用户感受不到 fallback。
            val customId = if (sysIsNight) prefs.getAutoNightThemeIdSync() else prefs.getAutoDayThemeIdSync()
            val builtin = BuiltinThemes.all().find { it.id == customId }
            return@run builtin ?: if (sysIsNight) BuiltinThemes.moRealm else BuiltinThemes.paper
        }
        val savedId = prefs.getActiveThemeIdSync()
        val builtin = BuiltinThemes.all().find { it.id == savedId }
        if (builtin != null) {
            builtin
        } else {
            // Custom theme — use saved isNight flag to at least get light/dark correct
            val isNight = prefs.getActiveThemeIsNightSync()
            if (isNight) BuiltinThemes.moRealm else BuiltinThemes.paper
        }
    }

    private val activeThemeFlow = themeRepo.getActiveTheme()

    val activeTheme: StateFlow<ThemeEntity?> = activeThemeFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialTheme)

    val allThemes: StateFlow<List<ThemeEntity>> = themeRepo.getAllThemes()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /**
     * 「跟随系统主题」开关。true = 系统切到暗色自动用夜间内置主题，反之用日间。
     * UI 侧（[com.morealm.app.ui.profile.ProfileScreen]）暴露一个开关。
     *
     * 旧版「时间自动夜间（22:00-06:00）」已下线 —— 旧 [autoNightMode] flow 字段保留
     * 仅做向后兼容，业务侧不再读取。
     */
    val followSystemTheme: StateFlow<Boolean> = prefs.followSystemTheme
        .stateIn(viewModelScope, SharingStarted.Eagerly, prefs.getFollowSystemThemeSync())

    /**
     * 用户为「跟随系统」配置的日 / 夜默认主题 ID。空串 = 走内置 paper / moRealm。
     * UI 在跟随系统开关下方暴露选择器，写入这两个 pref。
     */
    val autoDayThemeId: StateFlow<String> = prefs.autoDayThemeId
        .stateIn(viewModelScope, SharingStarted.Eagerly, prefs.getAutoDayThemeIdSync())

    val autoNightThemeId: StateFlow<String> = prefs.autoNightThemeId
        .stateIn(viewModelScope, SharingStarted.Eagerly, prefs.getAutoNightThemeIdSync())

    val customCss: StateFlow<String> = prefs.customCss
        .stateIn(viewModelScope, SharingStarted.Lazily, "")

    fun setCustomCss(css: String) {
        viewModelScope.launch { prefs.setCustomCss(css) }
    }

    init {
        // Room's suspend DAO methods use its own query executor. Keeping the
        // coordinator on viewModelScope also makes a mode/default event and a
        // manual click deterministic under the lifecycle scope.
        viewModelScope.launch {
            themeRepo.ensureBuiltinThemes()

            // Preferences and the active-row flow are all triggers.  The
            // collector still reads synchronous preference mirrors and a real
            // DAO snapshot inside reconcile, so an old StateFlow value cannot
            // make startup incorrectly conclude that the theme is in sync.
            val preferenceChanges = combine(
                followSystemTheme,
                autoDayThemeId,
                autoNightThemeId,
            ) { follow, autoDay, autoNight ->
                Triple(follow, autoDay, autoNight)
            }
            combine(
                systemDarkMode.filterNotNull(),
                preferenceChanges,
                activeThemeFlow,
                themeRepo.getAllThemes(),
            ) { systemIsDark, preferences, active, availableThemes ->
                ThemeSyncState(
                    systemIsDark = systemIsDark,
                    followSystem = preferences.first,
                    autoDayThemeId = preferences.second,
                    autoNightThemeId = preferences.third,
                    activeThemeId = active?.id,
                    availableThemes = availableThemes,
                )
            }
                .distinctUntilChanged()
                .collect { reconcileSystemTheme() }
        }
    }

    /**
     * 应用「跟随系统」状态：根据 [systemIsDark] 把当前主题切到对应日/夜内置主题。
     * MainActivity 在 setContent 顶层用 isSystemInDarkTheme() 拿到值，每次系统暗色
     * 模式变化会触发 LaunchedEffect 调用本函数。
     *
     * 关键开关 [followSystemTheme] 关闭时直接 return —— 用户手动选主题就让他/她
     * 选什么就保留什么，不被系统色覆盖。
     */
    fun applySystemDarkModeIfFollowing(systemIsDark: Boolean) {
        // Keep this method for existing activity callers.  Updating the flow
        // also makes preference/default changes and OS changes share one
        // serialized reconciliation path.
        systemDarkMode.value = systemIsDark
        viewModelScope.launch { reconcileSystemTheme() }
    }

    /** Reconcile from the actual persisted row under the mutation lock. */
    private suspend fun reconcileSystemTheme() {
        themeMutationMutex.withLock {
            reconcileSystemThemeLocked()
        }
    }

    private suspend fun reconcileSystemThemeLocked() {
        val systemIsDark = systemDarkMode.value ?: return
        if (!prefs.getFollowSystemThemeSync()) return

        val targetId = resolveAutoTargetThemeId(systemIsDark)
        val current = themeRepo.getActiveThemeSnapshot()
        if (current?.id == targetId) return

        themeRepo.activateTheme(targetId)
        // A stale target should not erase the current row.  Only log an
        // applied change after the DAO reports the requested row active.
        if (themeRepo.getActiveThemeSnapshot()?.id == targetId) {
            AppLog.info("Theme", "Follow system → $targetId (systemDark=$systemIsDark)")
        }
    }

    /**
     * Manual toggle — turns OFF follow-system so user choice persists across system
     * mode changes. 老接口名称（toggleDayNight）保留不变；外部调用方（书架顶栏 sun/moon
     * 按钮）不必改。
     */
    fun toggleDayNight() {
        viewModelScope.launch {
            themeMutationMutex.withLock {
                prefs.setFollowSystemTheme(false)
                val current = themeRepo.getActiveThemeSnapshot()
                val targetIsNight = current?.isNightTheme != true
                val targetId = resolveAutoTargetThemeId(targetIsNight)
                themeRepo.activateTheme(targetId)
            }
        }
    }

    /**
     * 解析「跟随系统 / 手动切日夜」时应当使用的目标主题 ID。
     *
     * 规则：先看用户在 [autoDayThemeId] / [autoNightThemeId] 配的自定义主题；
     * 该主题在 DB 中存在且 isNightTheme 与目标方向一致时直接用；否则 fallback 到内置
     * （moRealm = 夜，paper = 日）。两层校验避免：
     *  1) 用户配过的自定义主题被删除后切日/夜变成无主题（DB null）
     *  2) 用户把夜间主题误配成"日间默认"导致切日时出现深色
     */
    private suspend fun resolveAutoTargetThemeId(targetIsNight: Boolean): String {
        // SharedPreferences is updated before DataStore by AppPreferences, so
        // these synchronous getters represent the newest user selection even
        // while its Flow emission is still queued.
        val customId = if (targetIsNight) {
            prefs.getAutoNightThemeIdSync()
        } else {
            prefs.getAutoDayThemeIdSync()
        }
        if (customId.isNotBlank()) {
            val custom = themeRepo.getThemeById(customId)
            if (custom != null && custom.isNightTheme == targetIsNight) {
                return customId
            }
        }
        return if (targetIsNight) BuiltinThemes.moRealm.id else BuiltinThemes.paper.id
    }

    /** UI 选择器写回：用户挑了一个主题作为「白天默认」。空串 = 重置为内置默认。 */
    fun setAutoDayThemeId(id: String) {
        viewModelScope.launch {
            themeMutationMutex.withLock {
                prefs.setAutoDayThemeId(id)
                reconcileSystemThemeLocked()
            }
        }
    }

    fun setAutoNightThemeId(id: String) {
        viewModelScope.launch {
            themeMutationMutex.withLock {
                prefs.setAutoNightThemeId(id)
                reconcileSystemThemeLocked()
            }
        }
    }

    fun switchTheme(themeId: String) {
        viewModelScope.launch {
            themeMutationMutex.withLock {
                // 用户主动选具体主题 = 关掉跟随系统（同 [toggleDayNight]）。否则下次系统
                // 切到暗色又会被覆盖回 moRealm，用户的选择失效。
                prefs.setFollowSystemTheme(false)
                themeRepo.activateTheme(themeId)
            }
        }
    }

    fun setFollowSystemTheme(enabled: Boolean, systemIsDark: Boolean) {
        this.systemDarkMode.value = systemIsDark
        viewModelScope.launch {
            themeMutationMutex.withLock {
                prefs.setFollowSystemTheme(enabled)
                if (enabled) {
                    // Use the same latest-row reconciliation as OS changes;
                    // this also handles a custom default with the same light /
                    // dark polarity as the current row.
                    reconcileSystemThemeLocked()
                }
            }
        }
    }

    fun importLegacyTheme(jsonStr: String) {
        viewModelScope.launch(Dispatchers.IO) {
            themeMutationMutex.withLock {
                try {
                    val trimmed = jsonStr.trim()
                    if (trimmed.startsWith("[")) {
                        // Array of 参照实现 themes — import all, activate the first
                        val themes = themeRepo.importLegacyThemes(trimmed)
                        if (themes.isNotEmpty()) {
                            disableFollowAfterManualActivation()
                            _importMessage.emit("已导入 ${themes.size} 个主题")
                        } else {
                            _importMessage.emit("主题列表为空")
                        }
                    } else {
                        when (val result = themeRepo.importLegacyTheme(trimmed)) {
                            is ThemeRepository.LegacyImportResult.ThemeImported -> {
                                disableFollowAfterManualActivation()
                                _importMessage.emit("已导入主题：${result.theme.name}")
                            }
                            is ThemeRepository.LegacyImportResult.ReadConfigImported -> {
                                disableFollowAfterManualActivation()
                                val base = "检测到「阅读样式配置」（非主题色配置），已转换为${result.themes.size}个主题（日 + 夜）"
                                val msg = if (result.inaccessibleBgPaths.isNotEmpty()) {
                                    "$base；${result.inaccessibleBgPaths.size} 张背景图在 原应用沙盒内无法访问，背景色继续使用"
                                } else base
                                _importMessage.emit(msg)
                            }
                            is ThemeRepository.LegacyImportResult.Failed ->
                                _importMessage.emit("主题导入失败：${result.message}")
                        }
                    }
                } catch (e: Exception) {
                    AppLog.error("Theme", "Failed to import Legacy theme", e)
                    _importMessage.emit("主题导入失败：${e.message ?: e::class.simpleName}")
                }
            }
        }
    }

    fun importCustomTheme(theme: ThemeEntity) {
        viewModelScope.launch {
            themeMutationMutex.withLock {
                try {
                    themeRepo.saveAndActivate(theme)
                    disableFollowAfterManualActivation()
                } catch (e: Exception) {
                    AppLog.error("Theme", "Failed to create custom theme", e)
                }
            }
        }
    }

    /**
     * A successful user initiated import/editor save activates a concrete
     * theme. It therefore becomes a manual choice and must turn off follow
     * mode. Callers invoke this only after activation succeeds so malformed or
     * failed imports retain the user's previous follow setting.
     */
    private suspend fun disableFollowAfterManualActivation() {
        prefs.setFollowSystemTheme(false)
    }

    fun deleteCustomTheme(themeId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            themeMutationMutex.withLock {
                themeRepo.deleteCustomTheme(themeId)
            }
        }
    }

    /**
     * 撤销「删除自定义主题」：UI 在删除前 snapshot ThemeEntity，用户点 Snackbar 撤销时
     * 调本方法重新写入。不会主动切回原主题（删除时若是 active，repo 已切到默认主题），
     * 用户如想切回，列表里再点一下即可。
     */
    fun restoreCustomTheme(theme: ThemeEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                themeRepo.restoreCustomTheme(theme)
            } catch (e: Exception) {
                AppLog.warn("Theme", "Restore failed: ${e.message}")
            }
        }
    }

    private fun isSystemInNightMode(): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    /** Warm color intensity based on time of day (0.0 = none, 1.0 = full warm) */
    fun getWarmColorIntensity(): Float {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return when {
            hour in 22..23 -> (hour - 21).toFloat() / 3f  // 22:00→0.33, 23:00→0.67
            hour in 0..5 -> 1.0f                            // Full warm at night
            hour in 6..7 -> (8 - hour).toFloat() / 3f      // Fade out in morning
            else -> 0f
        }
    }

    /** Export current theme as JSON to a URI */
    fun exportTheme(outputUri: Uri) {
        val theme = activeTheme.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // 用 bundle 信封包一层并打上 format/version 标识。这样以后 import 端
                // 不必再用「字段名嗅探」（"themeName" → 参照实现 / "name" → MoRealm）
                // 这种脆弱的方式做识别，新增字段也不会触发误判。旧版无 format 字段
                // 的导出仍然兼容（importThemeFromUri 走 fallback 分支）。
                val bundle = MoRealmThemeBundle(
                    themes = listOf(theme.toExportData())
                )
                val jsonStr = json.encodeToString(MoRealmThemeBundle.serializer(), bundle)
                context.contentResolver.openOutputStream(outputUri)?.use { out ->
                    out.write(jsonStr.toByteArray(Charsets.UTF_8))
                }
                AppLog.info("Theme", "Exported theme: ${theme.name}")
            } catch (e: Exception) {
                AppLog.error("Theme", "Export failed", e)
            }
        }
    }

    /** Export every user-created / user-imported theme as a single bundle JSON.
     *  Excludes the 6 built-in themes (those ship with the app and re-importing
     *  them just creates noise). Bundle uses the same `morealm-theme` envelope
     *  as single-theme export so import doesn't need a separate code path. */
    fun exportAllCustomThemes(outputUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val themes = themeRepo.getCustomThemesSnapshot()
                if (themes.isEmpty()) {
                    AppLog.info("Theme", "No custom themes to export")
                    return@launch
                }
                val bundle = MoRealmThemeBundle(
                    themes = themes.map { it.toExportData() }
                )
                val jsonStr = json.encodeToString(MoRealmThemeBundle.serializer(), bundle)
                context.contentResolver.openOutputStream(outputUri)?.use { out ->
                    out.write(jsonStr.toByteArray(Charsets.UTF_8))
                }
                AppLog.info("Theme", "Exported ${themes.size} custom theme(s)")
            } catch (e: Exception) {
                AppLog.error("Theme", "Export-all failed", e)
            }
        }
    }

    /** Import theme from a JSON URI.
     *
     *  Format detection priority:
     *    1. JsonObject with `format == "morealm-theme"` → new MoRealm bundle
     *    2. JsonObject with `themeName` field → 参照实现 single
     *    3. JsonArray whose first element has `themeName` → 参照实现 array
     *    4. Otherwise → legacy MoRealm single (raw `ThemeExportData`)
     *
     *  Step 1 is preferred because string-field sniffing (steps 2/3/4) breaks
     *  the moment either side adds a colliding field name. The version field
     *  is reserved for future schema migrations; v1 is the only version today. */
    fun importThemeFromUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            themeMutationMutex.withLock {
                try {
                val jsonText = context.contentResolver.openInputStream(uri)
                    ?.bufferedReader()?.readText() ?: return@launch
                val trimmed = jsonText.trim()
                val parsed = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()

                // Path 1: new MoRealm bundle with explicit format marker.
                // 旧版导出（encodeDefaults=false 年代）format 被吞只剩 {"themes":[...]}——
                // 含 themes 键也按 bundle 解，否则会掉进 Path 4 被解成全默认空主题。
                if (parsed is JsonObject &&
                    (parsed["format"]?.jsonPrimitive?.contentOrNull == MoRealmThemeBundle.FORMAT ||
                        (!parsed.containsKey("format") && parsed.containsKey("themes")))
                ) {
                    val bundle = json.decodeFromString(
                        MoRealmThemeBundle.serializer(), trimmed
                    )
                    val saved = bundle.themes.map { it.toEntity() }
                    if (saved.isNotEmpty()) {
                        themeRepo.saveAndActivateAll(saved)
                        disableFollowAfterManualActivation()
                    }
                    AppLog.info("Theme", "Imported MoRealm bundle (${saved.size} theme(s))")
                    return@launch
                }

                // Path 2/3: 参照实现 format — array or single object with themeName.
                val isLegacyArray = parsed is JsonArray &&
                    (parsed.firstOrNull() as? JsonObject)?.containsKey("themeName") == true
                val isLegacySingle = parsed is JsonObject && parsed.containsKey("themeName")
                if (isLegacyArray || isLegacySingle) {
                    if (isLegacyArray) {
                        val themes = themeRepo.importLegacyThemes(trimmed)
                        if (themes.isNotEmpty()) {
                            disableFollowAfterManualActivation()
                        }
                        _importMessage.emit("已导入 ${themes.size} 个主题")
                    } else {
                        when (val res = themeRepo.importLegacyTheme(trimmed)) {
                            is ThemeRepository.LegacyImportResult.ThemeImported -> {
                                disableFollowAfterManualActivation()
                                _importMessage.emit("已导入主题：${res.theme.name}")
                            }
                            is ThemeRepository.LegacyImportResult.ReadConfigImported -> {
                                disableFollowAfterManualActivation()
                                _importMessage.emit(readConfigImportedMessage(res))
                            }
                            is ThemeRepository.LegacyImportResult.Failed ->
                                _importMessage.emit("主题导入失败：${res.message}")
                        }
                    }
                    AppLog.info("Theme", "Imported Legacy themes")
                    return@launch
                }

                // Path 3.5: 参照实现 **阅读样式配置**（ReadBookConfig.Config，含 bgStr / textColor /
                // lineSpacingExtra 等字段）。与 ThemeConfig schema 完全不同 ——
                // 用户从参照实现的 阅读 → 设置 → 阅读样式 → 导出 拿到的就是这种 JSON。
                // 之前没有专门分支会被 Path 4 ThemeExportData 接管，反序列化所有字段拿默认值，
                // 导致主题颜色全异常。这里识别后走 ThemeRepository.import参照实现Theme 的 ReadConfig 分支。
                val isLegacyReadConfig = parsed is JsonObject &&
                    (parsed.containsKey("bgStr") || parsed.containsKey("textColor")) &&
                    parsed.containsKey("lineSpacingExtra")
                if (isLegacyReadConfig) {
                    when (val res = themeRepo.importLegacyTheme(trimmed)) {
                        is ThemeRepository.LegacyImportResult.ReadConfigImported -> {
                            disableFollowAfterManualActivation()
                            _importMessage.emit(readConfigImportedMessage(res))
                        }
                        is ThemeRepository.LegacyImportResult.ThemeImported -> {
                            disableFollowAfterManualActivation()
                            _importMessage.emit("已导入主题：${res.theme.name}")
                        }
                        is ThemeRepository.LegacyImportResult.Failed ->
                            _importMessage.emit("阅读样式解析失败：${res.message}")
                    }
                    AppLog.info("Theme", "Imported Legacy ReadConfig")
                    return@launch
                }

                // Path 4: legacy raw ThemeExportData (pre-bundle exports). No format
                // field, no themeName, just MoRealm fields directly. Kept for backward
                // compatibility with files exported before the bundle envelope landed.
                val data = json.decodeFromString(ThemeExportData.serializer(), trimmed)
                val theme = data.toEntity()
                themeRepo.saveAndActivate(theme)
                disableFollowAfterManualActivation()
                _importMessage.emit("已导入主题：${data.name}")
                AppLog.info("Theme", "Imported legacy theme: ${data.name}")
                } catch (e: Exception) {
                    AppLog.error("Theme", "Import failed", e)
                    _importMessage.emit("主题导入失败：${e.message ?: e::class.simpleName}")
                }
            }
        }
    }

    /** ReadConfig 导入成功的 toast 文案 —— 把「日 + 夜分别创建了 2 个主题」和「N 张沙盒
     *  背景图无法读」两件事拼一句话说清楚。 */
    private fun readConfigImportedMessage(
        res: ThemeRepository.LegacyImportResult.ReadConfigImported,
    ): String {
        val base = "检测到「阅读样式配置」（非主题色配置），已转换为 ${res.themes.size} 个主题（日 + 夜）"
        return if (res.inaccessibleBgPaths.isNotEmpty()) {
            "$base；${res.inaccessibleBgPaths.size} 张背景图在 原应用沙盒中无法访问，背景色继续使用"
        } else base
    }
}

/** Stable id for re-imports — same source name produces the same id, so
 *  re-importing an updated copy *upserts* instead of stacking duplicates.
 *  Matches 参照实现 behavior (`addConfig` replaces by themeName). Earlier
 *  versions appended `System.currentTimeMillis()` here, which let stale
 *  copies pile up in the database — that's been removed. */
private fun ThemeExportData.toEntity(): ThemeEntity = ThemeEntity(
    id = "imported_${name.hashCode()}",
    name = name,
    author = author,
    isBuiltin = false,
    isNightTheme = isNightTheme,
    primaryColor = primaryColor,
    accentColor = accentColor,
    backgroundColor = backgroundColor,
    surfaceColor = surfaceColor,
    onBackgroundColor = onBackgroundColor,
    bottomBackground = bottomBackground,
    readerBackground = readerBackground,
    readerTextColor = readerTextColor,
    transparentBars = transparentBars,
    backgroundImageUri = backgroundImageUri,
    customCss = customCss,
)

private fun ThemeEntity.toExportData(): ThemeExportData = ThemeExportData(
    name = name,
    author = author,
    isNightTheme = isNightTheme,
    primaryColor = primaryColor,
    accentColor = accentColor,
    backgroundColor = backgroundColor,
    surfaceColor = surfaceColor,
    onBackgroundColor = onBackgroundColor,
    bottomBackground = bottomBackground,
    readerBackground = readerBackground,
    readerTextColor = readerTextColor,
    transparentBars = transparentBars,
    // Don't bake `texture:paper` and other built-in scheme URIs into exports —
    // they only mean something inside MoRealm. Skip non-file/non-http URIs.
    backgroundImageUri = backgroundImageUri?.takeIf {
        it.startsWith("file://") || it.startsWith("http", true)
    },
    customCss = customCss,
)

/** Wrapper format MoRealm exports ever since multi-theme bundle export shipped.
 *  `format` is the load-bearing discriminator for [importThemeFromUri]; do not
 *  change its value without a corresponding migration. `version` exists to
 *  signal future schema breaks; v1 is the only version. */
@kotlinx.serialization.Serializable
data class MoRealmThemeBundle(
    val format: String = FORMAT,
    val version: Int = 1,
    val themes: List<ThemeExportData> = emptyList(),
) {
    companion object { const val FORMAT = "morealm-theme" }
}

@kotlinx.serialization.Serializable
data class ThemeExportData(
    val name: String,
    val author: String = "MoRealm",
    val isNightTheme: Boolean = false,
    val primaryColor: String = "",
    val accentColor: String = "",
    val backgroundColor: String = "",
    val surfaceColor: String = "",
    val onBackgroundColor: String = "",
    val bottomBackground: String = "",
    val readerBackground: String = "",
    val readerTextColor: String = "",
    val transparentBars: Boolean = false,
    val backgroundImageUri: String? = null,
    val customCss: String = "",
)
