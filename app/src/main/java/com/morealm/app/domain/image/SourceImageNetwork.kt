package com.morealm.app.domain.image

import com.morealm.app.domain.analyzeRule.AnalyzeUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import kotlin.coroutines.coroutineContext

data class SourceImageFetchResult(
    val bytes: ByteArray,
    val resolvedUrl: String,
    val data: SourceImageData,
)

/** Shared source-aware HTTP path for Coil and the synchronous reader image cache. */
object SourceImageNetwork {

    suspend fun fetch(
        data: SourceImageData,
        requestHeaders: Map<String, String> = emptyMap(),
    ): SourceImageFetchResult {
        val context = coroutineContext
        val source = data.source ?: SourceImageContext.resolve(data.sourceIdentity)
            ?: throw SourceImageContext.MissingSourceException(data.sourceIdentity, data.src)
        val resolvedData = data.withSource(source)
        val analyzed = AnalyzeUrl(
            mUrl = data.src,
            baseUrl = data.baseUrl ?: data.src,
            source = source,
            ruleData = data.book,
            chapter = data.chapter,
            coroutineContext = context,
        )
        // AnalyzeUrl first resolves the source's static/dynamic headers and cookie policy;
        // request-level Coil headers are explicit overrides rather than a replacement for them.
        analyzed.headerMap.putAll(requestHeaders)
        val bytes = analyzed.getByteArrayAwait()
        if (bytes.isEmpty()) {
            throw IllegalStateException(
                "source image response is empty for source='${source.bookSourceUrl}' " +
                    "src='${data.src}'",
            )
        }
        return SourceImageFetchResult(bytes = bytes, resolvedUrl = analyzed.url, data = resolvedData)
    }

    fun fetchBlocking(
        data: SourceImageData,
        requestHeaders: Map<String, String> = emptyMap(),
    ): SourceImageFetchResult = runBlocking(Dispatchers.IO) {
        fetch(data, requestHeaders)
    }

    fun headersToMap(headers: Headers): Map<String, String> {
        if (headers.size == 0) return emptyMap()
        return buildMap(headers.size) {
            for (index in 0 until headers.size) {
                put(headers.name(index), headers.value(index))
            }
        }
    }
}
