package com.morealm.app.domain.image

import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookSource

/**
 * Build a Coil model for a cover/content URL while preserving local URI behaviour.
 * A source identity is required before wrapping an HTTP URL; otherwise the caller keeps the
 * normal Coil String model and no host based source guess is made.
 */
fun sourceImageModel(
    url: String?,
    sourceIdentity: String?,
    source: BookSource? = null,
    book: Book? = null,
    chapter: com.morealm.app.domain.entity.BookChapter? = null,
    isCover: Boolean = true,
    applyDecodeRules: Boolean = true,
): Any? {
    val value = url?.takeIf { it.isNotBlank() } ?: return null
    if (!value.startsWith("http://", ignoreCase = true) &&
        !value.startsWith("https://", ignoreCase = true)
    ) return url
    val identity = sourceIdentity?.takeIf { it.isNotBlank() } ?: return url
    return SourceImageData(
        src = value,
        sourceIdentity = identity,
        source = source,
        book = book,
        chapter = chapter,
        isCover = isCover,
        applyDecodeRules = applyDecodeRules,
    )
}
