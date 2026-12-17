package com.m3n54.photosync.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class RetryPolicyTest {

    @Test
    fun retriesTransientAndIoErrorsThenSucceeds() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        var attempts = 0
        val result = policy.execute {
            attempts++
            when (attempts) {
                1 -> throw TransientApiException(503, "Unavailable")
                2 -> throw IOException("Reset")
                else -> "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
    }

    @Test(expected = AuthExpiredException::class)
    fun doesNotRetryAuthErrors() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        policy.execute { throw AuthExpiredException("401") }
    }

    @Test(expected = HttpApiException::class)
    fun doesNotRetryPermanent4xxErrors() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        policy.execute { throw HttpApiException(400, "Bad Request") }
    }

    @Test(expected = CancellationException::class)
    fun rethrowsCancellationImmediately() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        policy.execute { throw CancellationException("cancelled") }
    }
}
