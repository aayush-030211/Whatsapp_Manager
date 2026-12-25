@file:Suppress("MatchingDeclarationName")

package com.synapse.wa.core.resilience

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * Exception raised when an operation exceeds its configured timeout budget.
 */
class OperationTimeoutException(
    val operationName: String,
    val timeoutMs: Long,
    cause: Throwable? = null,
) : RuntimeException("Operation '$operationName' timed out after ${timeoutMs}ms", cause)

/**
 * Runs [block] under a strict coroutine timeout of [timeoutMs].
 *
 * When [circuitBreaker] is provided, execution is guarded by the breaker so that repeated
 * timeouts open the circuit and subsequent calls fail fast with optional [fallback].
 */
suspend fun <T> withOperationTimeout(
    operationName: String,
    timeoutMs: Long,
    circuitBreaker: CircuitBreaker? = null,
    fallback: (() -> T)? = null,
    block: suspend () -> T,
): CircuitBreakerResult<T> {
    require(operationName.isNotBlank()) { "operationName must not be blank" }
    require(timeoutMs > 0L) { "timeoutMs must be > 0" }

    val timedBlock: suspend () -> T = {
        try {
            withTimeout(timeoutMs) { block() }
        } catch (timeout: TimeoutCancellationException) {
            throw OperationTimeoutException(operationName, timeoutMs, timeout)
        }
    }

    return if (circuitBreaker != null) {
        circuitBreaker.execute(fallback = fallback, block = timedBlock)
    } else {
        executeWithoutBreaker(fallback = fallback, block = timedBlock)
    }
}

@Suppress("TooGenericExceptionCaught")
private suspend fun <T> executeWithoutBreaker(
    fallback: (() -> T)?,
    block: suspend () -> T,
): CircuitBreakerResult<T> =
    try {
        CircuitBreakerResult.Success(block())
    } catch (timeout: OperationTimeoutException) {
        CircuitBreakerResult.Failed(
            error = timeout,
            stateAfterFailure = CircuitState.CLOSED,
            fallbackValue = fallback?.invoke(),
        )
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (error: Throwable) {
        CircuitBreakerResult.Failed(
            error = error,
            stateAfterFailure = CircuitState.CLOSED,
            fallbackValue = fallback?.invoke(),
        )
    }
