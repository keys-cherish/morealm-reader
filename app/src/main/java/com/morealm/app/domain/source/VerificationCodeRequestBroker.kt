package com.morealm.app.domain.source

import com.morealm.app.domain.entity.BookSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * A single-consumer broker for source verification requests.
 *
 * The source script is synchronous from Rhino's point of view, so the request stays pending
 * while a separate Activity collects the user's input.  Keeping the payload in this process-local
 * broker means that an Activity intent only needs an opaque request ID; URLs, source rules, and
 * source cookies are never serialized into an external intent.
 *
 * Requests are deliberately serialized.  A script can only have one interactive verification
 * dialog at a time, and serialization prevents a late result from one dialog from satisfying a
 * later request.  Cancellation completes the deferred exceptionally so callers can distinguish it
 * from a user-entered (possibly invalid) code.
 */
internal class VerificationCodeRequestBroker {

    private data class Pending(
        val id: Long,
        val request: VerificationCodeRequest,
        val result: CompletableDeferred<String>,
        val onUiCancelled: AtomicReference<(() -> Unit)?> = AtomicReference(null),
    )

    private val mutex = Mutex()
    private val sequence = AtomicLong()
    private val pending = AtomicReference<Pending?>(null)

    /**
     * Register and wait for a request.  [launch] is called after the request is visible to the
     * Activity side, so an Activity that starts immediately can safely look up its payload.
     */
    suspend fun request(
        request: VerificationCodeRequest,
        launch: (Long) -> Unit,
    ): String = mutex.withLock {
        val current = Pending(
            id = sequence.incrementAndGet(),
            request = request,
            result = CompletableDeferred(),
        )
        pending.set(current)
        try {
            launch(current.id)
            current.result.await()
        } finally {
            // This path runs for successful completion, user cancellation, caller cancellation,
            // and timeout.  All of them must release the payload and wake the UI cancellation
            // callback exactly once.
            if (pending.compareAndSet(current, null)) {
                current.onUiCancelled.getAndSet(null)?.invoke()
            }
        }
    }

    fun pendingRequest(requestId: Long): VerificationCodeRequest? =
        pending.get()?.takeIf { it.id == requestId }?.request

    /**
     * Bind the Activity cleanup callback.  It is safe to call after the Activity has started;
     * the pending check after the CAS closes the small race with timeout/caller cancellation.
     */
    fun bindUiCancellation(requestId: Long, callback: () -> Unit): Boolean {
        val current = pending.get()?.takeIf { it.id == requestId } ?: return false
        // `cancel`/`complete` may finish the deferred before the waiting coroutine reaches its
        // finally block.  The payload is still visible during that short handoff, but the UI
        // request is already terminal and must not accept a late lifecycle callback.
        if (!current.result.isActive) return false
        if (!current.onUiCancelled.compareAndSet(null, callback)) return false
        if (!current.result.isActive || pending.get() !== current) {
            current.onUiCancelled.compareAndSet(callback, null)
            return false
        }
        return true
    }

    fun complete(requestId: Long, code: String): Boolean {
        val current = pending.get()?.takeIf { it.id == requestId } ?: return false
        return current.result.complete(code)
    }

    fun cancel(
        requestId: Long,
        cause: CancellationException = CancellationException("verification code input cancelled"),
    ): Boolean {
        val current = pending.get()?.takeIf { it.id == requestId } ?: return false
        val cancelled = current.result.completeExceptionally(cause)
        if (cancelled) {
            current.onUiCancelled.getAndSet(null)?.invoke()
        }
        return cancelled
    }
}
