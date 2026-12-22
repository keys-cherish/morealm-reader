package com.morealm.app.ui.reader.renderer.scroll

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InfoBarScrimTest {
    @Test
    fun `top scrim fades from edge to transparent without a solid plateau`() {
        val stops = infoBarScrim(Color.Black, fromTop = true)
        assertEquals(0f, stops.first().first, 0f)
        assertEquals(1f, stops.last().first, 0f)
        assertEquals(0f, stops.last().second.alpha, 0f)
        assertTrue(stops.first().second.alpha < 1f)
        stops.toList().zipWithNext().forEach { (a, b) -> assertTrue(b.second.alpha < a.second.alpha) }
    }

    @Test
    fun `bottom scrim mirrors top`() {
        val top = infoBarScrim(Color.Black, fromTop = true)
        val bottom = infoBarScrim(Color.Black, fromTop = false)
        assertEquals(0f, bottom.first().first, 0f)
        assertEquals(0f, bottom.first().second.alpha, 0f)
        assertEquals(top.first().second.alpha, bottom.last().second.alpha, 0f)
        bottom.toList().zipWithNext().forEach { (a, b) -> assertTrue(b.first > a.first) }
    }
}
