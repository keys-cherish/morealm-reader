package com.morealm.app.domain.webbook

import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.SearchBook
import com.morealm.app.domain.http.StrResponse

/** The same operations power reading, diagnostics and source validation. */
internal interface SourceWorkflow {
    suspend fun search(source: BookSource, keyword: String, onResponse: (StrResponse) -> Unit): List<SearchBook>
    suspend fun info(source: BookSource, book: SearchBook, onResponse: (StrResponse) -> Unit): SearchBook
    suspend fun chapters(
        source: BookSource,
        book: SearchBook,
        onResponse: (StrResponse) -> Unit,
    ): List<ChapterResult>
    suspend fun content(
        source: BookSource,
        book: SearchBook,
        chapter: BookChapter,
        onResponse: (StrResponse) -> Unit,
    ): String
}

internal object DefaultSourceWorkflow : SourceWorkflow {
    override suspend fun search(source: BookSource, keyword: String, onResponse: (StrResponse) -> Unit) =
        WebBook.searchBookAwait(source, keyword, onResponse = onResponse)

    override suspend fun info(source: BookSource, book: SearchBook, onResponse: (StrResponse) -> Unit) =
        WebBook.getBookInfoAwait(source, book, onResponse = onResponse)

    override suspend fun chapters(
        source: BookSource,
        book: SearchBook,
        onResponse: (StrResponse) -> Unit,
    ) = WebBook.getChapterListAwait(
        source,
        book.bookUrl,
        book.tocUrl.ifBlank { book.bookUrl },
        book = book,
        onResponse = onResponse,
    )

    override suspend fun content(
        source: BookSource,
        book: SearchBook,
        chapter: BookChapter,
        onResponse: (StrResponse) -> Unit,
    ) = WebBook.getContentAwait(
        source,
        chapter.url,
        chapter.nextUrl,
        book = book,
        chapter = chapter,
        onResponse = onResponse,
    )
}

internal fun List<ChapterResult>.firstReadableChapter(bookUrl: String): BookChapter? {
    val index = indexOfFirst { !it.isVolume && it.url.isNotBlank() }
    if (index < 0) return null
    val chapter = this[index]
    return BookChapter(
        id = "$bookUrl#$index",
        bookId = bookUrl,
        index = index,
        title = chapter.title,
        url = chapter.url,
        nextUrl = drop(index + 1).firstOrNull { !it.isVolume && it.url.isNotBlank() }?.url,
        variable = chapter.variable,
    )
}
