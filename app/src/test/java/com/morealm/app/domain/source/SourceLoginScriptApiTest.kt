package com.morealm.app.domain.source

import android.app.Application
import com.morealm.app.domain.entity.BookSource
import com.script.ScriptBindings
import com.script.rhino.RhinoScriptEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class SourceLoginScriptApiTest {

    @Test
    fun `native object login data is delivered to the UI callback`() {
        val updates = mutableListOf<Map<String, String>>()
        val api = SourceLoginScriptApi(
            ctx = Application(),
            source = BookSource(bookSourceUrl = "https://test.invalid", bookSourceName = "fixture"),
            onUpUiData = { updates += it },
        )
        val scope = RhinoScriptEngine.getRuntimeScope(
            ScriptBindings().apply { put("loginExt", api) },
        )

        RhinoScriptEngine.eval("loginExt.upLoginData({captcha: 'token', count: 3});", scope)

        assertEquals(listOf(mapOf("captcha" to "token", "count" to "3")), updates)
    }

    @Test
    fun `host bridge exposes login methods without JS enumeration`() {
        val updates = mutableListOf<Map<String, String>>()
        val api = SourceLoginScriptApi(
            ctx = Application(),
            source = BookSource(bookSourceUrl = "https://test.invalid", bookSourceName = "fixture"),
            onUpUiData = { updates += it },
        )
        val bindings = ScriptBindings()
        val scope = RhinoScriptEngine.getRuntimeScope(bindings)
        scope.put("java", scope, api.createJavaBridge(scope))

        val result = RhinoScriptEngine.eval(
            "java.upUiData({captcha: 'alias'}); typeof java.ajax + ':' + java.md5Encode('x');",
            scope,
        )

        assertEquals("function:9dd4e461268c8034f5c8564e155c67a6", result)
        assertTrue(updates.single().containsKey("captcha"))
        assertEquals("alias", updates.single()["captcha"])
    }
}
