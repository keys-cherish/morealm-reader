package com.morealm.app.ui.source

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.morealm.app.domain.entity.BookSource
import com.morealm.app.domain.source.VerificationCodeRequest
import com.morealm.app.domain.source.VerificationCodeSession
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Platform adapter for a synchronous Rhino call that needs a user-entered source code. */
object VerificationCodeLauncher {

    /**
     * Wait synchronously for the Activity result while preserving the caller's coroutine context.
     * The actual Activity launch is always posted to the main looper; this method is intended to
     * be called from a source script's IO worker, never from the Android main thread.
     */
    fun await(
        context: Context,
        imageUrl: String,
        source: BookSource? = null,
        title: String = "输入验证码",
        coroutineContext: CoroutineContext = EmptyCoroutineContext,
    ): String {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "VerificationCodeLauncher.await must run from a background source-script thread"
        }
        return runBlocking(coroutineContext) {
            val request = VerificationCodeRequest(
                imageUrl = imageUrl,
                source = source,
                title = title,
            )
            VerificationCodeSession.request(request) { requestId ->
                val appContext = context.applicationContext
                val launch = Runnable {
                    // A timeout or caller cancellation may win before the main looper runs this
                    // callback.  Do not launch an orphan Activity in that case.
                    if (!VerificationCodeSession.isPending(requestId)) return@Runnable
                    runCatching {
                        appContext.startActivity(
                            VerificationCodeActivity.intent(appContext, requestId),
                        )
                    }.onFailure {
                        VerificationCodeSession.cancel(
                            requestId,
                            "unable to open verification code input: ${it.message}",
                        )
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    launch.run()
                } else {
                    Handler(Looper.getMainLooper()).post(launch)
                }
            }
        }
    }
}
