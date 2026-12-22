package com.morealm.app.presentation.reader

import android.content.Context
import android.net.Uri
import com.morealm.app.domain.entity.Book
import com.morealm.app.domain.entity.BookChapter
import com.morealm.app.domain.entity.BookFormat
import com.morealm.app.domain.parser.EpubCoreBridge
import com.morealm.epub.compat.ChapterReader
import com.morealm.epub.opf.WritingMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext

private data class DirectionRequest(val preference: String?, val path: String?, val href: String?)

/** Resolve only the current document, never preloaded chapters. Do not persist a book's CSS globally. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun readerDirection(
    context: Context,
    book: Flow<Book?>,
    chapters: Flow<List<BookChapter>>,
    index: Flow<Int>,
    override: Flow<String?>,
): Flow<String> = combine(book, chapters, index, override) { current, items, position, preference ->
    val path = current?.takeIf { it.format == BookFormat.EPUB }?.localPath
    DirectionRequest(preference, path, items.getOrNull(position)?.url?.substringBefore('#'))
}.distinctUntilChanged().mapLatest { request ->
    request.preference?.let { return@mapLatest it }
    if (request.path.isNullOrBlank() || request.href.isNullOrBlank()) return@mapLatest "horizontal"
    val mode = withContext(Dispatchers.IO) {
        EpubCoreBridge.withCoreBook(context, Uri.parse(request.path)) {
            ChapterReader.declaredWritingMode(it, request.href)
        }
    }
    when (mode) {
        WritingMode.VerticalRl -> "vertical_rl"
        WritingMode.VerticalLr -> "vertical_lr"
        else -> "horizontal"
    }
}
