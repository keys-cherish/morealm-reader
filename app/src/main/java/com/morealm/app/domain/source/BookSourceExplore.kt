package com.morealm.app.domain.source

import androidx.annotation.Keep
import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.analyzeRule.JsExtensions
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.rule.ExploreKind
import com.morealm.app.domain.http.CacheManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * 书源发现分类解析（参照实现 BookSourceExtensions.exploreKinds）。
 *
 * exploreUrl 是"分类配置"而非可直接请求的 URL，支持三种形态：
 *  1. JSON 数组：`[{"title":"玄幻","url":"/xuanhuan/{{page}}","style":{...}}, ...]`
 *  2. `标题::URL` 多行/`&&` 分隔文本：`玄幻::/xuanhuan/{{page}}&&都市::/dushi/{{page}}`
 *  3. `@js:` / `<js>` 脚本——求值后再按 1/2 解析
 *
 * 缓存策略与参照实现对齐：
 *  - 解析结果进内存 [exploreKindsMap]。key 包含发现脚本、jsLib、源变量和
 *    infoMap 状态；分类配置或脚本状态一变 key 即变，无需依赖 UI 手动刷新；
 *  - JS 求值结果额外落 [CacheManager]（DB 持久化）——脚本可能拉网络/耗时，
 *    冷启动直接复用上次求值文本，避免重复执行；
 *  - 每源一把 [Mutex]，发现页并发展开同一源时只解析一次。
 */
object BookSourceExplore {

    private const val TAG = "BookSourceExplore"
    private const val JS_CACHE_PREFIX = "exploreKindsJs_"
    private const val INFO_MAP_PREFIX = "exploreInfoMap_"

    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mapJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val mutexMap = ConcurrentHashMap<String, Mutex>()
    private val exploreKindsMap = ConcurrentHashMap<String, List<ExploreKind>>()
    private val infoMaps = ConcurrentHashMap<String, ExploreInfoMap>()

    /**
     * Mutable source-scoped values exposed to discovery actions as `infoMap`.
     *
     * The reference app exposes `save`/`saveNow` in addition to map operations.
     * Keeping those small methods here lets old aggregate sources continue to
     * persist a selected filter without giving scripts access to an Android
     * context or the database itself.
     */
    @Keep
    @Suppress("unused")
    class ExploreInfoMap internal constructor(
        private val sourceUrl: String,
        initial: Map<String, String>,
    ) : MutableMap<String, String> by (ConcurrentHashMap<String, String>().apply { putAll(initial) }) {
        @Volatile
        private var saveTimeSeconds: Int = 0

        @Volatile
        private var saveRequested: Boolean = false

        @JvmOverloads
        fun save(time: Int = 0, need: Boolean = true) {
            saveTimeSeconds = time.coerceAtLeast(0)
            saveRequested = need
            if (need) saveNow()
        }

        fun saveNow() {
            if (!saveRequested && saveTimeSeconds == 0) {
                // Explicit saveNow is still allowed even when save() was not
                // called; it is useful for source scripts that use the shorter
                // reference API.
            }
            BookSourceExplore.persistInfoMap(sourceUrl, this, saveTimeSeconds)
            saveRequested = false
        }
    }

    /** Return the stable info map used by a source's discovery controls. */
    fun infoMap(source: BookSource): ExploreInfoMap = infoMaps.getOrPut(source.bookSourceUrl) {
        loadInfoMap(source.bookSourceUrl)
    }

    /** Persist control values after a user edit that has no action script. */
    fun saveInfoMap(source: BookSource, values: ExploreInfoMap = infoMap(source)) {
        persistInfoMap(source.bookSourceUrl, values, 0)
    }

    /**
     * Exposed for regression tests and diagnostics. The digest deliberately
     * hides user values while proving that changing relevant state changes the
     * parsed discovery cache namespace.
     */
    internal fun cacheKeyFor(source: BookSource): String = source.exploreKindsKey()

    private fun BookSource.exploreKindsKey(): String {
        val state = listOf(
            // These are the fields used by the two Legado references when a
            // discovery JS script derives host/category data.
            safeSourceValue { getVariable() },
            safeSourceValue { get("type") },
            safeSourceValue { get("order") },
            safeSourceValue { get("hostIndex") },
            safeSourceValue { get("host") },
            // Login/header changes can affect an @js: category fetch too.
            safeSourceValue { getLoginHeader() },
            safeSourceValue { getLoginInfo() },
            header.orEmpty(),
            infoMap(this).entries
                .sortedBy { it.key }
                .joinToString("\u001f") { "${it.key}=${it.value}" },
        ).joinToString("\u001e")
        return JsExtensions.md5Encode(
            listOf(
                bookSourceUrl,
                exploreUrl.orEmpty(),
                jsLib.orEmpty(),
                lastUpdateTime.toString(),
                state,
            ).joinToString("\n"),
        )
    }

    /**
     * 解析书源的发现分类列表。线程安全，可从任意协程调用；结果缓存后 O(1) 返回。
     * 解析失败时返回单项 `ERROR:` 分类（title 带错误消息，url 是堆栈），与参照实现
     * 一致——发现页可以据此给用户展示可点击的错误详情而不是静默空列表。
     */
    suspend fun exploreKinds(source: BookSource): List<ExploreKind> {
        val exploreUrl = source.exploreUrl
        if (exploreUrl.isNullOrBlank()) return emptyList()
        return withContext(Dispatchers.IO) {
            val key = source.exploreKindsKey()
            exploreKindsMap[key]?.let { return@withContext it }
            val mutex = mutexMap.getOrPut(source.bookSourceUrl) { Mutex() }
            mutex.withLock {
                exploreKindsMap[key] ?: parseExploreKinds(source, exploreUrl, key).also {
                    exploreKindsMap[key] = it
                }
            }
        }
    }

    /** 清空某源的分类缓存（内存 + JS 求值缓存），下次 [exploreKinds] 重新解析。 */
    suspend fun clearCache(source: BookSource) {
        withContext(Dispatchers.IO) {
            val key = source.exploreKindsKey()
            safeCacheDelete(JS_CACHE_PREFIX + key)
            exploreKindsMap.remove(key)
        }
    }

    /**
     * Execute one dynamic discovery action with the same source and coroutine
     * context as the caller. Actions are deliberately explicit API calls; this
     * method is never invoked while a control is merely being rendered.
     */
    suspend fun executeAction(
        source: BookSource,
        action: String?,
        values: ExploreInfoMap = infoMap(source),
        loginApi: SourceLoginScriptApi? = null,
    ): Any? {
        val script = normalizeAction(action) ?: return null
        currentCoroutineContext().ensureActive()
        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val result = source.evalJS(
                jsStr = script,
                extraBindings = { bindings -> bindings["infoMap"] = values },
                coroutineContext = currentCoroutineContext(),
                loginApi = loginApi,
            )
            // Persist every user action. Sources that do not call infoMap.save()
            // still retain their selected values across process recreation.
            persistInfoMap(source.bookSourceUrl, values, 0)
            result
        }
    }

    private suspend fun parseExploreKinds(
        source: BookSource,
        exploreUrl: String,
        cacheKey: String,
    ): List<ExploreKind> {
        val kinds = arrayListOf<ExploreKind>()
        try {
            var ruleStr: String = exploreUrl
            if (exploreUrl.startsWith("<js>", true) || exploreUrl.startsWith("@js:", true)) {
                val cached = safeCacheGet(JS_CACHE_PREFIX + cacheKey)
                ruleStr = if (!cached.isNullOrBlank()) {
                    cached
                } else {
                    val jsStr = if (exploreUrl.startsWith("@")) {
                        exploreUrl.substring(4)
                    } else {
                        exploreUrl.substring(4, exploreUrl.lastIndexOf("<"))
                    }
                    currentCoroutineContext().ensureActive()
                    val evaluated = source.evalJS(
                        jsStr = jsStr,
                        extraBindings = { bindings -> bindings["infoMap"] = infoMap(source) },
                        coroutineContext = currentCoroutineContext(),
                    )?.toString()?.trim().orEmpty()
                    if (evaluated.isValidExploreKindsRule()) {
                        safeCachePut(JS_CACHE_PREFIX + cacheKey, evaluated)
                    }
                    evaluated
                }
            }
            if (!ruleStr.isValidExploreKindsRule()) {
                return kinds
            }
            if (ruleStr.isJsonArray()) {
                kinds.addAll(
                    jsonParser.decodeFromString(ListSerializer(ExploreKind.serializer()), ruleStr)
                )
            } else {
                ruleStr.split("(&&|\n)+".toRegex()).forEach { kindStr ->
                    val trimmed = kindStr.trim()
                    if (trimmed.isBlank()) return@forEach
                    val separator = trimmed.indexOf("::")
                    if (separator < 0) {
                        kinds.add(ExploreKind(title = trimmed))
                    } else {
                        kinds.add(
                            ExploreKind(
                                title = trimmed.substring(0, separator).trim(),
                                url = trimmed.substring(separator + 2).trim().ifBlank { null },
                            ),
                        )
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            kinds.add(ExploreKind("ERROR:${error.localizedMessage}", error.stackTraceToString()))
            AppLog.warn(TAG, "exploreKinds parse failed for '${source.bookSourceName}': ${error.message}")
        }
        return kinds
    }

    private fun String.isValidExploreKindsRule(): Boolean {
        val value = trim()
        return value.isNotEmpty() &&
            !value.equals("null", ignoreCase = true) &&
            !value.equals("undefined", ignoreCase = true)
    }

    private fun String.isJsonArray(): Boolean {
        val str = trim()
        return str.startsWith("[") && str.endsWith("]")
    }

    private fun normalizeAction(action: String?): String? {
        var value = action?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.startsWith("@js:", true)) value = value.substring(4).trim()
        else if (value.startsWith("<js>", true)) {
            val end = value.lastIndexOf("<")
            value = if (end > 4) value.substring(4, end).trim() else value.substring(4).trim()
        }
        if (value.startsWith("javascript:", true)) value = value.substring(11).trim()
        if (value.startsWith("{{") && value.endsWith("}}")) {
            value = value.substring(2, value.length - 2).trim()
        }
        return value.takeIf { it.isNotEmpty() }
    }

    private fun loadInfoMap(sourceUrl: String): ExploreInfoMap {
        val initial = safeCacheGet(INFO_MAP_PREFIX + JsExtensions.md5Encode(sourceUrl))
            ?.let { encoded ->
                runCatching {
                    mapJson.decodeFromString(
                        MapSerializer(String.serializer(), String.serializer()),
                        encoded,
                    )
                }.getOrNull()
            }
            .orEmpty()
        return ExploreInfoMap(sourceUrl, initial)
    }

    private fun persistInfoMap(sourceUrl: String, values: Map<String, String>, saveTime: Int) {
        val encoded = runCatching {
            mapJson.encodeToString(
                MapSerializer(String.serializer(), String.serializer()),
                values.entries.sortedBy { it.key }.associate { it.key to it.value },
            )
        }.getOrNull() ?: return
        runCatching {
            CacheManager.put(
                INFO_MAP_PREFIX + JsExtensions.md5Encode(sourceUrl),
                encoded,
                saveTime,
            )
        }
    }

    private fun safeCacheGet(key: String): String? = runCatching { CacheManager.get(key) }.getOrNull()

    private fun safeCachePut(key: String, value: String) {
        runCatching { CacheManager.put(key, value) }
    }

    private fun safeCacheDelete(key: String) {
        runCatching { CacheManager.delete(key) }
    }

    private fun <T> safeSourceValue(block: () -> T?): String =
        runCatching { block()?.toString().orEmpty() }.getOrDefault("")
}

suspend fun BookSource.exploreKinds(): List<ExploreKind> = BookSourceExplore.exploreKinds(this)

suspend fun BookSource.clearExploreKindsCache() = BookSourceExplore.clearCache(this)

suspend fun BookSource.executeExploreAction(
    action: String?,
    values: BookSourceExplore.ExploreInfoMap = BookSourceExplore.infoMap(this),
    loginApi: SourceLoginScriptApi? = null,
): Any? = BookSourceExplore.executeAction(this, action, values, loginApi)
