package com.morealm.app.domain.render.pageanim

import android.app.Application
import android.text.TextPaint
import com.morealm.app.domain.reader.runtime.ArtifactLoader
import com.morealm.app.domain.reader.runtime.ReaderRuntimeAdapter
import com.morealm.app.domain.reader.runtime.ReaderWindowStore
import com.morealm.app.domain.reader.runtime.WindowEntry
import com.morealm.app.domain.render.PaintLayoutMeasurer
import com.morealm.app.ui.reader.renderer.scroll.ScrollCanvasReaderState
import com.morealm.epub.render.ScrollLayoutEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class WindowLoadCoordinatorTest {
    @Test fun adjacentMoveKeepsPreloadButJumpCancelsItBeforeReload() = runBlocking {
        val state = ScrollCanvasReaderState(initialChapterIndex = 10).apply { chapterCount = 40 }
        val store = ReaderWindowStore(ReaderRuntimeAdapter.unitIdForChapter(9))
        val coordinator = WindowLoadCoordinator(store, state, this, "book")
        val paint = PaintLayoutMeasurer(TextPaint().apply { textSize = 16f })
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        coordinator.updateLoader(ArtifactLoader({
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }, ScrollLayoutEngine(400, 600, 0, 0, 0, 0, paint, paint)))
        try {
            coordinator.alignCurrent(10)
            coordinator.requestLoad(11)
            withTimeout(5000) { started.await() }
            val first = store.snapshot.nextEntry as WindowEntry.Loading
            coordinator.alignCurrent(11)
            coordinator.requestLoad(11)
            assertEquals(first, store.snapshot.currentEntry)
            assertFalse(cancelled.isCompleted)
            coordinator.alignCurrent(30)
            withTimeout(5000) { cancelled.await() }
            coordinator.alignCurrent(10)
            coordinator.requestLoad(11)
            assertNotEquals(first.requestId, (store.snapshot.nextEntry as WindowEntry.Loading).requestId)
        } finally {
            coordinator.invalidateAll()
        }
    }
}
