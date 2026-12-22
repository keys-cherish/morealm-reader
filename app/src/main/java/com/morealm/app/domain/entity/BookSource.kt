package com.morealm.app.domain.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.morealm.app.domain.entity.rule.BookInfoRule
import com.morealm.app.domain.entity.rule.ContentRule
import com.morealm.app.domain.entity.rule.ExploreRule
import com.morealm.app.domain.entity.rule.ReviewRule
import com.morealm.app.domain.entity.rule.SearchRule
import com.morealm.app.domain.entity.rule.TocRule
import com.morealm.app.domain.analyzeRule.JsExtensions
import com.morealm.app.domain.http.CacheManager
import com.morealm.app.domain.http.CookieStore
import com.morealm.app.domain.source.SourceLoginScriptApi
import kotlinx.serialization.builtins.serializer
import com.script.ScriptBindings
import com.script.rhino.RhinoScriptEngine
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }

/**
 * 书源实体 - 完整的在线书源数据结构
 * 使用 TypeConverters 将规则子对象序列化为JSON存储
 */
@Serializable
@TypeConverters(BookSource.Converters::class)
@Entity(
    tableName = "book_sources",
    indices = [(Index(value = ["bookSourceUrl"], unique = false))]
)
data class BookSource(
    @PrimaryKey
    var bookSourceUrl: String = "",
    var bookSourceName: String = "",
    var bookSourceGroup: String? = null,
    var bookSourceType: Int = 0, // 0=text, 1=audio, 2=image, 3=file
    var bookUrlPattern: String? = null,
    @ColumnInfo(defaultValue = "0")
    var customOrder: Int = 0,
    @ColumnInfo(defaultValue = "1")
    var enabled: Boolean = true,
    @ColumnInfo(defaultValue = "1")
    var enabledExplore: Boolean = true,
    var enabledCookieJar: Boolean? = null,
    var concurrentRate: String? = null,
    var header: String? = null,
    var loginUrl: String? = null,
    var loginUi: String? = null,
    var loginCheckJs: String? = null,
    var coverDecodeJs: String? = null,
    var bookSourceComment: String? = null,
    var variableComment: String? = null,
    var jsLib: String? = null,
    var lastUpdateTime: Long = 0,
    var respondTime: Long = 180000L,
    var weight: Int = 0,
    var exploreUrl: String? = null,
    var searchUrl: String? = null,
    var ruleExplore: ExploreRule? = null,
    var ruleSearch: SearchRule? = null,
    var ruleBookInfo: BookInfoRule? = null,
    var ruleToc: TocRule? = null,
    var ruleContent: ContentRule? = null,
    var ruleReview: ReviewRule? = null,
    /**
     * Last error message from the most recent CheckSource pass. Null when the source
     * passed the 4-step check (search/info/toc/content). UI surfaces this as a red
     * underline + tooltip on the source list. Cleared when the user re-enables the
     * source manually or it passes a subsequent check.
     */
    @ColumnInfo(defaultValue = "NULL")
    var errorMsg: String? = null,
    /** Wall-clock ms of the most recent CheckSource pass. 0 = never checked. */
    @ColumnInfo(defaultValue = "0")
    var lastCheckTime: Long = 0,
) {
    // 历史上这里有 PK-only equals/hashCode override（只比 bookSourceUrl），
    // 设计意图是让 Set<BookSource> 按 url 去重。2026-05-18 审计：全项目零处依赖
    // （无 Set<BookSource> / HashSet<BookSource> / HashMap<BookSource,*> /.distinct
    // on List<BookSource>），反而触发 Compose dedup 三处错判（mutableStateOf /
    // derivedStateOf / remember keys 都走 equals → toggle 后 url 全相同 → 判
    // "无变化" → UI 永不刷新）。2026-05-17/18 跨 2 天修了 4 次的根因。
    // 现已删除 override，用 data class 默认全字段 equals。如未来需要 PK 比较，
    // 改用显式 [getKey] 或 `a.bookSourceUrl == b.bookSourceUrl`，不要 override equals。
    // 详 [[source-toggle-no-recompose]] / [[entity-equals-audit-findings]]。

    fun getKey(): String = bookSourceUrl

    fun getSource(): BookSource = this

    fun getSearchRule(): SearchRule {
        ruleSearch?.let { return it }
        val rule = SearchRule(); ruleSearch = rule; return rule
    }

    fun getExploreRule(): ExploreRule {
        ruleExplore?.let { return it }
        val rule = ExploreRule(); ruleExplore = rule; return rule
    }

    fun getBookInfoRule(): BookInfoRule {
        ruleBookInfo?.let { return it }
        val rule = BookInfoRule(); ruleBookInfo = rule; return rule
    }

    fun getTocRule(): TocRule {
        ruleToc?.let { return it }
        val rule = TocRule(); ruleToc = rule; return rule
    }

    fun getContentRule(): ContentRule {
        ruleContent?.let { return it }
        val rule = ContentRule(); ruleContent = rule; return rule
    }

    fun getDisplayNameGroup(): String {
        return if (bookSourceGroup.isNullOrBlank()) bookSourceName
        else String.format("%s (%s)", bookSourceName, bookSourceGroup)
    }

    // ── 登录体系 ──

    fun getLoginJs(): String? {
        val loginJs = loginUrl
        return when {
            loginJs == null -> null
            loginJs.startsWith("@js:") -> loginJs.substring(4)
            loginJs.startsWith("<js>") -> loginJs.substring(4, loginJs.lastIndexOf("<"))
            else -> loginJs
        }
    }

    /**
     * 判断 loginUrl 是否为纯 URL（非JS脚本）
     */
    fun isLoginUrlPureUrl(): Boolean {
        val url = loginUrl ?: return false
        return !url.startsWith("@js:") && !url.startsWith("<js>")
    }

    /**
     * 执行登录脚本，传入用户填写的表单数据。
     *
     * 注入的 bindings 与参照实现 SourceLoginDialog.login 对齐：
     *  - `result` = [loginData] 表单值
     *  - `book` / `chapter` = null（MoRealm 登录入口当前不携带书上下文，与参照实现
     *    "从书源管理页直接登录"路径一致；如需带书上下文走 SourceLoginActivity 那条路再补）
     *  - `isLongClick` = false
     *
     * [extraBindings] 让调用方追加副绑定（典型：`loginExt = SourceLoginScriptApi(...)`），
     * 由 ViewModel 在创建时持有 lambda 把 JS 反向通道映射到 SharedFlow。
     *
     * [preludeJs] 会拼到脚本最前面。典型用途：`SourceLoginScriptApi.LEGACY_JAVA_COMPAT_PRELUDE`
     * 让参照实现原生 `java.upLoginData` 类写法零改动跑通。空串时按老逻辑处理。
     */
    fun login(
        loginData: Map<String, String> = emptyMap(),
        preludeJs: String = "",
        extraBindings: ((ScriptBindings) -> Unit)? = null,
        coroutineContext: CoroutineContext = EmptyCoroutineContext,
        loginApi: SourceLoginScriptApi? = null,
    ) {
        val loginJs = getLoginJs()
        if (!loginJs.isNullOrBlank()) {
            val js = """$preludeJs$loginJs
                if(typeof login=='function'){
                    login.apply(this);
                } else {
                    throw('Function login not implements!!!')
                }
            """.trimIndent()
            evalJS(
                jsStr = js,
                extraBindings = { bindings ->
                    bindings["result"] = loginData.toMutableMap()
                    bindings["book"] = null
                    bindings["chapter"] = null
                    bindings["isLongClick"] = false
                    extraBindings?.invoke(bindings)
                },
                coroutineContext = coroutineContext,
                loginApi = loginApi,
            )
        }
    }

    /**
     * 获取登录头部信息
     */
    fun getLoginHeader(): String? {
        return CacheManager.get("loginHeader_${getKey()}")
    }

    fun getLoginHeaderMap(): Map<String, String>? {
        val cache = getLoginHeader() ?: return null
        return try {
            jsonParser.decodeFromString<Map<String, String>>(cache)
        } catch (_: Exception) { null }
    }

    /**
     * 保存登录头部信息
     */
    fun putLoginHeader(header: String) {
        try {
            val headerMap = jsonParser.decodeFromString<Map<String, String>>(header)
            val cookie = headerMap["Cookie"] ?: headerMap["cookie"]
            cookie?.let { CookieStore.replaceCookie(getKey(), it) }
        } catch (_: Exception) {}
        CacheManager.put("loginHeader_${getKey()}", header)
    }

    fun removeLoginHeader() {
        CacheManager.delete("loginHeader_${getKey()}")
        CookieStore.removeCookie(getKey())
    }

    /**
     * 获取用户登录信息（明文 JSON 字符串）。
     * 兼容旧数据：若缓存值不带 AES 魔数，按明文返回；新数据自动解密。
     * 与参照实现 [BaseSource.getLoginInfo] 行为对齐（解密失败兜底）。
     */
    fun getLoginInfo(): String? {
        val raw = CacheManager.get("userInfo_${getKey()}") ?: return null
        return com.morealm.app.domain.source.LoginCrypto.tryDecrypt(raw) ?: raw
    }

    fun getLoginInfoMap(): Map<String, String>? {
        // 缓存命中：直接 decode
        val info = getLoginInfo()
        if (info != null) {
            return try {
                jsonParser.decodeFromString<Map<String, String>>(info)
            } catch (_: Exception) { null }
        }
        // 缓存未命中 → 用 loginUi 默认值兜底初始化（移植参照实现 BaseSource:187-215）。
        // 仅在 loginUi 是普通 JSON（非 @js: / <js> 前缀）时直接生效；JS 前缀场景由
        // SourceLoginViewModel.parseLoginUi 在打开对话框时统一处理，避免在 entity 层
        // 拉起脚本引擎（线程 / 错误处理都更适合放 ViewModel）。
        val ui = loginUi
        if (ui.isNullOrBlank() || ui.startsWith("@js:") || ui.startsWith("<js>")) return null
        return try {
            // 复用 jsonParser 解析 RowUi-like 数组，仅取 name + default，过滤 button
            val rowsJson = jsonParser.parseToJsonElement(ui)
            val list = rowsJson as? kotlinx.serialization.json.JsonArray ?: return null
            val initial = mutableMapOf<String, String>()
            for (el in list) {
                val obj = el as? kotlinx.serialization.json.JsonObject ?: continue
                val name = (obj["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: continue
                val type = (obj["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "text"
                if (type == "button") continue
                val default = (obj["default"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
                initial[name] = default
            }
            if (initial.isEmpty()) return null
            // 把默认值持久化到缓存，下次直接命中（与参照实现行为一致）
            putLoginInfo(jsonParser.encodeToString(
                kotlinx.serialization.builtins.MapSerializer(
                    String.serializer(),
                    String.serializer(),
                ),
                initial,
            ))
            initial
        } catch (_: Exception) { null }
    }

    /**
     * 保存用户登录信息（始终写入加密形式）。
     * 旧明文用户升级后**首次写入时**自动迁移为密文。
     */
    fun putLoginInfo(info: String): Boolean {
        return try {
            CacheManager.put("userInfo_${getKey()}", com.morealm.app.domain.source.LoginCrypto.encrypt(info))
            true
        } catch (_: Exception) { false }
    }

    fun removeLoginInfo() {
        CacheManager.delete("userInfo_${getKey()}")
    }

    // ── 自定义变量 ──

    /**
     * 设置书源级自定义变量（供JS中 source.setVariable/source.getVariable 调用）
     */
    fun setVariable(variable: String?) {
        if (variable != null) {
            CacheManager.put("sourceVariable_${getKey()}", variable)
        } else {
            CacheManager.delete("sourceVariable_${getKey()}")
        }
    }

    fun getVariable(): String {
        return CacheManager.get("sourceVariable_${getKey()}") ?: ""
    }

    /**
     * 保存数据（供JS中 source.put/source.get 调用）
     */
    fun put(key: String, value: String): String {
        CacheManager.put("v_${getKey()}_${key}", value)
        return value
    }

    fun get(key: String): String {
        return CacheManager.get("v_${getKey()}_${key}") ?: ""
    }

    // ── Header ──

    fun getHeaderMap(
        hasLoginHeader: Boolean = false,
        coroutineContext: CoroutineContext = EmptyCoroutineContext,
    ): HashMap<String, String> = HashMap<String, String>().apply {
        header?.let {
            try {
                val headerStr = when {
                    it.startsWith("@js:", true) -> evalJS(
                        it.substring(4),
                        coroutineContext = coroutineContext,
                    ).toString()
                    it.startsWith("<js>", true) -> evalJS(
                        it.substring(4, it.lastIndexOf("<")),
                        coroutineContext = coroutineContext,
                    ).toString()
                    else -> it
                }
                jsonParser.decodeFromString<Map<String, String>>(headerStr).let { map -> putAll(map) }
            } catch (_: Exception) {}
        }
        if (!containsKey("User-Agent")) {
            put("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
        }
        if (hasLoginHeader) {
            getLoginHeaderMap()?.let { putAll(it) }
        }
    }

    // ── JS执行 ──

    /**
     * 执行JS（书源级别，供header中@js:调用、login脚本等）
     */
    fun evalJS(
        jsStr: String,
        extraBindings: ((ScriptBindings) -> Unit)? = null,
        coroutineContext: CoroutineContext = EmptyCoroutineContext,
        loginApi: SourceLoginScriptApi? = null,
    ): Any? {
        return JsExtensions.withRuntimeContext(this, coroutineContext) {
            val bindings = ScriptBindings()
            bindings["java"] = JsExtensions
            bindings["source"] = this
            bindings["baseUrl"] = bookSourceUrl
            bindings["cookie"] = CookieStore
            bindings["cache"] = CacheManager
            extraBindings?.invoke(bindings)
            try {
                val scope = com.morealm.app.domain.source.SourceScriptRuntime.shared.createScope(
                    bindings,
                    jsLib,
                    coroutineContext,
                )
                loginApi?.let { api ->
                    // Install the login bridge after jsLib has run so library globals still see
                    // the regular JsExtensions object. The bridge itself has that object as its
                    // prototype and owns only login-specific methods.
                    scope.put("java", scope, api.createJavaBridge(scope, JsExtensions))
                }
                RhinoScriptEngine.eval(jsStr, scope, coroutineContext)
            } catch (e: Throwable) {
                // 把书源名打到 log——RhinoScriptEngine 看不到 source 实例，但定位
                // 「哪个源的 JS 触发栈溢出 / 抛错」对运维至关重要。脚本前 80 字符
                // 也 dump 出来，配合 logcat tag=RhinoEngine 的栈帧能精确定位是
                // loginUrl / loginCheckJs / jsLib / header @js 哪一段。
                if (e !is CancellationException) {
                    com.morealm.app.core.log.AppLog.warn(
                        "BookSource.evalJS",
                        "evalJS failed [source='${bookSourceName}' url='${bookSourceUrl}']: " +
                            "${e.message?.take(120)} | jsHead='${jsStr.take(80).replace("\n", "\\n")}'",
                        e,
                    )
                }
                throw e
            }
        }
    }

    class Converters {
        @TypeConverter
        fun exploreRuleToString(rule: ExploreRule?): String = jsonParser.encodeToString(ExploreRule.serializer().nullable, rule)
        @TypeConverter
        fun stringToExploreRule(json: String?): ExploreRule? =
            json?.let { runCatching { jsonParser.decodeFromString<ExploreRule>(it) }.getOrNull() }

        @TypeConverter
        fun searchRuleToString(rule: SearchRule?): String = jsonParser.encodeToString(SearchRule.serializer().nullable, rule)
        @TypeConverter
        fun stringToSearchRule(json: String?): SearchRule? =
            json?.let { runCatching { jsonParser.decodeFromString<SearchRule>(it) }.getOrNull() }

        @TypeConverter
        fun bookInfoRuleToString(rule: BookInfoRule?): String = jsonParser.encodeToString(BookInfoRule.serializer().nullable, rule)
        @TypeConverter
        fun stringToBookInfoRule(json: String?): BookInfoRule? =
            json?.let { runCatching { jsonParser.decodeFromString<BookInfoRule>(it) }.getOrNull() }

        @TypeConverter
        fun tocRuleToString(rule: TocRule?): String = jsonParser.encodeToString(TocRule.serializer().nullable, rule)
        @TypeConverter
        fun stringToTocRule(json: String?): TocRule? =
            json?.let { runCatching { jsonParser.decodeFromString<TocRule>(it) }.getOrNull() }

        @TypeConverter
        fun contentRuleToString(rule: ContentRule?): String = jsonParser.encodeToString(ContentRule.serializer().nullable, rule)
        @TypeConverter
        fun stringToContentRule(json: String?): ContentRule? =
            json?.let { runCatching { jsonParser.decodeFromString<ContentRule>(it) }.getOrNull() }

        @TypeConverter
        fun reviewRuleToString(rule: ReviewRule?): String =
            jsonParser.encodeToString(ReviewRule.serializer().nullable, rule)
        @TypeConverter
        fun stringToReviewRule(json: String?): ReviewRule? =
            json?.let { runCatching { jsonParser.decodeFromString<ReviewRule>(it) }.getOrNull() }
    }
}
