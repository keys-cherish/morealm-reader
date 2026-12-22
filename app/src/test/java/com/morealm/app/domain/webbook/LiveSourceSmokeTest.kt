package com.morealm.app.domain.webbook

import android.app.Application
import com.morealm.app.core.log.AppLog
import com.morealm.app.core.log.LogLevel
import com.morealm.app.core.log.LogRecord
import com.morealm.app.core.log.LogSink
import com.morealm.app.domain.db.CookieDao
import com.morealm.app.domain.entity.Cookie
import com.morealm.app.domain.http.CookieStore
import com.morealm.app.domain.source.BookSourceImporter
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * 联网书源冒烟：搜索 → 详情 → 目录 → 正文逐步跑真实书源，报告每步结果 / 异常 / 规则告警。
 *
 * 默认跳过（不进常规单测）。手动运行：
 * `MOREALM_LIVE_SOURCES=<json 文件> [MOREALM_LIVE_KEY=<关键词>] [MOREALM_LIVE_LIMIT=<n>] gradlew :app:testDebugUnitTest --tests "*LiveSourceSmokeTest*" --rerun`
 * 报告写到 app/build/live-source-report.txt。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class LiveSourceSmokeTest {

    @Test
    fun `run live sources`() = runBlocking {
        val path = System.getenv("MOREALM_LIVE_SOURCES").orEmpty()
        assumeTrue("未设置 MOREALM_LIVE_SOURCES，跳过联网冒烟", path.isNotBlank())
        CookieStore.init(MemoryCookieDao())
        com.morealm.app.domain.http.CacheManager.init(MemoryCacheDao())
        val warnings = Collections.synchronizedList(ArrayList<String>())
        AppLog.addSink(object : LogSink {
            override val name = "live-smoke"
            override var minLevel = LogLevel.WARN
            override fun write(record: LogRecord) {
                warnings += "${record.tag}: ${record.message.take(200)}"
            }
        })
        val key = System.getenv("MOREALM_LIVE_KEY")?.takeIf { it.isNotBlank() }
        val limit = System.getenv("MOREALM_LIVE_LIMIT")?.toIntOrNull() ?: Int.MAX_VALUE
        val sources = BookSourceImporter.importFromJson(File(path).readText())
            .filter { it.bookSourceType == 0 && !it.searchUrl.isNullOrBlank() }
            .take(limit)
        val report = StringBuilder("sources=${sources.size}\n")
        var ok = 0
        for (source in sources) {
            val word = key ?: source.ruleSearch?.checkKeyWord?.takeIf { it.isNotBlank() } ?: "我的"
            var stage = "search"
            var lastBody = ""
            warnings.clear()
            try {
                withTimeout(45_000) {
                    val books = WebBook.searchBookAwait(source, word) {
                        lastBody = "${it.url} -> ${it.body.orEmpty().take(200)}"
                    }
                    check(books.isNotEmpty()) { "搜索无结果" }
                    stage = "info"
                    val book = WebBook.getBookInfoAwait(source, books.first())
                    stage = "toc"
                    val toc = WebBook.getChapterListAwait(source, book.bookUrl, book.tocUrl.ifBlank { book.bookUrl }, book) {
                        lastBody = "${it.url} -> ${it.body.orEmpty().take(200)}"
                    }
                    check(toc.isNotEmpty()) { "目录为空" }
                    stage = "content"
                    val chapter = toc.first { !it.isVolume }
                    val content = WebBook.getContentAwait(source, chapter.url, toc.getOrNull(1)?.url, book)
                    check(content.isNotBlank()) { "正文为空" }
                    ok++
                    report.append("OK   ${source.bookSourceName} | ${books.size} 结果 | 目录 ${toc.size} | 正文 ${content.length} 字\n")
                }
            } catch (e: Throwable) {
                val msg = (e.message ?: e.javaClass.simpleName).oneLine().take(240)
                report.append("FAIL ${source.bookSourceName} @$stage | ${e.javaClass.simpleName}: $msg\n")
                warnings.toList().take(4).forEach { report.append("     warn: ${it.oneLine()}\n") }
                if (lastBody.isNotEmpty()) report.append("     resp: ${lastBody.oneLine()}\n")
            }
        }
        report.append("passed=$ok/${sources.size}\n")
        File("build/live-source-report.txt").writeText(report.toString())
        println(report)
    }

    private fun String.oneLine() = replace(Regex("\\s+"), " ")

    private class MemoryCacheDao : com.morealm.app.domain.db.CacheDao {
        private val values = ConcurrentHashMap<String, com.morealm.app.domain.entity.Cache>()
        override suspend fun insert(cache: com.morealm.app.domain.entity.Cache) { values[cache.key] = cache }
        override suspend fun get(key: String) = values[key]
        override suspend fun delete(key: String) { values.remove(key) }
        override suspend fun deleteByPrefix(prefix: String) { values.keys.removeIf { it.startsWith(prefix) } }
        override suspend fun deleteAll() { values.clear() }
        override suspend fun getAllChapterContentKeys() = values.keys.filter { it.startsWith("chapter_content_") }
    }

    private class MemoryCookieDao : CookieDao {
        private val values = ConcurrentHashMap<String, Cookie>()
        override suspend fun insert(cookie: Cookie) { values[cookie.url] = cookie }
        override suspend fun get(url: String): Cookie? = values[url]
        override suspend fun delete(url: String) { values.remove(url) }
        override suspend fun deleteAll() { values.clear() }
    }
}
