package com.morealm.app.domain.source

import com.morealm.app.domain.entity.BookSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout

/** Payload kept in memory while a source script waits for a user-entered verification code. */
data class VerificationCodeRequest(
    val imageUrl: String,
    val source: BookSource? = null,
    val title: String = "输入验证码",
) {
    init {
        require(imageUrl.isNotBlank()) { "verification image URL must not be blank" }
        require(imageUrl.length <= MAX_IMAGE_URL_LENGTH) {
            "verification image URL is too long"
        }
    }

    companion object {
        /** Keep malformed source rules from pinning an unbounded string in the process broker. */
        const val MAX_IMAGE_URL_LENGTH = 64 * 1024
    }
}

/**
 * Application-facing verification-code session.
 *
 * A timeout is an exception, and cancellation is an exception.  Neither is converted to an empty
 * code because an empty string is still a value that a source script could accidentally submit.
 */
object VerificationCodeSession {
    const val REQUEST_TIMEOUT_MILLIS = 5 * 60_000L

    private val broker = VerificationCodeRequestBroker()

    suspend fun request(
        request: VerificationCodeRequest,
        launch: (Long) -> Unit,
    ): String = withTimeout(REQUEST_TIMEOUT_MILLIS) {
        broker.request(request, launch)
    }

    fun pendingRequest(requestId: Long): VerificationCodeRequest? =
        broker.pendingRequest(requestId)

    fun isPending(requestId: Long): Boolean = pendingRequest(requestId) != null

    fun bindUiCancellation(requestId: Long, callback: () -> Unit): Boolean =
        broker.bindUiCancellation(requestId, callback)

    fun complete(requestId: Long, code: String): Boolean =
        broker.complete(requestId, code)

    fun cancel(
        requestId: Long,
        message: String = "verification code input cancelled",
    ): Boolean = broker.cancel(requestId, CancellationException(message))
}
