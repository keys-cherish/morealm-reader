package com.morealm.app.domain.image

import android.webkit.MimeTypeMap
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import okio.Buffer

/** Coil fetcher for an image whose bytes are owned by a Legado-style book source. */
class SourceImageFetcher(
    private val data: SourceImageData,
    private val options: Options,
) : Fetcher {

    override suspend fun fetch(): SourceResult {
        val requestHeaders = SourceImageNetwork.headersToMap(options.headers)
        val fetched = SourceImageNetwork.fetch(data, requestHeaders)
        val decoded = SourceImageDecoder.decode(fetched.data, fetched.bytes, kotlin.coroutines.coroutineContext)
        return SourceResult(
            source = ImageSource(Buffer().write(decoded), options.context),
            mimeType = mimeTypeFor(fetched.resolvedUrl),
            dataSource = DataSource.NETWORK,
        )
    }

    private fun mimeTypeFor(url: String): String? {
        val extension = url.substringBefore('?').substringAfterLast('.', "")
        return extension.takeIf { it.isNotBlank() }?.let {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.lowercase())
        }
    }

    class Factory : Fetcher.Factory<SourceImageData> {
        override fun create(
            data: SourceImageData,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher = SourceImageFetcher(data, options)
    }
}
