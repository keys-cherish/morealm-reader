package com.morealm.app.ui.reader.renderer.scroll

import android.graphics.Canvas
import android.graphics.Paint
import com.morealm.epub.render.ScrollLine

internal fun drawEpubListMarker(canvas: Canvas, line: ScrollLine, baseline: Float, paint: Paint) {
    val left = line.listMarkerLeftPx ?: return
    val marker = line.blockStyle.listMarker ?: return
    canvas.drawText(marker, left, baseline, paint)
}
