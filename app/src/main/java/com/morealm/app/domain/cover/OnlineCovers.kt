package com.morealm.app.domain.cover

import com.morealm.app.domain.http.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 只在用户提交搜索后请求公开书目，不发送书架、文件路径或书源会话。 */
enum class CoverCatalog(val label: String) {
    APPLE("Apple Books"), OPEN_LIBRARY("Open Library");

    internal fun searchUrl(query: String) = when (this) {
        APPLE -> "https://itunes.apple.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("term", query.trim()).addQueryParameter("media", "ebook")
            .addQueryParameter("entity", "ebook").addQueryParameter("country", "us")
        OPEN_LIBRARY -> "https://openlibrary.org/search.json".toHttpUrl().newBuilder()
            .addQueryParameter("q", query.trim()).addQueryParameter("fields", "title,author_name,cover_i")
    }.addQueryParameter("limit", "18").build()

    internal fun parse(json: String): List<CoverChoice> {
        val rows = JSONObject(json).getJSONArray(if (this == APPLE) "results" else "docs")
        val choices = mutableListOf<CoverChoice>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            when (this) {
                APPLE -> {
                    val url = row.optString("artworkUrl100").toHttpUrlOrNull() ?: continue
                    if (!url.isHttps || !url.host.endsWith(".mzstatic.com")) continue
                    choices += CoverChoice(row.optString("trackName"), row.optString("artistName"),
                        url.toString().replace("/100x100bb.", "/600x600bb."))
                }
                OPEN_LIBRARY -> {
                    val id = row.optLong("cover_i")
                    if (id <= 0) continue
                    choices += CoverChoice(row.optString("title"), row.optJSONArray("author_name")?.optString(0).orEmpty(),
                        "https://covers.openlibrary.org/b/id/$id-L.jpg?default=false")
                }
            }
        }
        return choices.distinctBy { it.url }.take(18)
    }
}

data class CoverChoice(val title: String, val author: String, val url: String)

internal object OnlineCovers {
    private val client by lazy {
        OkHttpClient.Builder().callTimeout(18, TimeUnit.SECONDS).followSslRedirects(false).build()
    }

    suspend fun search(catalog: CoverCatalog, query: String): List<CoverChoice> = withContext(Dispatchers.IO) {
        require(query.isNotBlank())
        val request = Request.Builder().url(catalog.searchUrl(query)).build()
        client.newCall(request).await().use { response ->
            val body = response.body ?: throw IOException()
            if (!response.isSuccessful || body.source().request(2L * 1024 * 1024 + 1)) throw IOException()
            catalog.parse(body.string())
        }
    }

    suspend fun download(choice: CoverChoice, target: File) = withContext(Dispatchers.IO) {
        val url = choice.url.toHttpUrl()
        require(url.isHttps && (url.host == "covers.openlibrary.org" || url.host.endsWith(".mzstatic.com")))
        val request = Request.Builder().url(url).build()
        client.newCall(request).await().use { response ->
            val body = response.body ?: throw IOException()
            if (!response.isSuccessful || body.contentType()?.type != "image") throw IOException()
            val limit = 8L * 1024 * 1024
            if (body.contentLength() > limit) throw IOException()
            target.outputStream().use { output ->
                val input = body.byteStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > limit) throw IOException()
                    output.write(buffer, 0, count)
                }
                if (total == 0L) throw IOException()
            }
        }
    }
}
