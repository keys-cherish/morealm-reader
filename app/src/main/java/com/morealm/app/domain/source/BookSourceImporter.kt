package com.morealm.app.domain.source

import com.morealm.app.core.log.AppLog
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.rule.BookInfoRule
import com.morealm.app.domain.entity.rule.ContentRule
import com.morealm.app.domain.entity.rule.ExploreRule
import com.morealm.app.domain.entity.rule.ReviewRule
import com.morealm.app.domain.entity.rule.SearchRule
import com.morealm.app.domain.entity.rule.TocRule
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 书源导入器 - 解析 JSON 格式书源并转换为 [BookSource] 实体。
 *
 * 接受的形态（按优先级）：
 *  1. 顶层 `JsonArray`：标准参照实现 / Yuedu 多书源数组。
 *  2. 顶层 `JsonObject` 包含 `bookSourceUrl` 字段：单书源对象。
 *  3. 顶层 `JsonObject` 内含 `sources` / `bookSources` / `data` /
 *     `list` / `items` 等常见包装键，其值为 `JsonArray`：解包后递归。
 *
 * 之前的实现把所有解析异常 `catch (_: Exception)` 吞掉，用户得到「未识别
 * 到有效书源」就再也定位不到原因。现在每一层失败都打 [AppLog] 并把首条
 * 异常通过 [lastImportError] 暴露给 UI，让用户至少能看到「期望 String 但
 * 拿到 Number」一类的具体提示。
 */
object BookSourceImporter {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true  // 把不合法的非空值降级为字段默认值，避免整段崩
    }

    /**
     * 最近一次 [importFromJson] 调用时记录到的首个解析错误的 message。
     * UI 在解析返回空列表时可以读这里给用户友好提示。线程安全性：所有
     * 写入路径都在同一个调用链内串行完成，不需要原子化。
     */
    @Volatile
    var lastImportError: String? = null
        private set

    /** 常见包装键名 — 按出现频率从高到低排。 */
    private val WRAPPER_KEYS = listOf(
        "sources", "bookSources", "bookSource",
        "data", "list", "items", "result", "results",
    )

    /**
     * **2026-05-25** —— preprocess raw JSON：把 string value 内部的未 escape 的
     * `\n / \r / \t` ASCII control char 替换成 `\\n / \\r / \\t` JSON-legal escape。
     *
     * 状态机扫一遍 raw 字符：
     *  - 不在 `"..."` 内：所有字符（含 `\n / \r / \t`）原样保留（JSON 允许 key/value 间 \n）
     *  - 在 `"..."` 内：遇 `\` 跳过下个字符（escape sequence）；遇 `\n / \r / \t` 替换成 escape；
     *    遇 `"` 离开 string mode
     *
     * 不破坏现有合法 JSON：已 escape 的 `\\n`（ASCII `\` + `n`，2 字符）会被当 escape sequence
     * skip 不动；raw `\n`（ASCII 0x0A，1 字符）才被转。
     */
    private fun preprocessRawJsonStrings(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        var inString = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (!inString) {
                if (c == '"') inString = true
                sb.append(c)
            } else {
                when (c) {
                    '\\' -> {
                        // escape sequence — 原样保留含下个 char
                        sb.append(c)
                        if (i + 1 < raw.length) {
                            sb.append(raw[++i])
                        }
                    }
                    '"' -> {
                        inString = false
                        sb.append(c)
                    }
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> sb.append(c)
                }
            }
            i++
        }
        return sb.toString()
    }

    fun importFromJson(jsonString: String): List<BookSource> {
        lastImportError = null
        val raw = jsonString.trim().removePrefix("\uFEFF")  // 去掉 BOM
        if (raw.isEmpty()) {
            lastImportError = "输入为空"
            return emptyList()
        }

        // MoRealm 仅支持参照实现 / yuedu 风格 JSON 书源。整文件 JS 书源
        // （脚本模块 的 export default { meta, search(ctx)... } lifecycle 模型，
        // 或参照实现全 JS 书源）都不是规则模型，运行时全靠 JS runtime —— 移植成本远超收益。
        // 检测到 .js 内容直接报错，让用户找 JSON 格式的等价书源。
        if (isJsSource(raw)) {
            val msg = "暂不支持独立 JS 脚本书源，请导入规则式 JSON 书源文件（.json）。"
            AppLog.warn("SourceImport", msg)
            lastImportError = msg
            return emptyList()
        }

        // 先用低层 JsonElement 解析，方便分辨数组 / 对象 / 包装。
        // **2026-05-25 fix**：preprocess raw 把 string value 内部的 raw \n / \r / \t escape 成
        // \\n / \\r / \\t —— JSON spec 规定 string 内 control char 必须 escape；很多参照实现
        // 书源 JSON 文件原样写了多行 selector / JS / exploreUrl 含 raw \n，标准 JSON parser
        // (即使 isLenient=true) 也会 fail。状态机只在 `"..."` string 内部 escape，不动
        // key/value 间空白换行（JSON 允许）。
        val preprocessed = preprocessRawJsonStrings(raw)
        val element = try {
            json.parseToJsonElement(preprocessed)
        } catch (e: Exception) {
            val msg = "JSON 语法错误: ${e.message}"
            AppLog.warn("SourceImport", msg)
            lastImportError = msg
            return emptyList()
        }

        // 同一文件里重复的 bookSourceUrl 以最后一条为准（与入库 REPLACE 语义一致），
        // 避免下游以 url 作 key 的列表出现重复项（#13 导入闪退）
        return decodeElement(element).asReversed().distinctBy { it.bookSourceUrl }.asReversed()
    }

    /**
     * 判断输入是否为 JS 书源文件。
     * JS 书源特征：不以 `[` 或 `{` 开头（排除 JSON），
     * 包含 JS 关键字如 var/let/const/function/import/export 声明。
     */
    private fun isJsSource(raw: String): Boolean {
        val firstChar = raw.firstOrNull() ?: return false
        if (firstChar == '[' || firstChar == '{') return false
        // 常见 JS 书源开头模式（含 ES Module 语法）
        val jsPatterns = arrayOf(
            "var ", "let ", "const ", "function ", "//", "/*", "import ", "export ",
        )
        val firstLine = raw.lineSequence().firstOrNull { it.isNotBlank() } ?: return false
        return jsPatterns.any { firstLine.trimStart().startsWith(it) }
    }


    /**
     * 递归处理 [JsonElement]：
     *  - JsonArray：尝试整体解码为 `List<ImportBookSource>`，失败时逐项
     *    解码，跳过坏对象但保留好对象。
     *  - JsonObject：含 `bookSourceUrl` 当作单书源；否则在常见包装键里
     *    查 `JsonArray` 解包。
     */
    private fun decodeElement(element: JsonElement): List<BookSource> {
        return when (element) {
            is JsonArray -> decodeArray(element)
            is JsonObject -> decodeObject(element)
            else -> {
                lastImportError = "顶层既不是数组也不是对象，无法识别"
                AppLog.warn("SourceImport", lastImportError!!)
                emptyList()
            }
        }
    }

    private fun decodeArray(arr: JsonArray): List<BookSource> {
        // 优先整体解码，得到精确错误信息。
        try {
            return json.decodeFromJsonElement(
                kotlinx.serialization.builtins.ListSerializer(ImportBookSource.serializer()),
                arr,
            ).map { it.toBookSource() }
        } catch (e: Exception) {
            // 整体失败时退化到逐项解析，跳过坏的，保留好的。
            AppLog.warn("SourceImport", "数组整体解码失败，回退逐项: ${e.message}")
            if (lastImportError == null) lastImportError = "部分书源格式异常: ${e.message}"
        }
        val out = mutableListOf<BookSource>()
        var skipped = 0
        for ((idx, item) in arr.withIndex()) {
            try {
                val src = json.decodeFromJsonElement(ImportBookSource.serializer(), item)
                out.add(src.toBookSource())
            } catch (e: Exception) {
                skipped++
                AppLog.debug("SourceImport", "跳过第 $idx 项: ${e.message}")
            }
        }
        if (skipped > 0) {
            AppLog.info("SourceImport", "导入 ${out.size} 个，跳过 $skipped 个格式不合规")
        }
        return out
    }

    private fun decodeObject(obj: JsonObject): List<BookSource> {
        // 单书源：必须至少有 bookSourceUrl 才认。
        if ("bookSourceUrl" in obj) {
            return try {
                listOf(
                    json.decodeFromJsonElement(ImportBookSource.serializer(), obj).toBookSource(),
                )
            } catch (e: Exception) {
                val msg = "单书源对象解析失败: ${e.message}"
                AppLog.warn("SourceImport", msg)
                lastImportError = msg
                emptyList()
            }
        }
        // ── 第三方书源服务错误 envelope ──────────────────────────────────
        // shuyuan-api.yiove.com 等导入分享服务在 backend 故障时仍返回 HTTP 200，
        // body = `{"code":500, "message":"...", "data":null}`。如果不识别会一路
        // 走到下面 WRAPPER_KEYS 循环，碰到 `"data": null` 递归到 decodeElement，
        // JsonNull 既不是 Array 也不是 Object 导致报「顶层既不是数组也不是对象」——
        // 用户根本想不到错误来自上游服务器。这里早识别一下。
        //
        // 判定条件：有 code 字段且值是非 0/200 的整数 → 视作错误 envelope，
        // 把 message 字段透到 UI。参照实现自家书源对象不会有 code 字段，所以不会误判。
        val codeNum = (obj["code"] as? JsonPrimitive)?.intOrNull
        if (codeNum != null && codeNum != 0 && codeNum != 200) {
            val message = (obj["message"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["msg"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["error"] as? JsonPrimitive)?.contentOrNull
            val msg = "上游服务器错误 (code=$codeNum)" +
                if (!message.isNullOrBlank()) "：$message" else ""
            AppLog.warn("SourceImport", msg)
            lastImportError = msg
            return emptyList()
        }
        // 包装：在常见 key 里找数组 / 对象。JsonNull 跳过——常见服务在 "data" / "list"
        // 字段放 null 表示无数据，不应递归到 else 分支报"顶层既不是数组也不是对象"。
        for (key in WRAPPER_KEYS) {
            val nested = obj[key] ?: continue
            if (nested is JsonNull) {
                AppLog.info("SourceImport", "包装键 \"$key\" 值为 null，跳过")
                continue
            }
            AppLog.info("SourceImport", "检测到包装键 \"$key\"，解包")
            return decodeElement(nested)
        }
        val msg = "对象既无 bookSourceUrl，也未找到 ${WRAPPER_KEYS.joinToString("/")} 等包装键"
        AppLog.warn("SourceImport", msg)
        lastImportError = msg
        return emptyList()
    }
}

/**
 * 导入用的中间数据结构，兼容主流书源JSON格式
 */
@Serializable
data class ImportBookSource(
    val bookSourceUrl: String = "",
    val bookSourceName: String = "",
    val bookSourceGroup: String? = null,
    val bookSourceType: Int = 0,
    val bookSourceComment: String? = null,
    val bookUrlPattern: String? = null,
    val loginUrl: String? = null,
    val loginCheckJs: String? = null,
    val loginUi: String? = null,
    val header: String? = null,
    val enabledCookieJar: Boolean? = null,
    val concurrentRate: String? = null,
    val coverDecodeJs: String? = null,
    val variableComment: String? = null,
    val jsLib: String? = null,
    val searchUrl: String? = null,
    val exploreUrl: String? = null,
    val ruleSearch: ImportSearchRule? = null,
    val ruleExplore: ImportExploreRule? = null,
    val ruleBookInfo: ImportBookInfoRule? = null,
    val ruleToc: ImportTocRule? = null,
    val ruleContent: ImportContentRule? = null,
    val ruleReview: ReviewRule? = null,
    val enabled: Boolean = true,
    val enabledExplore: Boolean = true,
    val customOrder: Int = 0,
    val lastUpdateTime: Long = 0,
    val respondTime: Long = 180000L,
    val weight: Int = 0,
) {
    fun toBookSource(): BookSource = BookSource(
        bookSourceUrl = bookSourceUrl,
        bookSourceName = bookSourceName,
        bookSourceGroup = bookSourceGroup,
        bookSourceType = bookSourceType,
        bookUrlPattern = bookUrlPattern,
        customOrder = customOrder,
        enabled = enabled,
        enabledExplore = enabledExplore,
        enabledCookieJar = enabledCookieJar,
        concurrentRate = concurrentRate,
        header = header,
        loginUrl = loginUrl,
        loginUi = loginUi,
        loginCheckJs = loginCheckJs,
        coverDecodeJs = coverDecodeJs,
        bookSourceComment = bookSourceComment,
        variableComment = variableComment,
        jsLib = jsLib,
        lastUpdateTime = lastUpdateTime,
        respondTime = respondTime,
        weight = weight,
        exploreUrl = exploreUrl,
        searchUrl = searchUrl,
        ruleSearch = ruleSearch?.toSearchRule(),
        ruleExplore = ruleExplore?.toExploreRule(),
        ruleBookInfo = ruleBookInfo?.toBookInfoRule(),
        ruleToc = ruleToc?.toTocRule(),
        ruleContent = ruleContent?.toContentRule(),
        ruleReview = ruleReview,
    )
}

@Serializable
data class ImportSearchRule(
    val checkKeyWord: String? = null,
    val bookList: String? = null,
    val name: String? = null,
    val author: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val updateTime: String? = null,
    val bookUrl: String? = null,
    val coverUrl: String? = null,
    val wordCount: String? = null,
) {
    fun toSearchRule() = SearchRule(checkKeyWord, bookList, name, author, intro, kind, lastChapter, updateTime, bookUrl, coverUrl, wordCount)
}

@Serializable
data class ImportExploreRule(
    val bookList: String? = null,
    val name: String? = null,
    val author: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val updateTime: String? = null,
    val bookUrl: String? = null,
    val coverUrl: String? = null,
    val wordCount: String? = null,
) {
    fun toExploreRule() = ExploreRule(bookList, name, author, intro, kind, lastChapter, updateTime, bookUrl, coverUrl, wordCount)
}

@Serializable
data class ImportBookInfoRule(
    val init: String? = null,
    val name: String? = null,
    val author: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val updateTime: String? = null,
    val coverUrl: String? = null,
    val tocUrl: String? = null,
    val wordCount: String? = null,
    val canReName: String? = null,
    val downloadUrls: String? = null,
) {
    fun toBookInfoRule() = BookInfoRule(init, name, author, intro, kind, lastChapter, updateTime, coverUrl, tocUrl, wordCount, canReName, downloadUrls)
}

@Serializable
data class ImportTocRule(
    val preUpdateJs: String? = null,
    val chapterList: String? = null,
    val chapterName: String? = null,
    val chapterUrl: String? = null,
    val formatJs: String? = null,
    val isVolume: String? = null,
    val isVip: String? = null,
    val isPay: String? = null,
    val updateTime: String? = null,
    val nextTocUrl: String? = null,
) {
    fun toTocRule() = TocRule(preUpdateJs, chapterList, chapterName, chapterUrl, formatJs, isVolume, isVip, isPay, updateTime, nextTocUrl)
}

@Serializable
data class ImportContentRule(
    val content: String? = null,
    val title: String? = null,
    val nextContentUrl: String? = null,
    val webJs: String? = null,
    val sourceRegex: String? = null,
    val replaceRegex: String? = null,
    val imageStyle: String? = null,
    val imageDecode: String? = null,
    val payAction: String? = null,
    val subContent: String? = null,
    val callBackJs: String? = null,
) {
    fun toContentRule() = ContentRule(
        content = content, title = title, nextContentUrl = nextContentUrl,
        webJs = webJs, sourceRegex = sourceRegex, replaceRegex = replaceRegex,
        imageStyle = imageStyle, imageDecode = imageDecode, payAction = payAction,
        subContent = subContent, callBackJs = callBackJs,
    )
}
