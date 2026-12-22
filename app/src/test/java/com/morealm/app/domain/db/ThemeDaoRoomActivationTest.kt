package com.morealm.app.domain.db

import android.app.Application
import androidx.room.Room
import com.morealm.app.domain.entity.BuiltinThemes
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Verifies that the production Room DAO keeps active-row changes atomic. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class ThemeDaoRoomActivationTest {

    @Test
    fun `room activation exposes one committed active row without null`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val dao = db.themeDao()
            dao.insert(BuiltinThemes.paper.copy(isActive = true))
            dao.insert(BuiltinThemes.moRealm.copy(isActive = false))

            val emissions = mutableListOf<com.morealm.app.domain.entity.ThemeEntity?>()
            val collector = launch {
                dao.getActiveTheme().take(2).toList(emissions)
            }
            yield()
            dao.activateExclusive(BuiltinThemes.moRealm.id)
            collector.join()

            assertEquals(BuiltinThemes.moRealm.id, dao.getActiveThemeSync()?.id)
            assertEquals(1, dao.countActiveThemes())
            assertTrue(emissions.isNotEmpty())
            assertTrue(emissions.all { it != null })
            assertEquals(BuiltinThemes.moRealm.id, emissions.last()?.id)
        } finally {
            db.close()
        }
    }

    @Test
    fun `room bundled upsert and delete fallback remain exclusive`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val dao = db.themeDao()
            val custom = BuiltinThemes.moRealm.copy(
                id = "room-custom",
                name = "Room custom",
                isBuiltin = false,
                isActive = false,
            )
            dao.upsertAndActivate(
                listOf(BuiltinThemes.paper, BuiltinThemes.moRealm, custom),
                custom.id,
            )
            assertEquals(custom.id, dao.getActiveThemeSync()?.id)
            assertEquals(1, dao.countActiveThemes())

            dao.deleteCustomAndActivateFallback(custom.id, BuiltinThemes.moRealm.id)

            assertEquals(BuiltinThemes.moRealm.id, dao.getActiveThemeSync()?.id)
            assertEquals(1, dao.countActiveThemes())
            assertFalse(dao.getById(custom.id) != null)
        } finally {
            db.close()
        }
    }
}
