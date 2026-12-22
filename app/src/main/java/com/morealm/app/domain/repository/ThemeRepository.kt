package com.morealm.app.domain.repository

import android.content.Context
import android.content.res.Configuration
import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.db.ThemeDao
import com.morealm.app.domain.entity.LegacyReadConfig
import com.morealm.app.domain.entity.LegacyThemeConfig
import com.morealm.app.domain.entity.ThemeEntity
import com.morealm.app.domain.entity.toThemeEntities
import com.morealm.app.domain.http.okHttpClient
import com.morealm.app.domain.http.newCallByteArrayResponse
import com.morealm.app.domain.preference.AppPreferences
import com.morealm.app.domain.entity.BuiltinThemes
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ThemeRepository @Inject constructor(
    private val themeDao: ThemeDao,
    private val preferences: AppPreferences,
    @ApplicationContext private val context: Context,
) {
    /**
     * Room makes each DAO activation atomic, while this mutex also keeps the
     * database write and the synchronous startup preference mirror together
     * when several callers (startup, a system-mode event, and a manual click)
     * arrive at the same time.
     */
    private val themeMutationMutex = Mutex()

    private val json = Json { ignoreUnknownKeys = true }

    /** Cache directory for theme background images downloaded from http(s) URLs.
     *  Stored under internal `filesDir` so backups can include them later if we
     *  decide to (current BackupManager skips this dir). Files are content-addressed
     *  by URL hash so re-importing the same theme is a no-op. */
    private val bgCacheDir: File by lazy {
        File(context.filesDir, "theme_bg").apply { mkdirs() }
    }

    fun getAllThemes(): Flow<List<ThemeEntity>> = themeDao.getAllThemes()

    fun getActiveTheme(): Flow<ThemeEntity?> = themeDao.getActiveTheme()

    /** Snapshot of user-imported / user-created themes (excludes the 6 built-ins).
     *  Used by `ThemeViewModel.exportAllCustomThemes` for the bundle export path. */
    suspend fun getCustomThemesSnapshot(): List<ThemeEntity> =
        themeDao.getAllSync().filter { !it.isBuiltin }

    /** 直接按 ID 取主题。供 ViewModel 在「跟随系统」场景下校验用户配的日 / 夜默认
     *  主题是否仍然存在（自定义主题可能被用户删除），不存在时由调用方 fallback。 */
    suspend fun getThemeById(id: String): ThemeEntity? = themeDao.getById(id)

    /**
     * Synchronous snapshot for decision making. This deliberately bypasses
     * the Room Flow because a ViewModel StateFlow can still contain its
     * provisional cold-start value while the database is opening.
     */
    suspend fun getActiveThemeSnapshot(): ThemeEntity? = themeDao.getActiveThemeSync()

    suspend fun activateTheme(themeId: String) {
        themeMutationMutex.withLock {
            activateThemeLocked(themeId)
        }
    }

    private suspend fun activateThemeLocked(themeId: String) {
        // The DAO keeps the old active row if a stale/deleted id is supplied.
        // Determine isNight from the row actually activated for the startup
        // mirror, rather than from the requested id.
        val theme = themeDao.activateExclusive(themeId) ?: return
        preferences.setActiveTheme(theme.id, theme.isNightTheme)
    }

    private suspend fun upsertAndActivateLocked(
        themes: List<ThemeEntity>,
        activeId: String,
    ): ThemeEntity? {
        val active = themeDao.upsertAndActivate(themes, activeId)
        active?.let { preferences.setActiveTheme(it.id, it.isNightTheme) }
        return active
    }

    private suspend fun resolveSavedTheme(theme: ThemeEntity): ThemeEntity {
        val existingId = if (!theme.isBuiltin && themeDao.getById(theme.id) == null) {
            themeDao.getAllSync()
                .firstOrNull { !it.isBuiltin && it.name == theme.name }
                ?.id
        } else {
            null
        }
        return theme.copy(id = existingId ?: theme.id, isActive = false)
    }

    suspend fun saveAndActivate(theme: ThemeEntity) {
        themeMutationMutex.withLock {
            val savedTheme = resolveSavedTheme(theme)
            upsertAndActivateLocked(listOf(savedTheme), savedTheme.id)
        }
    }

    /** Save a bundle and activate its first theme as one Room transaction. */
    suspend fun saveAndActivateAll(themes: List<ThemeEntity>) {
        if (themes.isEmpty()) return
        themeMutationMutex.withLock {
            val savedThemes = themes.map { resolveSavedTheme(it) }
            upsertAndActivateLocked(savedThemes, savedThemes.first().id)
        }
    }

    /**
     * 参照实现主题导入结果。两个分支语义：
     *  - [ThemeImported]：标准参照实现 **主题配置（ThemeConfig）**，含 themeName/primaryColor 等
     *    app 主题色字段，导入后得到 1 个 [ThemeEntity]。
     *  - [ReadConfigImported]：参照实现 **阅读样式配置（ReadBookConfig.Config）**，含 bgStr/textColor/
     *    lineSpacingExtra 等字段（与主题色完全不同 schema）。当前只消费颜色 + 背景部分，得到「日 + 夜」
     *    两个 [ThemeEntity]；`inaccessibleBgPaths` 列出无法跨包访问的沙盒路径，UI 应给 toast 提醒。
     *  - [Failed]：JSON 既不像 ThemeConfig 也不像 ReadConfig，或反序列化抛错。
     *
     * 走 sealed 类而非异常是因为「ReadConfig 命中」不是错误而是合法分支，UI 要据此 toast 区别处理。
     */
    sealed class LegacyImportResult {
        data class ThemeImported(val theme: ThemeEntity) : LegacyImportResult()
        data class ReadConfigImported(
            val themes: List<ThemeEntity>,
            val inaccessibleBgPaths: List<String>,
        ) : LegacyImportResult()
        data class Failed(val message: String) : LegacyImportResult()
    }

    /**
     * 智能识别参照实现主题 / 阅读样式 JSON。识别策略 —— 看 JSON 顶层 object 字段：
     *  - 含 `themeName` 或 `primaryColor` → ThemeConfig
     *  - 含 `bgStr` 或 `textColor`（同时大概率有 `lineSpacingExtra`）→ ReadBookConfig.Config
     *
     * 双 schema 都试解析；先匹配的赢，匹配失败兜底走 ThemeConfig（老行为）。
     */
    suspend fun importLegacyTheme(jsonString: String): LegacyImportResult {
        val trimmed = jsonString.trim()
        // 1. 快速识别 schema —— bgStr 是 ReadConfig 独有的强标识，主题色 ThemeConfig 没这字段
        val looksLikeReadConfig = trimmed.contains("\"bgStr\"") ||
            (trimmed.contains("\"textColor\"") && trimmed.contains("\"lineSpacingExtra\""))
        return runCatching {
            if (looksLikeReadConfig) {
                val readConfig = json.decodeFromString<LegacyReadConfig>(trimmed)
                val inaccessibleBg = mutableListOf<String>()
                val (dayTheme, nightTheme) = readConfig.toThemeEntities(inaccessibleBg)
                // 路径检查 + copy 到 internal（如果可读）
                val resolved = listOf(dayTheme, nightTheme).map { it.withResolvedBg(inaccessibleBg) }
                themeMutationMutex.withLock {
                    upsertAndActivateLocked(resolved, resolved.first().id) // 默认激活白天
                }
                AppLog.info("Theme", "ReadConfig imported as 2 themes (day+night), inaccessible bg paths: ${inaccessibleBg.size}")
                LegacyImportResult.ReadConfigImported(resolved, inaccessibleBg)
            } else {
                val legadoConfig = json.decodeFromString<LegacyThemeConfig>(trimmed)
                val entity = legadoConfig.toThemeEntity().withResolvedBg(mutableListOf())
                saveAndActivate(entity)
                LegacyImportResult.ThemeImported(entity)
            }
        }.getOrElse { e ->
            AppLog.error("Theme", "Failed to import Legacy theme JSON", e)
            LegacyImportResult.Failed(e.message ?: e::class.simpleName ?: "解析失败")
        }
    }

    suspend fun importLegacyThemes(jsonArray: String): List<ThemeEntity> {
        val configs = json.decodeFromString<List<LegacyThemeConfig>>(jsonArray)
        val entities = configs.map { it.toThemeEntity().withResolvedBg(mutableListOf()) }
        if (entities.isNotEmpty()) {
            themeMutationMutex.withLock {
                upsertAndActivateLocked(entities, entities.first().id)
            }
        }
        return entities
    }

    /**
     * If [ThemeEntity.backgroundImageUri] points at an http(s) URL, download it
     * once into [bgCacheDir] and rewrite the URI to `file://...` so the image
     * stays available offline and renders without re-fetching every theme switch.
     * Mirrors the http-bg branch of a mature open-source reader's theme-config
     * apply path, but stores in internal storage to
     * avoid the runtime storage-permission dance.
     *
     * 新增 file:// 绝对路径分支（参照实现 ReadConfig 导入用）：
     *   - 路径在第三方阅读器沙盒（指向其私有 Android/data 目录）→ Android 11+
     *     scoped storage 限制，跨包根本读不到 → 把路径加进 [inaccessibleBgPaths] 让 UI toast，
     *     uri 抹掉为 null（主题颜色照常生效，只是背景没图）
     *   - 路径在公共目录或我们能读到 → 试 copy 到 internal bgCacheDir 复用 http 分支同样的 file://
     *     重定向逻辑
     *
     * Failure modes — all non-fatal, theme still imports:
     *  - Network down / 404 / non-image response → log + null bg
     *  - Disk write fails → log + null bg
     *  - 沙盒路径 → 路径写 inaccessibleBgPaths 让 UI 提示用户手动指定 / 拷贝
     *  - Cache hit (file already exists) → reuse, no download
     */
    private suspend fun ThemeEntity.withResolvedBg(
        inaccessibleBgPaths: MutableList<String>,
    ): ThemeEntity {
        val url = backgroundImageUri ?: return this
        return when {
            url.startsWith("http", ignoreCase = true) -> resolveHttpBg(url)
            url.startsWith("file://") -> resolveFileBg(url.removePrefix("file://"), inaccessibleBgPaths)
            else -> this
        }
    }

    private suspend fun ThemeEntity.resolveHttpBg(url: String): ThemeEntity {
        return runCatching {
            val ext = when {
                url.contains(".png", true) -> ".png"
                url.contains(".webp", true) -> ".webp"
                url.contains(".gif", true) -> ".gif"
                url.contains(".jpeg", true) -> ".jpg"
                else -> ".jpg"
            }
            val file = File(bgCacheDir, md5(url) + ext)
            if (!file.exists() || file.length() == 0L) {
                val bytes = okHttpClient.newCallByteArrayResponse { url(url) }
                if (bytes.isEmpty()) error("empty body for $url")
                file.writeBytes(bytes)
            }
            copy(backgroundImageUri = "file://${file.absolutePath}")
        }.getOrElse { e ->
            AppLog.error("Theme", "Background image download failed: $url", e)
            copy(backgroundImageUri = null)
        }
    }

    /**
     * 处理参照实现 ReadConfig 里的绝对路径背景图 —— 多数情况指向参照实现自己的沙盒目录，
     * Android 11+ 跨包根本读不到。能读到时复制到 MoRealm 自己的 bgCacheDir 让后续主题
     * 切换/重启后仍可用；读不到时把路径加到 inaccessibleBgPaths 让 UI toast，uri 抹空。
     */
    private fun ThemeEntity.resolveFileBg(
        path: String,
        inaccessibleBgPaths: MutableList<String>,
    ): ThemeEntity {
        val src = File(path)
        // canRead() 在沙盒路径上会返回 false（即便文件存在），是最直接的可访问性检测
        if (!src.exists() || !src.canRead()) {
            inaccessibleBgPaths.add(path)
            AppLog.warn("Theme", "Legacy bg path inaccessible (cross-package sandbox): $path")
            return copy(backgroundImageUri = null)
        }
        return runCatching {
            val ext = src.extension.ifBlank { "jpg" }
            val dst = File(bgCacheDir, md5(path) + ".$ext")
            if (!dst.exists() || dst.length() != src.length()) {
                src.inputStream().use { input -> dst.outputStream().use { input.copyTo(it) } }
            }
            copy(backgroundImageUri = "file://${dst.absolutePath}")
        }.getOrElse { e ->
            AppLog.error("Theme", "Background image copy failed: $path", e)
            inaccessibleBgPaths.add(path)
            copy(backgroundImageUri = null)
        }
    }

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    suspend fun deleteCustomTheme(themeId: String) {
        themeMutationMutex.withLock {
            val active = themeDao.deleteCustomAndActivateFallback(
                id = themeId,
                fallbackId = BuiltinThemes.moRealm.id,
            )
            active?.let { preferences.setActiveTheme(it.id, it.isNightTheme) }
        }
    }

    /**
     * 撤销删除：把 [theme] 整条原样写回。配合 UI Snackbar 撤销用 — UI 删除前先拿到
     * 完整 entity，撤销时调本方法。不强制 activate，调用方按需自己 [activateTheme]：
     * 例如撤销时如果之前 active 已切到默认，是否要切回看产品偏好。
     *
     * 内置主题不允许通过这条路径恢复（理论上也不会被删，[deleteCustomTheme] 已挡）。
     */
    suspend fun restoreCustomTheme(theme: ThemeEntity) {
        if (theme.isBuiltin) return
        themeDao.insert(theme.copy(isActive = false))
    }

    suspend fun ensureBuiltinThemes() {
        themeMutationMutex.withLock {
            val builtins = BuiltinThemes.all()
            // Only choose a system-aware fallback for a genuinely empty theme
            // table. An existing custom active row is retained by the DAO.
            val followSystem = preferences.getFollowSystemThemeSync()
            val firstThemeId = if (followSystem) {
                val sysIsNight = isSystemInNightMode()
                if (sysIsNight) BuiltinThemes.moRealm.id else BuiltinThemes.paper.id
            } else {
                builtins.first().id
            }
            val active = themeDao.ensureBuiltins(builtins, firstThemeId)
            if (active != null) {
                // Keep the synchronous mirror aligned with the row selected in
                // the transaction, including a retained custom theme.
                preferences.setActiveTheme(active.id, active.isNightTheme)
            }
        }
    }

    private fun isSystemInNightMode(): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }
}
