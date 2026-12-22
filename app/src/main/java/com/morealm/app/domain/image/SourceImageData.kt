package com.morealm.app.domain.image

import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource

/**
 * The complete source context needed to load one source-owned image.
 *
 * A source URL is deliberately carried as an identity rather than inferred from the image
 * host.  Aggregate sources commonly have a non-HTTP [BookSource.bookSourceUrl], and two
 * sources can point at the same image host while using different headers or decode scripts.
 * [source] is optional so callers can use a source registry after loading a source once; it is
 * still retained when the caller already owns the source object, which avoids a database lookup
 * per image.
 */
class SourceImageData(
    val src: String,
    val sourceIdentity: String,
    val source: BookSource? = null,
    val book: Book? = null,
    val chapter: BookChapter? = null,
    val isCover: Boolean = false,
    /** Optional base URL for a relative image source. */
    val baseUrl: String? = null,
    /** Keep source request headers/cookies but skip cover/content image decode scripts. */
    val applyDecodeRules: Boolean = true,
) {

    init {
        require(src.isNotBlank()) { "source image URL must not be blank" }
        require(sourceIdentity.isNotBlank()) { "source image identity must not be blank" }
        require(src.startsWith("http://", ignoreCase = true) ||
            src.startsWith("https://", ignoreCase = true)) {
            "source image URL must be HTTP(S): $src"
        }
        source?.let {
            require(it.bookSourceUrl == sourceIdentity) {
                "source identity '$sourceIdentity' does not match source '${it.bookSourceUrl}'"
            }
        }
    }

    companion object {
        fun cover(
            src: String,
            source: BookSource,
            book: Book? = null,
            baseUrl: String? = null,
            applyDecodeRules: Boolean = true,
        ) = SourceImageData(
            src = src,
            sourceIdentity = source.bookSourceUrl,
            source = source,
            book = book,
            isCover = true,
            baseUrl = baseUrl,
            applyDecodeRules = applyDecodeRules,
        )

        fun content(
            src: String,
            source: BookSource,
            book: Book? = null,
            chapter: BookChapter? = null,
            baseUrl: String? = null,
            applyDecodeRules: Boolean = true,
        ) = SourceImageData(
            src = src,
            sourceIdentity = source.bookSourceUrl,
            source = source,
            book = book,
            chapter = chapter,
            isCover = false,
            baseUrl = baseUrl,
            applyDecodeRules = applyDecodeRules,
        )
    }

    /** Stable cache key including source identity and image kind. */
    fun cacheKey(): String {
        val resolvedSource = source ?: SourceImageContext.find(sourceIdentity)
        val revision = resolvedSource?.let(SourceImageContext::revision).orEmpty()
        return buildString {
            append("source-image|")
            append(sourceIdentity)
            append('|')
            append(if (isCover) "cover" else "content")
            append('|')
            append(if (applyDecodeRules) "decode" else "raw")
            append('|')
            append(revision)
            append('|')
            append("book=")
            append(book?.id.orEmpty())
            append(':')
            append(book?.title.orEmpty())
            append(':')
            append(book?.bookUrl.orEmpty())
            append(':')
            append(book?.variable?.hashCode() ?: 0)
            append("|chapter=")
            append(chapter?.id.orEmpty())
            append(':')
            append(chapter?.title.orEmpty())
            append(':')
            append(chapter?.url.orEmpty())
            append(':')
            append(chapter?.bookUrl.orEmpty())
            append(':')
            append(chapter?.variable?.hashCode() ?: 0)
            append('|')
            append(src)
        }
    }

    /** Resolve the source without ever guessing it from [src]'s host. */
    fun requireSource(): BookSource {
        return source ?: SourceImageContext.find(sourceIdentity)
            ?: throw SourceImageContext.MissingSourceException(sourceIdentity, src)
    }

    fun withSource(value: BookSource): SourceImageData {
        require(value.bookSourceUrl == sourceIdentity) {
            "source identity '$sourceIdentity' does not match source '${value.bookSourceUrl}'"
        }
        return if (source === value) this else SourceImageData(
            src = src,
            sourceIdentity = sourceIdentity,
            source = value,
            book = book,
            chapter = chapter,
            isCover = isCover,
            baseUrl = baseUrl,
            applyDecodeRules = applyDecodeRules,
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SourceImageData) return false
        return src == other.src &&
            sourceIdentity == other.sourceIdentity &&
            isCover == other.isCover &&
            baseUrl == other.baseUrl &&
            applyDecodeRules == other.applyDecodeRules &&
            book == other.book &&
            chapter == other.chapter
    }

    override fun hashCode(): Int {
        var result = src.hashCode()
        result = 31 * result + sourceIdentity.hashCode()
        result = 31 * result + isCover.hashCode()
        result = 31 * result + baseUrl.hashCode()
        result = 31 * result + applyDecodeRules.hashCode()
        result = 31 * result + (book?.hashCode() ?: 0)
        result = 31 * result + (chapter?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "SourceImageData(source='$sourceIdentity', cover=$isCover, " +
            "decode=$applyDecodeRules, src='$src')"
}
