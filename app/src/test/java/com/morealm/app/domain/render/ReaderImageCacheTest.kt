package com.morealm.app.domain.render

import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class ReaderImageCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun picture(): File = tmp.newFile("image.png").also {
        val image = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888)
        it.outputStream().use { stream -> check(image.compress(Bitmap.CompressFormat.PNG, 100, stream)) }
    }

    @After fun release() {
        ImageCache.clear()
        BgImageManager.clear()
    }

    @Test fun thumbnailDoesNotReplaceTheOriginalOrLargerPage() {
        val path = picture().absolutePath
        val small = checkNotNull(ImageCache.getFile(path, 100))
        assertEquals(100, small.width)
        val large = checkNotNull(ImageCache.get("file://$path", 390))
        assertEquals(400, large.width)
        assertSame(large, ImageCache.getFile(path, 400))
        val original = checkNotNull(ImageCache.get(path))
        assertEquals(800, original.width)
        assertSame(original, ImageCache.getFile(path, 801))
        assertSame(small, ImageCache.get(path, 100))
        assertEquals(800 to 400, ImageCache.getBounds(path))
    }

    @Test fun originalFirstStillAllowsDownsampling() {
        val path = picture().absolutePath
        val original = checkNotNull(ImageCache.get(path))
        assertEquals(800, original.width)
        assertEquals(200, ImageCache.get(path, 190)?.width)
        assertSame(original, ImageCache.get(path))
    }

    @Test fun evictionDoesNotRecycleImagesHeldByTheCurrentFrame() {
        val path = picture().absolutePath
        val current = checkNotNull(ImageCache.get(path, 200))
        ImageCache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        assertFalse(current.isRecycled)
        assertNotSame(current, ImageCache.get(path, 200))
    }

    @Test fun trimmingBackgroundsDropsCacheReferencesButNotVisibleBitmaps() {
        val path = picture().absolutePath
        val context = RuntimeEnvironment.getApplication()
        fun load(width: Int): Bitmap = checkNotNull(BgImageManager.getBgBitmap(context, path, width, 100)).bitmap
        val first = load(200)
        val recent = load(201)
        assertSame(recent, load(201))
        BgImageManager.trimBackgrounds()
        assertFalse(first.isRecycled)
        assertFalse(recent.isRecycled)
        assertNotSame(first, load(200))
        BgImageManager.clear()
        assertFalse(recent.isRecycled)
        assertNotSame(recent, load(201))
    }
}
