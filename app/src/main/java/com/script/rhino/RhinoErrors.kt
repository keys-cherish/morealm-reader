package com.script.rhino

import kotlinx.coroutines.CancellationException
import org.mozilla.javascript.WrappedException

class RhinoInterruptError(override val cause: Throwable) : Error()

class RhinoRecursionError(): Error("Maximum recursion depth exceeded.")

/**
 * Rhino may wrap a host callback exception in [WrappedException] before it
 * reaches the engine boundary. Preserve coroutine cancellation instead of
 * translating it into a normal JavaScript [com.script.ScriptException].
 */
internal fun Throwable.cancellationCause(): CancellationException? {
    val seen = HashSet<Throwable>()
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        if (current is CancellationException) return current
        current = if (current is WrappedException) {
            current.getWrappedException() ?: current.cause
        } else {
            current.cause
        }
    }
    return null
}
