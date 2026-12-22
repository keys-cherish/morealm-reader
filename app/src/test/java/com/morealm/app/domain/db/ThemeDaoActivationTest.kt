package com.morealm.app.domain.db

import com.morealm.app.domain.entity.BuiltinThemes
import com.morealm.app.domain.entity.ThemeEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression coverage for the theme row invariants used by startup and by
 * system-theme reconciliation.  The fake exercises the DAO default methods;
 * the Room implementation executes the same methods in SQLite transactions.
 */
class ThemeDaoActivationTest {

    @Test
    fun `missing activation id keeps the persisted active row`() = runBlocking {
        val old = BuiltinThemes.paper.copy(isActive = true)
        val dao = FakeThemeDao(listOf(old, BuiltinThemes.moRealm.copy(isActive = false)))

        val active = dao.activateExclusive("deleted-theme")

        assertEquals(old.id, active?.id)
        assertEquals(old.id, dao.getActiveThemeSync()?.id)
        assertEquals(1, dao.activeRows().size)
    }

    @Test
    fun `exclusive activation leaves exactly one active row`() = runBlocking {
        val dao = FakeThemeDao(
            listOf(
                BuiltinThemes.paper.copy(isActive = true),
                BuiltinThemes.moRealm.copy(isActive = true),
            ),
        )

        dao.activateExclusive(BuiltinThemes.moRealm.id)

        assertEquals(listOf(BuiltinThemes.moRealm.id), dao.activeRows().map { it.id })
    }

    @Test
    fun `builtin initialization retains a custom active theme and repairs duplicates`() = runBlocking {
        val custom = ThemeEntity(
            id = "custom-night",
            name = "自定义夜",
            isBuiltin = false,
            isNightTheme = true,
            isActive = true,
        )
        val dao = FakeThemeDao(
            listOf(
                custom,
                BuiltinThemes.paper.copy(isActive = true),
            ),
        )

        val active = dao.ensureBuiltins(BuiltinThemes.all(), BuiltinThemes.paper.id)

        assertEquals(custom.id, active?.id)
        assertEquals(listOf(custom.id), dao.activeRows().map { it.id })
        assertTrue(dao.getById(BuiltinThemes.moRealm.id)!!.isBuiltin)
        assertFalse(dao.getById(BuiltinThemes.moRealm.id)!!.isActive)
    }

    @Test
    fun `builtin initialization selects fallback on an empty database`() = runBlocking {
        val dao = FakeThemeDao()

        val active = dao.ensureBuiltins(BuiltinThemes.all(), BuiltinThemes.paper.id)

        assertEquals(BuiltinThemes.paper.id, active?.id)
        assertEquals(listOf(BuiltinThemes.paper.id), dao.activeRows().map { it.id })
    }
}

private class FakeThemeDao(initial: List<ThemeEntity> = emptyList()) : ThemeDao {
    private val rows = LinkedHashMap<String, ThemeEntity>()

    init {
        initial.forEach { rows[it.id] = it }
    }

    fun activeRows(): List<ThemeEntity> = rows.values.filter { it.isActive }

    override fun getAllThemes(): Flow<List<ThemeEntity>> = flow { emit(rows.values.toList()) }

    override fun getActiveTheme(): Flow<ThemeEntity?> = flow { emit(getActiveThemeSync()) }

    override suspend fun countActiveThemes(): Int = activeRows().size

    override suspend fun getActiveThemeSync(): ThemeEntity? = activeRows().firstOrNull()

    override suspend fun getById(id: String): ThemeEntity? = rows[id]

    override suspend fun deactivateAll() {
        rows.replaceAll { _, theme -> theme.copy(isActive = false) }
    }

    override suspend fun activate(id: String) {
        rows[id]?.let { rows[id] = it.copy(isActive = true) }
    }

    override suspend fun insert(theme: ThemeEntity) {
        rows[theme.id] = theme
    }

    override suspend fun insertAll(themes: List<ThemeEntity>) {
        themes.forEach { rows.putIfAbsent(it.id, it) }
    }

    override suspend fun upsertAll(themes: List<ThemeEntity>) {
        themes.forEach { rows[it.id] = it }
    }

    override suspend fun deleteCustomTheme(id: String) {
        rows.remove(id)
    }

    override suspend fun getAllSync(): List<ThemeEntity> = rows.values.toList()
}
