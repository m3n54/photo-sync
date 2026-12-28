package com.m3n54.photosync.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException

open class TransientApiException(val statusCode: Int, message: String) : Exception(message)

class RetryPolicy(
    private val maxAttempts: Int = 3,
    private val baseDelayMs: Long = 1000L
) {
    suspend fun <T> execute(block: suspend () -> T): T {
        var currentDelay = baseDelayMs
        var lastError: Throwable? = null

        repeat(maxAttempts) { attempt ->
            try {
                return block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: AuthExpiredException) {
                throw ex
            } catch (ex: HttpApiException) {
                throw ex
            } catch (ex: TransientApiException) {
                lastError = ex
            } catch (ex: IOException) {
                lastError = ex
            }
            if (attempt < maxAttempts - 1) {
                delay(currentDelay)
                currentDelay *= 2
            }
        }
        throw lastError ?: IllegalStateException("Retry exhausted")
    }
}
