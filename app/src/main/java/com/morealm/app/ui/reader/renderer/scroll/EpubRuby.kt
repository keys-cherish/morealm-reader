package com.morealm.app.ui.reader.renderer.scroll

import android.graphics.Canvas
import android.graphics.Paint
import com.morealm.epub.render.ScrollLine

/** Readings use the same column positions in paged and continuous modes. */
internal fun drawEpubRuby(canvas: Canvas, line: ScrollLine, top: Float, paint: Paint) {
    if (line.ruby.isEmpty()) return
    val size = paint.textSize
    val scale = paint.textScaleX
    val align = paint.textAlign
    try {
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = size * 0.48f
        val baseline = top - paint.descent()
        for (ruby in line.ruby) {
            val width = ruby.right - ruby.left
            if (width <= 0f) continue
            paint.textScaleX = scale
            val measured = paint.measureText(ruby.reading)
            if (measured > width) paint.textScaleX = scale * width / measured
            canvas.drawText(ruby.reading, (ruby.left + ruby.right) * 0.5f, baseline + ruby.offsetY, paint)
        }
    } finally {
        paint.textSize = size
        paint.textScaleX = scale
        paint.textAlign = align
    }
}
