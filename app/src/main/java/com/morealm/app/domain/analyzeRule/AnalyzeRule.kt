package com.morealm.app.domain.analyzeRule

import android.os.Looper
import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.SearchBook
import com.morealm.app.domain.http.BackstageWebView
import com.script.CompiledScript
import com.script.ScriptBindings
import com.script.rhino.RhinoScriptEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.apache.commons.text.StringEscapeUtils
import org.jsoup.nodes.Node
import org.mozilla.javascript.NativeObject
import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.Undefined
import java.lang.ref.WeakReference
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * 解析规则获取结果
 * 支持 JSoup/CSS、XPath、JSONPath、JS、Regex 五种解析模式
 */
@Suppress("unused", "RegExpRedundantEscape", "MemberVisibilityCanBePrivate")
class AnalyzeRule(
    private var ruleData: RuleDataInterface? = null,
    private val source: BookSource? = null,
) {

    private var chapter: com.morealm.app.domain.entity.BookChapter? = null
    private var nextChapterUrl: String? = null
    private var content: Any? = null
    private var baseUrl: String? = null
    private var redirectUrl: URL? = null
    private var isJSON: Boolean = false
    private var isRegex: Boolean = false

    private var analyzeByXPath: AnalyzeByXPath? = null
    private var analyzeByJSoup: AnalyzeByJSoup? = null
    private var analyzeByJSonPath: AnalyzeByJSonPath? = null

    private val stringRuleCache = hashMapOf<String, List<SourceRule>>()
    private val regexCache = hashMapOf<String, Regex?>()

    private var coroutineContext: CoroutineContext = EmptyCoroutineContext

    @JvmOverloads
    fun setContent(content: Any?, baseUrl: String? = null): AnalyzeRule {
        if (content == null) {
            AppLog.warn("AnalyzeRule", "setContent received null, using empty string")
            this.content = ""
        } else {
            this.content = content
        }
        isJSON = when (content) {
            is Node -> false
            else -> {
                val s = content.toString().trimStart()
                s.startsWith("{") || s.startsWith("[")
            }
        }
        setBaseUrl(baseUrl)
        analyzeByXPath = null
        analyzeByJSoup = null
        analyzeByJSonPath = null
        return this
    }

    fun setBaseUrl(baseUrl: String?): AnalyzeRule {
        baseUrl?.let { this.baseUrl = it }
        return this
    }

    fun setRedirectUrl(url: String): URL? {
        try { redirectUrl = URL(url) } catch (e: Exception) {
            AppLog.warn("AnalyzeRule", "URL($url) error: ${e.localizedMessage}")
        }
        return redirectUrl
    }

    private fun getAnalyzeByXPath(o: Any): AnalyzeByXPath {
        return if (o != content) AnalyzeByXPath(o)
        else { if (analyzeByXPath == null) analyzeByXPath = AnalyzeByXPath(content!!); analyzeByXPath!! }
    }

    private fun getAnalyzeByJSoup(o: Any): AnalyzeByJSoup {
        return if (o != content) AnalyzeByJSoup(o)
        else { if (analyzeByJSoup == null) analyzeByJSoup = AnalyzeByJSoup(content!!); analyzeByJSoup!! }
    }

    private fun getAnalyzeByJSonPath(o: Any): AnalyzeByJSonPath {
        return if (o != content) AnalyzeByJSonPath(o)
        else { if (analyzeByJSonPath == null) analyzeByJSonPath = AnalyzeByJSonPath(content!!); analyzeByJSonPath!! }
    }

    // ── JS 执行 ──

    fun evalJS(jsStr: String, result: Any? = null): Any? {
        // 熔断短路：同一 (bookSourceUrl, scriptHash) 连续失败 ≥ 阈值 且未过期 → 直接返回 null。
        // 不打日志（已知失败、避免噪音）；过期后清记录允许重试。
        val cacheKey = (source?.bookSourceUrl ?: "anon") + "::" + jsStr.hashCode()
        jsFailureCache[cacheKey]?.let { rec ->
            val age = System.currentTimeMillis() - rec.lastFailMs
            if (rec.count.get() >= JS_FAILURE_THRESHOLD && age < JS_FAILURE_RESET_MS) {
                return null
            }
            if (age >= JS_FAILURE_RESET_MS) {
                jsFailureCache.remove(cacheKey)
            }
        }
        return JsExtensions.withRuntimeContext(source, coroutineContext, ruleData, this) {
            val bindings = ScriptBindings()
            org.mozilla.javascript.Context.enter()
            try {
                // java 绑定全局工具对象；实际 source/ruleData/coroutineContext 由 ThreadLocal 上下文隔离。
                bindings["java"] = JsExtensions
                bindings["source"] = source
                bindings["book"] = ruleData
                bindings["baseUrl"] = baseUrl
                bindings["result"] = result
                bindings["chapter"] = chapter
                bindings["title"] = chapter?.title
                bindings["src"] = content
                bindings["nextChapterUrl"] = nextChapterUrl
                bindings["cookie"] = com.morealm.app.domain.http.CookieStore
                bindings["cache"] = com.morealm.app.domain.http.CacheManager
            } finally {
                org.mozilla.javascript.Context.exit()
            }
            val scope = com.morealm.app.domain.source.SourceScriptRuntime.shared.createScope(
                bindings, source?.jsLib, coroutineContext,
            )
            // 使用编译缓存：相同 JS 源码只编译一次，后续直接执行已编译脚本
            val script = normalizeJsSnippet(jsStr)
            val compiled = scriptCache.getOrPut(script) {
                try {
                    RhinoScriptEngine.compile(script)
                } catch (_: Exception) {
                    null
                }
            }
            try {
                val out = if (compiled != null) {
                    compiled.eval(scope, coroutineContext)
                } else {
                    RhinoScriptEngine.eval(script, scope, coroutineContext)
                }
                // 成功：清掉熔断计数（书源换网恢复后立即恢复正常）。
                jsFailureCache.remove(cacheKey)
                out
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Cancellation is control flow. It must reach the parent coroutine instead
                // of incrementing the source's JS failure fuse and returning a fake null.
                throw e
            } catch (e: Exception) {
                val rec = jsFailureCache.computeIfAbsent(cacheKey) {
                    JsFailureRecord(java.util.concurrent.atomic.AtomicInteger(0), 0L)
                }
                val n = rec.count.incrementAndGet()
                rec.lastFailMs = System.currentTimeMillis()
                when {
                    n < JS_FAILURE_THRESHOLD ->
                        AppLog.warn("AnalyzeRule", "JS eval error: ${e.message}")
                    n == JS_FAILURE_THRESHOLD ->
                        AppLog.warn(
                            "AnalyzeRule",
                            "JS rule short-circuited after $n failures " +
                                "(source=${source?.bookSourceUrl?.take(60)}): ${e.message?.take(80)}"
                        )
                    // n > THRESHOLD 不再重复打日志（熔断短路前已经 return null）
                }
                null
            }
        }
    }

    private fun normalizeJsSnippet(jsStr: String): String {
        val script = jsStr.trim().removePrefix("javascript:").trim()
        if (script.isEmpty()) return script
        // Multi-statement or block-like code: run as-is
        val looksLikeBlock = script.contains(';') || script.contains('\n') ||
            script.contains("return ") || script.contains("function") || script.contains("=>") ||
            script.startsWith("var ") || script.startsWith("let ") || script.startsWith("const ") ||
            script.startsWith("if") || script.startsWith("for") || script.startsWith("while") ||
            script.startsWith("try") || script.startsWith("switch") || script.startsWith("{")
        return if (looksLikeBlock) script else {
            // Wrap as expression, but fall back to raw if wrapping would cause syntax error
            try {
                RhinoScriptEngine.compile("($script)")
                "($script)"
            } catch (_: Exception) {
                script
            }
        }
    }

    // ── 获取文本列表 ──

    /**
     * 通过 [BackstageWebView] 在浏览器壳内执行书源 JS 拿正文（参照实现对齐）。
     *
     * 用于 `@webjs:` 规则：把上一步的 [result] 通过 JS 前缀注入为全局 `var result`，
     * 然后让书源 JS 在已加载页面（[content] 当 html，[baseUrl] 当 base）中执行。
     *
     * 不能在主线程调用 —— BackstageWebView 内部要 post 到主线程并 await，主线程死锁。
     * 同步 API 内部用 `runBlocking(coroutineContext)` 桥接，与 [ajax] 同款做法。
     */
    @Suppress("MemberVisibilityCanBePrivate")
    fun getWebJsResult(jsStr: String, result: Any?): String {
        if (Looper.getMainLooper().thread == Thread.currentThread()) {
            error("webJs must be called on a background thread")
        }
        val resultJsLiteral = jsResultLiteral(result)
        val wrappedJs = "var result = $resultJsLiteral;\n$jsStr"
        val targetUrl = baseUrl ?: ""
        val htmlContent = content?.toString()
        val headers = source?.getHeaderMap(true, coroutineContext)
        val tag = source?.getKey()
        return kotlin.runCatching {
            runBlocking(coroutineContext) {
                BackstageWebView(
                    url = targetUrl,
                    html = htmlContent,
                    javaScript = wrappedJs,
                    headerMap = headers,
                    tag = tag,
                ).getStrResponse().body.orEmpty()
            }
        }.getOrElse {
            AppLog.warn("AnalyzeRule", "webJs eval failed: ${it.message?.take(120)}")
            ""
        }
    }

    private fun jsResultLiteral(result: Any?): String = when (result) {
        null -> "null"
        is String -> "\"" + escapeJsString(result) + "\""
        is List<*> -> result.joinToString(prefix = "[", postfix = "]", separator = ",") {
            "\"" + escapeJsString(it?.toString().orEmpty()) + "\""
        }
        else -> "\"" + escapeJsString(result.toString()) + "\""
    }

    private fun escapeJsString(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")

    @JvmOverloads
    fun getStringList(rule: String?, mContent: Any? = null, isUrl: Boolean = false): List<String>? {
        if (rule.isNullOrEmpty()) return null
        val ruleList = splitSourceRuleCacheString(rule)
        return getStringList(ruleList, mContent, isUrl)
    }

    @JvmOverloads
    fun getStringList(
        ruleList: List<SourceRule>, mContent: Any? = null, isUrl: Boolean = false
    ): List<String>? {
        var result: Any? = null
        val content = mContent ?: this.content
        if (content != null && ruleList.isNotEmpty()) {
            result = content
            if (result is NativeObject) {
                val sourceRule = ruleList.first()
                putRule(sourceRule.putMap)
                sourceRule.makeUpRule(result)
                result = if (sourceRule.getParamSize() > 1) {
                    sourceRule.rule
                } else {
                    result[sourceRule.rule]
                }
                result?.let {
                    if (sourceRule.replaceRegex.isNotEmpty() && it is List<*>) {
                        result = it.map { o -> replaceRegex(o.toString(), sourceRule) }
                    } else if (sourceRule.replaceRegex.isNotEmpty()) {
                        result = replaceRegex(result.toString(), sourceRule)
                    }
                }
            } else if (result is Map<*, *> && isPlainMapKeyRule(ruleList)) {
                // 参照实现对齐: GSON 解析 JSON 后 LinkedTreeMap 直接键访问。MoRealm
                // 用 kotlinx.serialization，但这里兜底任意 Map（覆盖 LinkedTreeMap /
                // HashMap / kotlinx Json $unwrap）。
                result = (result as Map<*, *>)[ruleList.first().rule]
            } else {
                for (sourceRule in ruleList) {
                    putRule(sourceRule.putMap)
                    sourceRule.makeUpRule(result)
                    result ?: continue
                    val rule = sourceRule.rule
                    if (rule.isNotEmpty()) {
                        result = when (sourceRule.mode) {
                            Mode.WebJs -> getWebJsResult(rule, result).let { raw ->
                                runCatching {
                                    Json.decodeFromString<List<String>>(raw)
                                }.getOrNull() ?: raw
                            }
                            Mode.Js -> evalJS(rule, result)
                            Mode.Json -> getAnalyzeByJSonPath(result).getStringList(rule)
                            Mode.XPath -> getAnalyzeByXPath(result).getStringList(rule)
                            Mode.Default -> if (isJsonPathRule(rule)) {
                                getAnalyzeByJSonPath(result).getStringList(rule)
                            } else {
                                getAnalyzeByJSoup(result).getStringList(rule)
                            }
                            else -> rule
                        }
                    }
                    if (sourceRule.replaceRegex.isNotEmpty() && result is List<*>) {
                        val newList = ArrayList<String>()
                        for (item in result) newList.add(replaceRegex(item.toString(), sourceRule))
                        result = newList
                    } else if (sourceRule.replaceRegex.isNotEmpty()) {
                        result = replaceRegex(result.toString(), sourceRule)
                    }
                }
            }
        }
        if (result == null) return null
        if (result is String) result = result.split("\n")
        if (isUrl) {
            val urlList = ArrayList<String>()
            if (result is List<*>) {
                for (url in result) {
                    val absoluteURL = getAbsoluteURL(redirectUrl, url.toString())
                    if (absoluteURL.isNotEmpty() && !urlList.contains(absoluteURL)) urlList.add(absoluteURL)
                }
            }
            return urlList
        }
        @Suppress("UNCHECKED_CAST")
        return when (result) {
            is List<*> -> result.map { it.toString() }
            else -> listOf(result.toString())
        }
    }

    // ── 获取文本 ──

    @JvmOverloads
    fun getString(ruleStr: String?, mContent: Any? = null, isUrl: Boolean = false): String {
        if (ruleStr.isNullOrEmpty()) return ""
        val ruleList = splitSourceRuleCacheString(ruleStr)
        return getString(ruleList, mContent, isUrl)
    }

    fun getString(ruleStr: String?, unescape: Boolean): String {
        if (ruleStr.isNullOrEmpty()) return ""
        val ruleList = splitSourceRuleCacheString(ruleStr)
        return getString(ruleList, unescape = unescape)
    }

    @JvmOverloads
    fun getString(
        ruleList: List<SourceRule>, mContent: Any? = null, isUrl: Boolean = false, unescape: Boolean = true
    ): String {
        var result: Any? = null
        val content = mContent ?: this.content
        if (content != null && ruleList.isNotEmpty()) {
            result = content
            if (result is NativeObject) {
                val sourceRule = ruleList.first()
                putRule(sourceRule.putMap)
                sourceRule.makeUpRule(result)
                result = if (sourceRule.getParamSize() > 1) {
                    sourceRule.rule
                } else {
                    result[sourceRule.rule]?.toString()
                }?.let {
                    replaceRegex(it, sourceRule)
                }
            } else if (result is Map<*, *> && isPlainMapKeyRule(ruleList)) {
                // 参照实现对齐: GSON 解析 JSON 后 LinkedTreeMap 直接键访问。MoRealm
                // 用 kotlinx.serialization，但这里兜底任意 Map（覆盖 LinkedTreeMap /
                // HashMap / kotlinx Json $unwrap）。
                result = (result as Map<*, *>)[ruleList.first().rule]?.toString()
            } else {
                for (sourceRule in ruleList) {
                    putRule(sourceRule.putMap)
                    sourceRule.makeUpRule(result)
                    result ?: continue
                    val rule = sourceRule.rule
                    if (rule.isNotBlank() || sourceRule.replaceRegex.isEmpty()) {
                        result = when (sourceRule.mode) {
                            Mode.WebJs -> getWebJsResult(rule, result)
                            Mode.Js -> evalJS(rule, result)
                            Mode.Json -> getAnalyzeByJSonPath(result).getString(rule)
                            Mode.XPath -> getAnalyzeByXPath(result).getString(rule)
                            Mode.Default -> if (isJsonPathRule(rule)) {
                                getAnalyzeByJSonPath(result).getString(rule)
                            } else if (isUrl) {
                                getAnalyzeByJSoup(result).getString0(rule)
                            } else {
                                getAnalyzeByJSoup(result).getString(rule)
                            }
                            else -> rule
                        }
                    }
                    if (result != null && sourceRule.replaceRegex.isNotEmpty()) {
                        result = replaceRegex(result.toString(), sourceRule)
                    }
                }
            }
        }
        if (result == null) result = ""
        val resultStr = result.toString()
        val str = if (unescape && resultStr.indexOf('&') > -1) {
            StringEscapeUtils.unescapeHtml4(resultStr)
        } else resultStr
        if (isUrl) {
            return if (str.isBlank()) baseUrl ?: "" else getAbsoluteURL(redirectUrl, str)
        }
        return str
    }

    // ── 获取Element ──

    fun getElement(ruleStr: String): Any? {
        if (ruleStr.isEmpty()) return null
        var result: Any? = null
        val content = this.content
        val ruleList = splitSourceRule(ruleStr, true)
        if (content != null && ruleList.isNotEmpty()) {
            result = content
            for (sourceRule in ruleList) {
                putRule(sourceRule.putMap)
                sourceRule.makeUpRule(result)
                result ?: continue
                val rule = sourceRule.rule
                result = when (sourceRule.mode) {
                    Mode.Regex -> AnalyzeByRegex.getElement(result.toString(), rule.split("&&").filter { it.isNotBlank() }.toTypedArray())
                    Mode.WebJs -> {
                        val raw = getWebJsResult(rule, result)
                        runCatching {
                            Json.parseToJsonElement(raw)
                        }.getOrNull() ?: raw
                    }
                    Mode.Js -> evalJS(rule, result)
                    Mode.Json -> getAnalyzeByJSonPath(result).getObject(rule)
                    Mode.XPath -> getAnalyzeByXPath(result).getElements(rule)
                    else -> if (isJsonPathRule(rule)) {
                        getAnalyzeByJSonPath(result).getObject(rule)
                    } else {
                        getAnalyzeByJSoup(result).getElements(rule)
                    }
                }
                if (sourceRule.replaceRegex.isNotEmpty()) {
                    result = replaceRegex(result.toString(), sourceRule)
                }
            }
        }
        return result
    }

    // ── 获取列表 ──

    @Suppress("UNCHECKED_CAST")
    fun getElements(ruleStr: String): List<Any> {
        var result: Any? = null
        val content = this.content
        val ruleList = splitSourceRule(ruleStr, true)
        if (content != null && ruleList.isNotEmpty()) {
            result = content
            for (sourceRule in ruleList) {
                putRule(sourceRule.putMap)
                sourceRule.makeUpRule(result)
                result ?: continue
                val rule = sourceRule.rule
                result = when (sourceRule.mode) {
                    Mode.Regex -> AnalyzeByRegex.getElements(result.toString(), rule.split("&&").filter { it.isNotBlank() }.toTypedArray())
                    Mode.WebJs -> {
                        val raw = getWebJsResult(rule, result)
                        runCatching {
                            Json.parseToJsonElement(raw)
                                .let { je ->
                                    if (je is JsonArray) je.toList() else listOf(je)
                                }
                        }.getOrNull() ?: listOf(raw)
                    }
                    Mode.Js -> evalJS(rule, result)
                    Mode.Json -> getAnalyzeByJSonPath(result).getList(rule)
                    Mode.XPath -> getAnalyzeByXPath(result).getElements(rule)
                    else -> if (isJsonPathRule(rule)) {
                        getAnalyzeByJSonPath(result).getList(rule)
                    } else {
                        getAnalyzeByJSoup(result).getElements(rule)
                    }
                }
            }
        }
        result?.let {
            return normalizeElementList(it)
        }
        return ArrayList()
    }

    /**
     * Rhino 的 NativeArray 不实现 Kotlin List。若把它作为一个元素继续传递，子规则
     * `$.name` 会收到整组 ArrayList 而非单本对象，正是发现页日志中数组根节点告警的来源。
     */
    private fun normalizeElementList(value: Any): List<Any> = when (value) {
        is NativeArray -> buildList {
            val length = value.length.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            for (index in 0 until length) {
                val item = value.get(index, value)
                if (item !== Scriptable.NOT_FOUND && item !is Undefined && item != null) {
                    addAll(normalizeElementList(item))
                }
            }
        }
        is List<*> -> value.filterNotNull().flatMap(::normalizeElementList)
        is Array<*> -> value.filterNotNull().flatMap(::normalizeElementList)
        is org.jsoup.select.Elements -> value.toList()
        else -> listOf(value)
    }

    // ── 变量存取 ──

    private fun putRule(map: Map<String, String>) {
        for ((key, value) in map) put(key, getString(value))
    }

    /**
     * Map 内容的直接键访问只适用于裸键名规则（`name`、`book_id`）。`$.name`、`{{...}}` 模板等
     * 拿去当键永远取空 —— JS 解出的列表项是 LinkedHashMap，书名 / 书籍链接全空、书目被丢
     * 或链接退回搜索页（#18）。
     */
    private fun isPlainMapKeyRule(ruleList: List<SourceRule>): Boolean {
        val rule = ruleList.singleOrNull() ?: return false
        if (rule.mode != Mode.Default && rule.mode != Mode.Json) return false
        return PLAIN_KEY.matches(rule.rule.trim())
    }

    private fun isJsonPathRule(rule: String): Boolean {
        val trimmed = cleanJsonPathRule(rule)
        return trimmed.startsWith("$.") || trimmed.startsWith("$[")
    }

    private fun cleanJsonPathRule(rule: String): String {
        return rule
            .trimStart('\uFEFF', '\u200B', '\u200C', '\u200D')
            .trim()
            .removePrefix("@Json:")
            .removePrefix("@json:")
            .trim()
    }

    fun put(key: String, value: String): String {
        chapter?.putVariable(key, value)
            ?: ruleData?.putVariable(key, value)
            ?: source?.put(key, value)
        return value
    }

    fun get(key: String): String {
        when (key) {
            "bookName" -> when (val data = ruleData) {
                is Book -> return data.title
                is SearchBook -> return data.name
            }
            "title" -> chapter?.let { return it.title }
        }
        return chapter?.getVariable(key)?.takeIf { it.isNotEmpty() }
            ?: ruleData?.getVariable(key)?.takeIf { it.isNotEmpty() }
            ?: source?.get(key)?.takeIf { it.isNotEmpty() }
            ?: ""
    }

    private fun bindChapterBookUrl() {
        val currentChapter = chapter ?: return
        val bookUrl = when (val data = ruleData) {
            is Book -> data.bookUrl
            is SearchBook -> data.bookUrl
            else -> null
        }
        currentChapter.bindRuleBookUrl(bookUrl)
    }

    /** Context used by the JS HTTP bridge when a rule calls `java.ajax/connect`. */
    internal fun currentChapter(): BookChapter? = chapter

    internal fun currentNextChapterUrl(): String? = nextChapterUrl

    // ── 正则替换 ──

    private fun replaceRegex(result: String, rule: SourceRule): String {
        if (rule.replaceRegex.isEmpty()) return result
        val replaceRegex = rule.replaceRegex
        val replacement = rule.replacement
        val regex = compileRegexCache(replaceRegex)
        if (rule.replaceFirst) {
            if (regex != null) kotlin.runCatching {
                val pattern = regex.toPattern()
                val matcher = pattern.matcher(result)
                return if (matcher.find()) matcher.group(0)!!.replaceFirst(regex, replacement) else ""
            }
            return replacement
        } else {
            if (regex != null) kotlin.runCatching { return result.replace(regex, replacement) }
            return result.replace(replaceRegex, replacement)
        }
    }

    private fun compileRegexCache(regex: String): Regex? {
        return regexCache.getOrPut(regex) {
            try { regex.toRegex() } catch (_: Exception) { null }
        }
    }

    // ── 分离put规则 ──

    private fun splitPutRule(ruleStr: String, putMap: HashMap<String, String>): String {
        var vRuleStr = ruleStr
        val putMatcher = putPattern.matcher(vRuleStr)
        while (putMatcher.find()) {
            vRuleStr = vRuleStr.replace(putMatcher.group(), "")
            try {
                val putJsonStr = putMatcher.group(1)
                val map = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
                    .decodeFromString<Map<String, String>>(putJsonStr)
                putMap.putAll(map)
            } catch (_: Exception) {}
        }
        return vRuleStr
    }

    // ── 规则缓存 ──

    private fun splitSourceRuleCacheString(ruleStr: String?): List<SourceRule> {
        if (ruleStr.isNullOrEmpty()) return emptyList()
        return stringRuleCache.getOrPut(ruleStr) { splitSourceRule(ruleStr) }
    }

    private fun getOrCreateSingleSourceRule(rule: String): List<SourceRule> {
        return stringRuleCache.getOrPut(rule) { listOf(SourceRule(rule)) }
    }

    // ── 分解规则生成规则列表 ──

    fun splitSourceRule(ruleStr: String?, allInOne: Boolean = false): List<SourceRule> {
        if (ruleStr.isNullOrEmpty()) return emptyList()
        val ruleList = ArrayList<SourceRule>()
        var mMode: Mode = Mode.Default
        var start = 0
        if (allInOne && ruleStr.startsWith(":")) {
            mMode = Mode.Regex; isRegex = true; start = 1
        } else if (isRegex) {
            mMode = Mode.Regex
        }

        // 旧实现先用 JS_PATTERN 扫一遍整串、再用 WebJS_PATTERN 从 0 重扫整串，两次
        // matcher 互相不知道对方消费过的区间——当 @webjs: 出现在 <js>...</js> 内部
        // （或 @js: 之后的贪婪尾巴里），WebJS 会把它再切一刀，ruleList 多出一个错位
        // 的 WebJs token；同时尾巴段 `ruleStr.length > start` 用最后一次 webJsMatcher.end()
        // 做基准，可能把第一遍 JS 段之后的明文片段一起吞掉。
        //
        // 改成单次线性扫描：两个 pattern 各跑一次只收集 (start, end, mode, body)，按
        // start 升序统一排序后顺序消费——任何 token.start 落在已消费区间内（被前一个
        // token 吃掉）的直接跳过，保证 [明文, token, 明文, token, ...] 结构互不重叠。
        data class Token(val s: Int, val e: Int, val mode: Mode, val body: String)
        val tokens = ArrayList<Token>()
        val jsMatcher = JS_PATTERN.matcher(ruleStr)
        while (jsMatcher.find()) {
            tokens.add(
                Token(
                    jsMatcher.start(), jsMatcher.end(), Mode.Js,
                    jsMatcher.group(2) ?: jsMatcher.group(1) ?: "",
                )
            )
        }
        val webJsMatcher = WebJS_PATTERN.matcher(ruleStr)
        while (webJsMatcher.find()) {
            tokens.add(
                Token(
                    webJsMatcher.start(), webJsMatcher.end(), Mode.WebJs,
                    webJsMatcher.group(1) ?: "",
                )
            )
        }
        tokens.sortBy { it.s }

        var tmp: String
        for (t in tokens) {
            if (t.s < start) continue // 落在已消费区间，是被前一个 token 包住的伪命中
            if (t.s > start) {
                tmp = ruleStr.substring(start, t.s).trim { it <= ' ' }
                if (tmp.isNotEmpty()) ruleList.add(SourceRule(tmp, mMode))
            }
            ruleList.add(SourceRule(t.body, t.mode))
            start = t.e
        }
        if (ruleStr.length > start) {
            tmp = ruleStr.substring(start).trim { it <= ' ' }
            if (tmp.isNotEmpty()) ruleList.add(SourceRule(tmp, mMode))
        }
        return ruleList
    }

    // ── JS跨域访问 ──

    /**
     * js实现跨域访问，供书源JS中调用
     */
    fun ajax(url: Any): String? {
        val urlStr = if (url is List<*>) {
            url.firstOrNull().toString()
        } else {
            url.toString()
        }
        val analyzeUrl = AnalyzeUrl(
            urlStr,
            source = source,
            ruleData = ruleData,
            chapter = chapter,
            nextChapterUrl = nextChapterUrl,
            coroutineContext = coroutineContext
        )
        return kotlin.runCatching {
            kotlinx.coroutines.runBlocking(coroutineContext) {
                analyzeUrl.getStrResponseAwait().body
            }
        }.getOrElse {
            it.stackTraceToString()
        }
    }

    // ── URL 工具 ──

    companion object {
        /** Map 直接键访问允许的裸键名形态（见 [isPlainMapKeyRule]）。 */
        private val PLAIN_KEY = Regex("[A-Za-z_\\u4e00-\\u9fa5][\\w\\u4e00-\\u9fa5-]*")
        private val putPattern = Pattern.compile("@put:(\\{[^}]+?\\})", Pattern.CASE_INSENSITIVE)
        private val evalPattern = Pattern.compile("@get:\\{[^}]+?\\}|\\{\\{[\\w\\W]*?\\}\\}", Pattern.CASE_INSENSITIVE)
        private val regexPattern = Pattern.compile("\\$\\d{1,2}")
        val JS_PATTERN: Pattern = Pattern.compile("<js>([\\w\\W]*?)</js>|@js:([\\w\\W]*)", Pattern.CASE_INSENSITIVE)
        val WebJS_PATTERN: Pattern = Pattern.compile("@webjs:([\\w\\W]{5,})", Pattern.CASE_INSENSITIVE)

        /** JS 编译缓存 — 相同脚本源码只编译一次，所有 AnalyzeRule 实例共享。 */
        private val scriptCache = ConcurrentHashMap<String, CompiledScript?>()

        /**
         * JS 失败熔断缓存 — key = bookSourceUrl + "::" + scriptHash。
         *
         * 背景：当一个书源对每条搜索结果都执行同一段失败的 JS（典型例子：
         * `regex.exec(html)[1]` 当正则未匹配时整片 NPE），原实现在 evalJS catch
         * 处只 warn 不熔断，单次"凡人"搜索下日志里 worker-13 连续抛同一异常 50+
         * 次（持续 7 秒），把一个协程 worker 钉死、堆冷启动开销。
         *
         * 策略：连续失败到 [JS_FAILURE_THRESHOLD] 次后短路返回 null 不再执行；
         * 超过 [JS_FAILURE_RESET_MS] 后窗口过期、允许重试（书源换网恢复后能自愈）。
         * 任意一次成功立即清掉熔断记录。
         */
        private val jsFailureCache = ConcurrentHashMap<String, JsFailureRecord>()
        private const val JS_FAILURE_THRESHOLD = 5
        private const val JS_FAILURE_RESET_MS = 30_000L

        private data class JsFailureRecord(
            val count: java.util.concurrent.atomic.AtomicInteger,
            @Volatile var lastFailMs: Long,
        )

        fun getAbsoluteURL(baseUrl: URL?, relativePath: String): String {
            if (relativePath.isBlank()) return ""
            normalizeAbsoluteUrl(relativePath)?.let { return it }
            val base = baseUrl ?: return relativePath
            return try { URL(base, relativePath).toString() } catch (_: Exception) { relativePath }
        }

        fun getAbsoluteURL(baseUrl: String?, relativePath: String): String {
            if (relativePath.isBlank()) return ""
            normalizeAbsoluteUrl(relativePath)?.let { return it }
            if (baseUrl.isNullOrBlank()) return relativePath
            return try { URL(URL(baseUrl), relativePath).toString() } catch (_: Exception) { relativePath }
        }

        private fun normalizeAbsoluteUrl(url: String): String? {
            val trimmed = url.trim()
            return when {
                trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
                trimmed.startsWith("//") -> "https:$trimmed"
                trimmed.startsWith("www.", true) -> "https://$trimmed"
                // 裸域名兜底：example.com / sub.example.com / sub.example.com/path
                // 必须排除 s.php / index.html / search.action 这种"看起来像 host
                // 但其实是相对路径文件名"的输入；否则会被当成绝对 URL，URL 解析阶段
                // 把 s.php 当 hostname 抛 UnknownHostException。
                // 判定：最后一个 `.` 后面到 `/` 或串尾的那段，不能是常见文件扩展名。
                trimmed.matches(BARE_DOMAIN_REGEX) && !looksLikeRelativeFile(trimmed) -> "https://$trimmed"
                else -> null
            }
        }

        private val BARE_DOMAIN_REGEX = Regex("^[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(/.*)?$")

        // 常见 web 文件扩展名（小写）。如果裸域名候选的"TLD"段命中这里，说明它
        // 实际上是一段相对路径文件名（如 s.php），不能当绝对 URL 使用。
        private val FILE_EXTENSION_BLACKLIST = setOf(
            "php", "html", "htm", "shtml", "phtml",
            "asp", "aspx", "jsp", "do", "action", "cgi",
            "json", "xml", "css", "js",
            "png", "jpg", "jpeg", "gif", "svg", "webp", "ico",
            "pdf", "txt", "md", "epub", "mobi",
            "zip", "rar", "7z", "tar", "gz",
        )

        private fun looksLikeRelativeFile(s: String): Boolean {
            val firstSegment = s.substringBefore('/')
            val tld = firstSegment.substringAfterLast('.', missingDelimiterValue = "")
            return tld.lowercase() in FILE_EXTENSION_BLACKLIST
        }

        fun AnalyzeRule.setCoroutineContext(context: CoroutineContext): AnalyzeRule {
            coroutineContext = context; return this
        }

        fun AnalyzeRule.setRuleData(ruleData: RuleDataInterface?): AnalyzeRule {
            this.ruleData = ruleData
            bindChapterBookUrl()
            return this
        }

        fun AnalyzeRule.setChapter(chapter: com.morealm.app.domain.entity.BookChapter?): AnalyzeRule {
            this.chapter = chapter
            bindChapterBookUrl()
            return this
        }

        fun AnalyzeRule.setNextChapterUrl(nextChapterUrl: String?): AnalyzeRule {
            this.nextChapterUrl = nextChapterUrl; return this
        }
    }

    // ── 规则类 ──

    inner class SourceRule internal constructor(
        ruleStr: String,
        internal var mode: Mode = Mode.Default
    ) {
        internal var rule: String
        internal var replaceRegex = ""
        internal var replacement = ""
        internal var replaceFirst = false
        internal val putMap = HashMap<String, String>()
        private val ruleParam = ArrayList<String>()
        private val ruleType = ArrayList<Int>()
        private val getRuleType = -2
        private val jsRuleType = -1
        private val defaultRuleType = 0

        init {
            rule = when {
                mode == Mode.Js || mode == Mode.Regex -> ruleStr
                isJsonPathRule(ruleStr) -> { mode = Mode.Json; cleanJsonPathRule(ruleStr) }
                ruleStr.startsWith("@CSS:", true) -> { mode = Mode.Default; ruleStr }
                ruleStr.startsWith("@@") -> { mode = Mode.Default; ruleStr.substring(2) }
                ruleStr.startsWith("@XPath:", true) -> { mode = Mode.XPath; ruleStr.substring(7) }
                ruleStr.startsWith("@Json:", true) -> { mode = Mode.Json; cleanJsonPathRule(ruleStr.substring(6)) }
                isJSON -> { mode = Mode.Json; cleanJsonPathRule(ruleStr) }
                ruleStr.startsWith("/") -> { mode = Mode.XPath; ruleStr }
                else -> ruleStr
            }
            rule = splitPutRule(rule, putMap)
            var start = 0
            var tmp: String
            val evalMatcher = evalPattern.matcher(rule)
            if (evalMatcher.find()) {
                tmp = rule.substring(start, evalMatcher.start())
                if (mode != Mode.Js && mode != Mode.Regex && (evalMatcher.start() == 0 || !tmp.contains("##"))) {
                    mode = Mode.Regex
                }
                do {
                    if (evalMatcher.start() > start) { tmp = rule.substring(start, evalMatcher.start()); splitRegex(tmp) }
                    tmp = evalMatcher.group()
                    when {
                        tmp.startsWith("@get:", true) -> { ruleType.add(getRuleType); ruleParam.add(if (tmp.length > 6) tmp.substring(6, tmp.lastIndex) else "") }
                        tmp.startsWith("{{") -> { ruleType.add(jsRuleType); ruleParam.add(tmp.substring(2, tmp.length - 2)) }
                        else -> splitRegex(tmp)
                    }
                    start = evalMatcher.end()
                } while (evalMatcher.find())
            }
            if (rule.length > start) { tmp = rule.substring(start); splitRegex(tmp) }
        }

        private fun splitRegex(ruleStr: String) {
            var start = 0; var tmp: String
            val ruleStrArray = ruleStr.split("##")
            val regexMatcher = regexPattern.matcher(ruleStrArray[0])
            if (regexMatcher.find()) {
                if (mode != Mode.Js && mode != Mode.Regex) mode = Mode.Regex
                do {
                    if (regexMatcher.start() > start) { tmp = ruleStr.substring(start, regexMatcher.start()); ruleType.add(defaultRuleType); ruleParam.add(tmp) }
                    tmp = regexMatcher.group(); ruleType.add(tmp.substring(1).toInt()); ruleParam.add(tmp)
                    start = regexMatcher.end()
                } while (regexMatcher.find())
            }
            if (ruleStr.length > start) { tmp = ruleStr.substring(start); ruleType.add(defaultRuleType); ruleParam.add(tmp) }
        }

        fun makeUpRule(result: Any?) {
            val infoVal = StringBuilder()
            if (ruleParam.isNotEmpty()) {
                var index = ruleParam.size
                while (index-- > 0) {
                    val regType = ruleType[index]
                    when {
                        regType > defaultRuleType -> {
                            @Suppress("UNCHECKED_CAST")
                            (result as? List<String?>)?.run {
                                if (this.size > regType) this[regType]?.let { infoVal.insert(0, it) }
                            } ?: infoVal.insert(0, ruleParam[index])
                        }
                        regType == jsRuleType -> {
                            if (isRule(ruleParam[index])) {
                                val ruleList = getOrCreateSingleSourceRule(ruleParam[index])
                                getString(ruleList).let { infoVal.insert(0, it) }
                            } else {
                                val jsEval: Any? = evalJS(ruleParam[index], result)
                                when {
                                    jsEval == null -> Unit
                                    jsEval is String -> infoVal.insert(0, jsEval)
                                    jsEval is Double && jsEval % 1.0 == 0.0 -> infoVal.insert(0, String.format(Locale.ROOT, "%.0f", jsEval))
                                    else -> infoVal.insert(0, jsEval.toString())
                                }
                            }
                        }
                        regType == getRuleType -> infoVal.insert(0, get(ruleParam[index]))
                        else -> infoVal.insert(0, ruleParam[index])
                    }
                }
                rule = infoVal.toString()
            }
            val ruleStrS = rule.split("##")
            rule = ruleStrS[0].trim()
            if (ruleStrS.size > 1) replaceRegex = ruleStrS[1]
            if (ruleStrS.size > 2) replacement = ruleStrS[2]
            if (ruleStrS.size > 3) replaceFirst = true
        }

        private fun isRule(ruleStr: String): Boolean {
            return ruleStr.startsWith('@')
                    || ruleStr.startsWith("$.")
                    || ruleStr.startsWith("$[")
                    || ruleStr.startsWith("//")
        }

        fun getParamSize(): Int = ruleParam.size
    }

    enum class Mode {
        XPath, Json, Default, Js, Regex, WebJs
    }
}
