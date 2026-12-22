package com.morealm.app.presentation.theme

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelStore
import com.morealm.app.domain.db.ThemeDao
import com.morealm.app.domain.entity.BuiltinThemes
import com.morealm.app.domain.entity.ThemeEntity
import com.morealm.app.domain.preference.AppPreferences
import com.morealm.app.domain.repository.ThemeRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * End-to-end theme synchronization tests with a real AppPreferences and a
 * small in-memory DAO.  The repository and ViewModel are production classes;
 * only SQLite is replaced so these tests remain fast and deterministic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28], qualifiers = "night")
class ThemeViewModelSynchronizationTest {

    @After
    fun tearDownMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun `startup repairs stored theme with same polarity as the OS`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = resetThemePreferences()
        val prefs = AppPreferences(context)
        prefs.setFollowSystemTheme(true)
        prefs.setAutoDayThemeId("")
        prefs.setAutoNightThemeId("")

        // The provisional initialTheme is also dark when the OS is dark. The
        // persisted row is cyber, however, so comparison by polarity would
        // incorrectly skip this repair.
        val dao = FakeThemeDao(listOf(BuiltinThemes.cyber.copy(isActive = true)))
        val viewModel = ThemeViewModel(ThemeRepository(dao, prefs, context), prefs, context)

        viewModel.applySystemDarkModeIfFollowing(systemIsDark = true)
        awaitTheme(viewModel, BuiltinThemes.moRealm.id)

        assertEquals(BuiltinThemes.moRealm.id, dao.getActiveThemeSync()?.id)
        viewModel.dispose()
    }

    @Test
    fun `changing a same-polarity night default activates the new theme`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = resetThemePreferences()
        val prefs = AppPreferences(context)
        prefs.setFollowSystemTheme(true)

        val first = customTheme("first-night")
        val second = customTheme("second-night")
        prefs.setAutoNightThemeId(first.id)
        prefs.setAutoDayThemeId("")
        val dao = FakeThemeDao(listOf(BuiltinThemes.moRealm.copy(isActive = true), first, second))
        val viewModel = ThemeViewModel(ThemeRepository(dao, prefs, context), prefs, context)

        viewModel.applySystemDarkModeIfFollowing(systemIsDark = true)
        awaitTheme(viewModel, first.id)
        assertEquals(first.id, dao.getActiveThemeSync()?.id)

        viewModel.setAutoNightThemeId(second.id)
        awaitTheme(viewModel, second.id)

        assertEquals(second.id, dao.getActiveThemeSync()?.id)
        viewModel.dispose()
    }

    @Test
    fun `enabling follow applies the current OS mode even without an OS change`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = resetThemePreferences()
        val prefs = AppPreferences(context)
        prefs.setFollowSystemTheme(false)
        prefs.setAutoDayThemeId("")
        prefs.setAutoNightThemeId("")
        val dao = FakeThemeDao(listOf(BuiltinThemes.paper.copy(isActive = true)))
        val viewModel = ThemeViewModel(ThemeRepository(dao, prefs, context), prefs, context)

        viewModel.setFollowSystemTheme(enabled = true, systemIsDark = true)
        awaitTheme(viewModel, BuiltinThemes.moRealm.id)

        assertEquals(BuiltinThemes.moRealm.id, dao.getActiveThemeSync()?.id)
        viewModel.dispose()
    }

    @Test
    fun `manual choice wins over queued automatic mode changes`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = resetThemePreferences()
        val prefs = AppPreferences(context)
        prefs.setFollowSystemTheme(true)
        prefs.setAutoDayThemeId("")
        prefs.setAutoNightThemeId("")
        val dao = FakeThemeDao(
            listOf(
                BuiltinThemes.paper.copy(isActive = true),
                BuiltinThemes.cyber.copy(isActive = false),
            ),
        )
        val viewModel = ThemeViewModel(ThemeRepository(dao, prefs, context), prefs, context)

        viewModel.applySystemDarkModeIfFollowing(systemIsDark = true)
        viewModel.switchTheme(BuiltinThemes.cyber.id)
        awaitTheme(viewModel, BuiltinThemes.cyber.id)

        assertEquals(BuiltinThemes.cyber.id, dao.getActiveThemeSync()?.id)
        awaitFollow(prefs, expected = false)
        assertFalse(prefs.getFollowSystemThemeSync())

        viewModel.applySystemDarkModeIfFollowing(systemIsDark = false)
        viewModel.applySystemDarkModeIfFollowing(systemIsDark = true)
        awaitTheme(viewModel, BuiltinThemes.cyber.id)
        assertEquals(BuiltinThemes.cyber.id, dao.getActiveThemeSync()?.id)
        viewModel.dispose()
    }

    @Test
    fun `successful custom theme save is a manual choice and disables follow`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = resetThemePreferences()
        val prefs = AppPreferences(context)
        prefs.setFollowSystemTheme(true)
        val custom = customTheme("editor-night")
        val dao = FakeThemeDao(listOf(BuiltinThemes.moRealm.copy(isActive = true)))
        val viewModel = ThemeViewModel(ThemeRepository(dao, prefs, context), prefs, context)

        viewModel.importCustomTheme(custom)
        awaitTheme(viewModel, custom.id)
        awaitFollow(prefs, expected = false)

        assertEquals(custom.id, dao.getActiveThemeSync()?.id)
        assertFalse(prefs.getFollowSystemThemeSync())
        viewModel.dispose()
    }

    @Test
    fun `failed custom theme save leaves follow preference unchanged`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = resetThemePreferences()
        val prefs = AppPreferences(context)
        prefs.setFollowSystemTheme(true)
        val custom = customTheme("broken-night")
        val dao = FakeThemeDao(
            listOf(BuiltinThemes.moRealm.copy(isActive = true)),
        )
        val viewModel = ThemeViewModel(ThemeRepository(dao, prefs, context), prefs, context)
        advanceUntilIdle()
        dao.failUpserts()

        viewModel.importCustomTheme(custom)
        awaitTheme(viewModel, BuiltinThemes.moRealm.id)

        assertEquals(BuiltinThemes.moRealm.id, dao.getActiveThemeSync()?.id)
        assertTrue(prefs.getFollowSystemThemeSync())
        viewModel.dispose()
    }

    @Test
    fun `failed legacy import leaves follow preference enabled`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = resetThemePreferences()
        val prefs = AppPreferences(context)
        prefs.setFollowSystemTheme(true)
        val dao = FakeThemeDao(listOf(BuiltinThemes.moRealm.copy(isActive = true)))
        val viewModel = ThemeViewModel(ThemeRepository(dao, prefs, context), prefs, context)
        val message = async { viewModel.importMessage.first() }
        runCurrent()

        viewModel.importLegacyTheme("{ definitely-not-json")
        val result = message.await()

        assertTrue(result.startsWith("主题导入失败"))
        assertTrue(prefs.getFollowSystemThemeSync())
        viewModel.dispose()
    }

    private fun ThemeViewModel.dispose() {
        ViewModelStore().also { it.put("theme", this) }.clear()
    }

    private fun customTheme(id: String): ThemeEntity =
        BuiltinThemes.moRealm.copy(
            id = id,
            name = id,
            isBuiltin = false,
            isActive = false,
        )

    private fun resetThemePreferences(): Context {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("morealm_theme", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        return context
    }

    /**
     * `advanceUntilIdle` only drains the test scheduler. Repository startup
     * also mirrors the active row through real DataStore IO, so wait for the
     * production StateFlow value while giving that IO thread a real timeslice.
     */
    private suspend fun TestScope.awaitTheme(
        viewModel: ThemeViewModel,
        expectedId: String,
    ) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            advanceUntilIdle()
            if (viewModel.activeTheme.value?.id == expectedId) return
            if (System.nanoTime() >= deadline) {
                error("Timed out waiting for theme $expectedId; current=${viewModel.activeTheme.value?.id}")
            }
            withContext(Dispatchers.IO) { Thread.sleep(10L) }
        }
    }

    private suspend fun TestScope.awaitFollow(
        prefs: AppPreferences,
        expected: Boolean,
    ) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (prefs.getFollowSystemThemeSync() != expected) {
            advanceUntilIdle()
            if (prefs.getFollowSystemThemeSync() == expected) return
            if (System.nanoTime() >= deadline) {
                error("Timed out waiting for follow=$expected")
            }
            withContext(Dispatchers.IO) { Thread.sleep(10L) }
        }
    }
}

private class FakeThemeDao(
    initial: List<ThemeEntity>,
    private var failOnUpsert: Boolean = false,
) : ThemeDao {
    private val rows = LinkedHashMap<String, ThemeEntity>()
    private val allThemes = MutableStateFlow<List<ThemeEntity>>(emptyList())
    private val activeTheme = MutableStateFlow<ThemeEntity?>(null)

    init {
        initial.forEach { rows[it.id] = it }
        publish()
    }

    fun failUpserts() {
        failOnUpsert = true
    }

    override fun getAllThemes(): Flow<List<ThemeEntity>> = allThemes

    override fun getActiveTheme(): Flow<ThemeEntity?> = activeTheme

    override suspend fun countActiveThemes(): Int = rows.values.count { it.isActive }

    override suspend fun getActiveThemeSync(): ThemeEntity? = rows.values.firstOrNull { it.isActive }

    override suspend fun getById(id: String): ThemeEntity? = rows[id]

    override suspend fun deactivateAll() {
        rows.replaceAll { _, theme -> theme.copy(isActive = false) }
        publish()
    }

    override suspend fun activate(id: String) {
        rows[id]?.let { rows[id] = it.copy(isActive = true) }
        publish()
    }

    override suspend fun insert(theme: ThemeEntity) {
        rows[theme.id] = theme
        publish()
    }

    override suspend fun insertAll(themes: List<ThemeEntity>) {
        themes.forEach { rows.putIfAbsent(it.id, it) }
        publish()
    }

    override suspend fun upsertAll(themes: List<ThemeEntity>) {
        if (failOnUpsert) error("test upsert failure")
        themes.forEach { rows[it.id] = it }
        publish()
    }

    override suspend fun deleteCustomTheme(id: String) {
        rows.remove(id)
        publish()
    }

    override suspend fun getAllSync(): List<ThemeEntity> = rows.values.toList()

    private fun publish() {
        allThemes.value = rows.values.toList()
        activeTheme.value = rows.values.firstOrNull { it.isActive }
    }
}
