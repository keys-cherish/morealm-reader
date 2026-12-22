package com.morealm.app.domain.source

import android.app.Application
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.entity.rule.ExploreKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Regression coverage for the extended Legado discovery item contract. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class ExploreControlsContractTest {

    @Test
    fun `json controls retain action options defaults view name and complete style`() = runBlocking {
        val source = BookSource(
            bookSourceUrl = "https://controls.invalid",
            exploreUrl = """
                [
                  {"title":"关键词","type":"text","action":"@js:infoMap.put('q', 'ok')","default":"玄幻","viewName":"'搜索'"},
                  {"title":"排序","type":"select","chars":["最新",null,"最热"],"default":"最新"},
                  {"title":"连载","type":"toggle","chars":["全部","连载"],"action":"<js>infoMap.put('status', '连载')</js>"},
                  {"title":"分组","type":"button","action":"{{ infoMap.put('group', 'male') }}","style":{"layout_justifySelf":"center","layout_wrapBefore":true}}
                ]
            """.trimIndent(),
        )

        val kinds = source.exploreKinds()
        assertEquals(listOf("text", "select", "toggle", "button"), kinds.map { it.type })
        assertEquals(listOf("最新", null, "最热"), kinds[1].chars)
        assertEquals("搜索", kinds[0].displayName())
        assertEquals("玄幻", kinds[0].default)
        assertEquals("infoMap.put('q', 'ok')", kinds[0].action?.removePrefix("@js:"))
        assertTrue(kinds[3].style().layout_wrapBefore)
        assertEquals("center", kinds[3].style().layout_justifySelf)
    }

    @Test
    fun `cache namespace changes when source script or update state changes`() {
        val base = BookSource(
            bookSourceUrl = "https://cache-key.invalid",
            exploreUrl = "@js:JSON.stringify([])",
            jsLib = "var host = 'a';",
            lastUpdateTime = 1L,
        )
        assertNotEquals(
            BookSourceExplore.cacheKeyFor(base),
            BookSourceExplore.cacheKeyFor(base.copy(jsLib = "var host = 'b';")),
        )
        assertNotEquals(
            BookSourceExplore.cacheKeyFor(base),
            BookSourceExplore.cacheKeyFor(base.copy(lastUpdateTime = 2L)),
        )
    }

    @Test
    fun `explicit action receives and mutates source scoped info map`() = runBlocking {
        val source = BookSource(bookSourceUrl = "https://action.invalid")
        val values = BookSourceExplore.infoMap(source)

        val result = source.executeExploreAction(
            action = "@js:infoMap.put('selected', 'yes'); infoMap.get('selected')",
            values = values,
        )

        assertEquals("yes", result?.toString())
        assertEquals("yes", values["selected"])
    }

    @Test
    fun `unknown or malformed controls remain safe and non-executable`() = runBlocking {
        val source = BookSource(
            bookSourceUrl = "https://invalid-controls.invalid",
            exploreUrl = """
                [
                  {"title":"未知","type":"future-control","action":"infoMap.put('bad','1')"},
                  {"title":"无选项","type":"select","chars":null},
                  {"title":"分节","url":null}
                ]
            """.trimIndent(),
        )
        val kinds = source.exploreKinds()
        assertEquals(ExploreKind.Type.URL, kinds[0].normalizedType())
        assertTrue(kinds[1].chars.isNullOrEmpty())
        assertEquals(null, kinds[2].url)
    }

    @Test
    fun `legacy script encoded as url is exposed as an explicit action only`() {
        val button = ExploreKind(title = "刷新", url = "java.refreshExplore()")
        val page = ExploreKind(title = "分页", url = "/books/{{page}}")

        assertEquals("java.refreshExplore()", button.actionScript())
        assertEquals(null, page.actionScript())
    }
}
