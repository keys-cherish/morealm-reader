package com.morealm.app.domain.image

import coil.map.Mapper
import coil.request.Options

/** Maps only our opaque reader marker URI; ordinary Coil strings keep their default path. */
class SourceImageMarkupMapper : Mapper<String, SourceImageData> {
    override fun map(data: String, options: Options): SourceImageData? =
        if (SourceImageMarkup.isToken(data)) SourceImageMarkup.resolve(data) else null
}
