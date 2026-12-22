package com.morealm.app.domain.image

import com.morealm.app.domain.entity.BookSource
import java.util.LinkedHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Small process-local source registry used by source-aware image requests.
 *
 * Source entities contain rule JSON and should not be loaded from Room for every image in a
 * chapter or shelf. Callers that already loaded a source register it once, then requests carry
 * only the explicit source identity. The bounded LRU also prevents a large source collection from
 * becoming a second unbounded source cache.
 */
object SourceImageContext {
    private const val MAX_SOURCES = 128

    private val sources = object : LinkedHashMap<String, BookSource>(MAX_SOURCES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BookSource>?): Boolean =
            size > MAX_SOURCES
    }

    private val resolverMutex = Mutex()
    @Volatile
    private var resolver: (suspend (String) -> BookSource?)? = null

    /** Configure one source resolver for cold identities; results are retained in the bounded LRU. */
    fun configureResolver(value: (suspend (String) -> BookSource?)?) {
        resolver = value
    }

    @Synchronized
    fun register(source: BookSource): BookSource {
        if (source.bookSourceUrl.isBlank()) return source
        sources[source.bookSourceUrl] = source
        return source
    }

    @Synchronized
    fun registerAll(values: Iterable<BookSource>) {
        values.forEach(::register)
    }

    @Synchronized
    fun find(sourceIdentity: String): BookSource? = sources[sourceIdentity]

    /**
     * Resolve a source at most once while concurrent images for the same identity are starting.
     * The resolver is optional so pure/unit callers can keep passing the source object directly.
     */
    suspend fun resolve(sourceIdentity: String): BookSource? {
        find(sourceIdentity)?.let { return it }
        val load = resolver ?: return null
        return resolverMutex.withLock {
            find(sourceIdentity)?.let { return@withLock it }
            load(sourceIdentity)?.also(::register)
        }
    }

    @Synchronized
    fun remove(sourceIdentity: String) {
        sources.remove(sourceIdentity)
    }

    @Synchronized
    fun clear() {
        sources.clear()
    }

    /**
     * A cheap revision token for cache keys. Include image decode and request-affecting source
     * settings so replacing a source rule cannot reuse an image produced by the old rule.
     */
    fun revision(source: BookSource): String {
        val contentDecode = source.ruleContent?.imageDecode.orEmpty()
        return listOf(
            source.lastUpdateTime.toString(),
            source.header.orEmpty(),
            source.jsLib.orEmpty(),
            source.coverDecodeJs.orEmpty(),
            contentDecode,
            source.enabledCookieJar.toString(),
        ).joinToString("\u0000").hashCode().toString(16)
    }

    class MissingSourceException(sourceIdentity: String, src: String) :
        IllegalStateException(
            "Missing source context for image '$src' (source='$sourceIdentity'); " +
                "register the BookSource or include it in SourceImageData",
        )
}
