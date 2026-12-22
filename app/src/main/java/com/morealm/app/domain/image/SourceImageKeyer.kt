package com.morealm.app.domain.image

import coil.key.Keyer
import coil.request.Options

/** Keeps images from different explicit sources separate in Coil's memory cache. */
class SourceImageKeyer : Keyer<SourceImageData> {
    override fun key(data: SourceImageData, options: Options): String {
        val requestHeaders = SourceImageNetwork.headersToMap(options.headers)
        val headersKey = requestHeaders.entries
            .sortedBy { it.key.lowercase() }
            .joinToString("&") { "${it.key}=${it.value}" }
        return "${data.cacheKey()}|headers=$headersKey"
    }
}
