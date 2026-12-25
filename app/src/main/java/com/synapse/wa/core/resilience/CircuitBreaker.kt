package com.synapse.wa.core.resilience

import com.synapse.wa.core.time.SystemTimeProvider
import com.synapse.wa.core.time.TimeProvider
import kotlinx.coroutines.CancellationException

/**
 * State of a [CircuitBreaker].
 */
enum class CircuitState {
    /** Calls pass through normally; consecutive failures are counted. */
    CLOSED,

    /** Calls fail fast until [CircuitBreaker] cooldown elapses. */
    OPEN,

    /** Probe calls are permitted after cooldown to test recovery. */
    HALF_OPEN,
}

/**
 * Result returned by [CircuitBreaker.execute].
 */
sealed interface CircuitBreakerResult<out T> {
    /** Underlying operation succeeded. */
    data class Success<out T>(val value: T) : CircuitBreakerResult<T>

    /** Call was short-circuited because the breaker is OPEN and returned [fallbackValue] if provided. */
    data class ShortCircuited<out T>(
        val state: CircuitState,
        val retryAfterMs: Long,
        val fallbackValue: T? = null,
    ) : CircuitBreakerResult<T>

    /** Underlying operation threw [error]; [fallbackValue] is populated when a fallback was supplied. */
    data class Failed<out T>(
        val error: Throwable,
        val stateAfterFailure: CircuitState,
        val fallbackValue: T? = null,
    ) : CircuitBreakerResult<T>
}

/**
 * Thread-safe CLOSED / OPEN / HALF_OPEN circuit breaker with configurable failure threshold,
 * cooldown window, half-open probe limit, and optional fallback value provider.
 */
class CircuitBreaker(
    val name: String,
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val halfOpenSuccessThreshold: Int = DEFAULT_HALF_OPEN_SUCCESSES,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
) {
    init {
        require(name.isNotBlank()) { "CircuitBreaker name must not be blank" }
        require(failureThreshold > 0) { "failureThreshold must be > 0" }
        require(cooldownMs > 0L) { "cooldownMs must be > 0" }
        require(halfOpenSuccessThreshold > 0) { "halfOpenSuccessThreshold must be > 0" }
    }

    private val lock = Any()
    private var state: CircuitState = CircuitState.CLOSED
    private var consecutiveFailures: Int = 0
    private var consecutiveHalfOpenSuccesses: Int = 0
    private var openedAtMs: Long = 0L

    /** Returns the current effective state, transitioning OPEN -> HALF_OPEN when cooldown expires. */
    fun currentState(): CircuitState =
        synchronized(lock) {
            refreshStateLocked(timeProvider.nowMs())
            state
        }

    /** Returns the number of consecutive failures recorded in the current cycle. */
    fun failureCount(): Int = synchronized(lock) { consecutiveFailures }

    /** Forces the breaker back to [CircuitState.CLOSED] and clears counters. */
    fun reset() {
        synchronized(lock) {
            state = CircuitState.CLOSED
            consecutiveFailures = 0
            consecutiveHalfOpenSuccesses = 0
            openedAtMs = 0L
        }
    }

    /** Records a successful call explicitly (used by external timeout/wrapper coordinators). */
    fun recordSuccess() {
        synchronized(lock) {
            when (state) {
                CircuitState.CLOSED -> consecutiveFailures = 0
                CircuitState.HALF_OPEN -> {
                    consecutiveHalfOpenSuccesses += 1
                    if (consecutiveHalfOpenSuccesses >= halfOpenSuccessThreshold) {
                        state = CircuitState.CLOSED
                        consecutiveFailures = 0
                        consecutiveHalfOpenSuccesses = 0
                        openedAtMs = 0L
                    }
                }
                CircuitState.OPEN -> Unit
            }
        }
    }

    /** Records a failed call explicitly and opens the circuit when threshold is reached. */
    fun recordFailure(): CircuitState =
        synchronized(lock) {
            val nowMs = timeProvider.nowMs()
            when (state) {
                CircuitState.CLOSED -> {
                    consecutiveFailures += 1
                    if (consecutiveFailures >= failureThreshold) {
                        openCircuitLocked(nowMs)
                    }
                }
                CircuitState.HALF_OPEN -> openCircuitLocked(nowMs)
                CircuitState.OPEN -> openedAtMs = nowMs
            }
            state
        }

    /**
     * Checks whether a call is currently allowed. Returns `null` if permitted, or the remaining
     * cooldown duration in milliseconds if the circuit is OPEN.
     */
    fun checkPermission(): Long? =
        synchronized(lock) {
            val nowMs = timeProvider.nowMs()
            refreshStateLocked(nowMs)
            if (state == CircuitState.OPEN) {
                (openedAtMs + cooldownMs - nowMs).coerceAtLeast(1L)
            } else {
                null
            }
        }

    /**
     * Executes [block] guarded by this circuit breaker.
     *
     * Coroutine cancellation exceptions are rethrown untouched and never counted as failures.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> execute(
        fallback: (() -> T)? = null,
        block: suspend () -> T,
    ): CircuitBreakerResult<T> {
        val retryAfterMs = checkPermission()
        if (retryAfterMs != null) {
            return CircuitBreakerResult.ShortCircuited(
                state = CircuitState.OPEN,
                retryAfterMs = retryAfterMs,
                fallbackValue = fallback?.invoke(),
            )
        }

        return try {
            val value = block()
            recordSuccess()
            CircuitBreakerResult.Success(value)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            val newState = recordFailure()
            CircuitBreakerResult.Failed(
                error = error,
                stateAfterFailure = newState,
                fallbackValue = fallback?.invoke(),
            )
        }
    }

    private fun refreshStateLocked(nowMs: Long) {
        if (state == CircuitState.OPEN && nowMs - openedAtMs >= cooldownMs) {
            state = CircuitState.HALF_OPEN
            consecutiveHalfOpenSuccesses = 0
        }
    }

    private fun openCircuitLocked(nowMs: Long) {
        state = CircuitState.OPEN
        openedAtMs = nowMs
        consecutiveHalfOpenSuccesses = 0
    }

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 3
        const val DEFAULT_COOLDOWN_MS = 30_000L
        const val DEFAULT_HALF_OPEN_SUCCESSES = 1
    }
}
