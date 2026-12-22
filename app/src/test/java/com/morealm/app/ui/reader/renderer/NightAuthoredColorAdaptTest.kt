package com.morealm.app.ui.reader.renderer

import androidx.core.graphics.ColorUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NightAuthoredColorAdaptTest {
    private val nightBackground = 0xFF171817.toInt()

    @Test
    fun `day background keeps authored colors byte identical`() {
        val authored = 0xFFE4006F.toInt()
        for (role in AuthoredColorRole.entries) {
            assertEquals(authored, adaptAuthoredColorForReaderBg(authored, 0xFFFFFFFF.toInt(), role))
        }
    }

    @Test
    fun `authored black foreground becomes readable on night background`() {
        val adapted = adaptAuthoredForegroundForReaderBg(0xFF000000.toInt(), nightBackground)
        assertTrue(ColorUtils.calculateContrast(adapted, nightBackground) >= 4.5)
    }

    @Test
    fun `nested neutral cell backgrounds stay distinct from their row at night`() {
        val grays = listOf(0xFF676767, 0xFF8A8A8A, 0xFFB2B2B2, 0xFFD4D4D4).map { it.toInt() }
        val surfaces = grays.map { adaptDecorationBgForReaderBg(it, nightBackground) }
        assertTrue(surfaces.zipWithNext().all { (a, b) -> ColorUtils.calculateContrast(a, b) >= 1.2 })
        assertTrue(ColorUtils.calculateContrast(surfaces.first(), surfaces.last()) >= 2.0)
        for ((gray, surface) in grays.zip(surfaces)) {
            val text = adaptAuthoredForegroundForReaderBg(0xFFFFFFFF.toInt(), nightBackground, gray)
            assertTrue(ColorUtils.calculateContrast(text, surface) >= 4.5)
            assertEquals(gray, adaptDecorationBgForReaderBg(gray, 0xFFF1EDE0.toInt()))
        }
        assertEquals(0x78, adaptDecorationBgForReaderBg(0x788A8A8A, nightBackground) ushr 24)
    }

    @Test
    fun `bright authored accents become restrained without losing hue role`() {
        for (authored in listOf(0xFF01AAEB.toInt(), 0xFFE4006F.toInt())) {
            val before = FloatArray(3).also { ColorUtils.colorToHSL(authored, it) }
            val adapted = adaptAuthoredColorForReaderBg(
                authored,
                nightBackground,
                AuthoredColorRole.BACKGROUND,
            )
            val after = FloatArray(3).also { ColorUtils.colorToHSL(adapted, it) }
            assertTrue(after[1] < before[1] * 0.5f)
            assertTrue(after[2] in 0.38f..0.5f)
        }
    }

    @Test
    fun `foreground inside adapted colored pill chooses the higher contrast polarity`() {
        val surface = 0xFF01AAEB.toInt()
        val adaptedSurface = adaptDecorationBgForReaderBg(surface, nightBackground)
        val adaptedText = adaptAuthoredForegroundForReaderBg(
            0xFFFFFFFF.toInt(),
            nightBackground,
            surface,
        )
        val lightCandidate = 0xFFC8C7C0.toInt()
        assertTrue(
            ColorUtils.calculateContrast(adaptedText, adaptedSurface) >=
                ColorUtils.calculateContrast(lightCandidate, adaptedSurface),
        )
    }
}
