package com.m3n54.photosync.domain

import com.m3n54.photosync.domain.AuthExpiredException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RetryPolicyTest {

    @Test
    fun retriesTransientErrorsAndSucceeds() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        var attempts = 0
        val result = policy.execute {
            attempts++
            if (attempts < 3) throw TransientApiException(503, "Unavailable")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
    }

    @Test(expected = AuthExpiredException::class)
    fun doesNotRetryAuthErrors() = runTest {
        val policy = RetryPolicy(maxAttempts = 3, baseDelayMs = 1L)
        policy.execute {
            throw AuthExpiredException("401")
        }
    }
}
