package com.morealm.app.domain.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VerificationCodeRequestBrokerTest {

    @Test
    fun `payload is available before launch and complete returns the entered code`() = runTest {
        val broker = VerificationCodeRequestBroker()
        val request = VerificationCodeRequest(
            imageUrl = "https://source.example/captcha.png",
            title = "验证登录",
        )
        var requestId = 0L

        val result = broker.request(request) { id ->
            requestId = id
            assertSame(request, broker.pendingRequest(id))
            assertTrue(broker.complete(id, " A7B9 "))
        }

        assertEquals(" A7B9 ", result)
        assertTrue(requestId > 0)
        assertNull(broker.pendingRequest(requestId))
        assertFalse(broker.complete(requestId, "late"))
    }

    @Test
    fun `activity cancellation reaches caller as cancellation and removes payload`() = runTest {
        val broker = VerificationCodeRequestBroker()
        val request = VerificationCodeRequest("https://source.example/captcha.png")
        var requestId = 0L

        val waiting = async {
            broker.request(request) { id ->
                requestId = id
                assertTrue(broker.cancel(id, CancellationException("user closed dialog")))
            }
        }
        runCurrent()

        val failure = runCatching { waiting.await() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(requestId > 0)
        assertNull(broker.pendingRequest(requestId))
        assertFalse(broker.complete(requestId, "late"))
    }

    @Test
    fun `caller cancellation invokes ui cleanup and late reply cannot reach next request`() = runTest {
        val broker = VerificationCodeRequestBroker()
        val firstRequest = VerificationCodeRequest("https://source.example/first.png")
        val secondRequest = VerificationCodeRequest("https://source.example/second.png")
        var firstId = 0L
        var secondId = 0L
        var uiCleanupCount = 0

        val first = async {
            broker.request(firstRequest) { id ->
                firstId = id
                assertTrue(broker.bindUiCancellation(id) { uiCleanupCount++ })
            }
        }
        runCurrent()
        first.cancelAndJoin()
        assertEquals(1, uiCleanupCount)
        assertFalse(broker.complete(firstId, "stale"))

        val second = async {
            broker.request(secondRequest) { id ->
                secondId = id
                assertEquals(secondRequest, broker.pendingRequest(id))
            }
        }
        runCurrent()
        assertTrue(secondId > firstId)
        assertNotNull(broker.pendingRequest(secondId))
        assertTrue(broker.complete(secondId, "current"))
        assertEquals("current", second.await())
        assertNull(broker.pendingRequest(secondId))
    }

    @Test
    fun `ui bind races with cancellation without retaining callback`() = runTest {
        val broker = VerificationCodeRequestBroker()
        val request = VerificationCodeRequest("https://source.example/captcha.png")
        var requestId = 0L
        var cleanupCount = 0

        val waiting = async {
            broker.request(request) { id ->
                requestId = id
                assertTrue(broker.cancel(id))
                assertFalse(broker.bindUiCancellation(id) { cleanupCount++ })
            }
        }
        runCurrent()
        assertTrue(runCatching { waiting.await() }.exceptionOrNull() is CancellationException)
        assertTrue(requestId > 0)
        assertEquals(0, cleanupCount)
    }
}
