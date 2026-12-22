package com.morealm.app.domain.source

import android.app.Application
import com.script.CompiledScript
import com.script.ScriptBindings
import com.script.rhino.RhinoContext
import com.script.rhino.RhinoScriptEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class RhinoNestedExecutionTest {

    @Test
    fun `nested sync host reentry restores outer execution state`() {
        val host = ReentrantHost()
        val scope = scopeWithHost(host)
        host.compiled = RhinoScriptEngine.compile("host.inner()")
        val job = Job()

        try {
            assertEquals("inner", RhinoScriptEngine.eval("host.reenterSync()", scope, job))
            assertTrue(host.afterNestedAllowScriptRun)
            assertSame(host.outerContextBeforeNested, host.contextAfterNested)

            assertEquals("inner", RhinoScriptEngine.eval("host.reenterCompiled()", scope, job))
            assertTrue(host.afterNestedAllowScriptRun)
            assertSame(host.outerContextBeforeNested, host.contextAfterNested)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `suspend outer can reenter sync and compiled scripts`() = runBlocking {
        val host = ReentrantHost()
        val scope = scopeWithHost(host)
        host.compiled = RhinoScriptEngine.compile("host.inner()")

        assertEquals("inner", RhinoScriptEngine.evalSuspend("host.reenterSync()", scope))
        assertTrue(host.afterNestedAllowScriptRun)
        assertSame(host.outerContextBeforeNested, host.contextAfterNested)

        assertEquals("inner", RhinoScriptEngine.evalSuspend("host.reenterCompiled()", scope))
        assertTrue(host.afterNestedAllowScriptRun)
        assertSame(host.outerContextBeforeNested, host.contextAfterNested)
    }

    @Test
    fun `compiled suspend works at top level`() = runBlocking {
        val host = ReentrantHost()
        val scope = scopeWithHost(host)
        host.compiled = RhinoScriptEngine.compile("host.inner()")

        assertEquals("inner", host.compiled!!.evalSuspend(scope))
    }

    @Test
    fun `nested continuation rejection restores outer state and later eval`() = runBlocking {
        val host = ReentrantHost()
        val scope = scopeWithHost(host)
        host.compiled = RhinoScriptEngine.compile("host.inner()")

        try {
            RhinoScriptEngine.evalSuspend("host.reenterSuspend()", scope)
            throw AssertionError("Expected Rhino continuation nesting rejection")
        } catch (failure: com.script.ScriptException) {
            // A Java host failure is wrapped by Rhino before crossing the
            // outer script boundary. Preserve and inspect its actual cause.
            assertTrue(generateSequence<Throwable>(failure) { it.cause }.any {
                it is IllegalStateException && it.message?.contains("pending top calls") == true
            })
        }
        assertTrue(host.afterNestedAllowScriptRun)
        assertSame(host.outerContextBeforeNested, host.contextAfterNested)
        assertEquals("inner", RhinoScriptEngine.evalSuspend("host.inner()", scope))
    }

    @Test
    fun `host cancellation survives Rhino wrapping`() {
        val host = ReentrantHost(throwCancellation = true)
        val scope = scopeWithHost(host)
        host.compiled = RhinoScriptEngine.compile("host.cancel()")

        try {
            RhinoScriptEngine.eval("host.cancel()", scope)
            throw AssertionError("Expected host cancellation from interpreted evaluation")
        } catch (cancelled: CancellationException) {
            assertEquals("host cancelled", cancelled.message)
        }

        try {
            host.compiled!!.eval(scope)
        } catch (cancelled: CancellationException) {
            assertEquals("host cancelled", cancelled.message)
            return
        }
        throw AssertionError("Expected host cancellation")
    }

    private fun scopeWithHost(host: ReentrantHost): Scriptable {
        val bindings = ScriptBindings().apply { put("host", host) }
        val scope = RhinoScriptEngine.getRuntimeScope(bindings)
        host.scope = scope
        return scope
    }

    class ReentrantHost(
        private val throwCancellation: Boolean = false,
    ) {
        lateinit var scope: Scriptable
        var compiled: CompiledScript? = null
        var afterNestedAllowScriptRun: Boolean = false
        var outerContextBeforeNested: kotlin.coroutines.CoroutineContext? = null
        var contextAfterNested: kotlin.coroutines.CoroutineContext? = null

        fun inner(): String = "inner"

        fun reenterSync(): String {
            captureOuterState()
            return RhinoScriptEngine.eval("host.inner()", scope).toString().also {
                captureAfterState()
            }
        }

        fun reenterCompiled(): String {
            captureOuterState()
            return compiled!!.eval(scope).toString().also {
                captureAfterState()
            }
        }

        fun reenterSuspend(): String {
            captureOuterState()
            return try {
                runBlocking { compiled!!.evalSuspend(scope) }.toString().also {
                    captureAfterState()
                }
            } catch (failure: Throwable) {
                captureAfterState()
                throw failure
            }
        }

        fun cancel(): String {
            if (throwCancellation) throw CancellationException("host cancelled")
            return "unexpected"
        }

        private fun captureOuterState() {
            val cx = Context.getCurrentContext() as RhinoContext
            outerContextBeforeNested = cx.coroutineContext
        }

        private fun captureAfterState() {
            val cx = Context.getCurrentContext() as RhinoContext
            afterNestedAllowScriptRun = cx.allowScriptRun
            contextAfterNested = cx.coroutineContext
        }
    }
}
