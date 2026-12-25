package com.synapse.wa.core.resilience

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.time.TimeProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ResiliencePrimitivesTest {
    private class FakeTimeProvider(var currentMs: Long = 10_000L) : TimeProvider {
        override val clock: Clock
            get() = Clock.fixed(Instant.ofEpochMilli(currentMs), ZoneOffset.UTC)

        override fun nowMs(): Long = currentMs
    }

    @Test
    fun `SlidingWindowRateLimiter allows within limit throttles excess and recovers after window`() {
        val clock = FakeTimeProvider(1_000L)
        val limiter =
            SlidingWindowRateLimiter(
                defaultMaxRequests = 2,
                defaultWindowMs = 1_000L,
                maxTrackedKeys = 4,
                timeProvider = clock,
            )

        val first = limiter.tryAcquire(SlidingWindowRateLimiter.KEY_DRAFT_GENERATION)
        val second = limiter.tryAcquire(SlidingWindowRateLimiter.KEY_DRAFT_GENERATION)
        val third = limiter.tryAcquire(SlidingWindowRateLimiter.KEY_DRAFT_GENERATION)

        assertThat(first).isInstanceOf(RateLimitResult.Allowed::class.java)
        assertThat((second as RateLimitResult.Allowed).remainingInWindow).isEqualTo(0)
        assertThat(third).isInstanceOf(RateLimitResult.Throttled::class.java)

        clock.currentMs = 2_001L
        assertThat(limiter.activeCount(SlidingWindowRateLimiter.KEY_DRAFT_GENERATION)).isEqualTo(0)
        assertThat(
            limiter.tryAcquire(SlidingWindowRateLimiter.KEY_DRAFT_GENERATION),
        ).isInstanceOf(RateLimitResult.Allowed::class.java)
    }

    @Test
    fun `CircuitBreaker transitions CLOSED to OPEN to HALF_OPEN to CLOSED with fallback`() =
        runTest {
            val clock = FakeTimeProvider(1_000L)
            val breaker =
                CircuitBreaker(
                    name = "local-op",
                    failureThreshold = 2,
                    cooldownMs = 5_000L,
                    halfOpenSuccessThreshold = 1,
                    timeProvider = clock,
                )

            assertThat(breaker.currentState()).isEqualTo(CircuitState.CLOSED)
            val fail1 =
                breaker.execute<String>(fallback = { "fb1" }) {
                    throw IllegalStateException("fail1")
                }
            val fail2 =
                breaker.execute<String>(fallback = { "fb2" }) {
                    throw IllegalStateException("fail2")
                }
            assertThat((fail1 as CircuitBreakerResult.Failed).fallbackValue).isEqualTo("fb1")
            assertThat((fail2 as CircuitBreakerResult.Failed).stateAfterFailure).isEqualTo(CircuitState.OPEN)

            val shortCircuit =
                breaker.execute(fallback = { "cached" }) {
                    "should-not-run"
                }
            assertThat(shortCircuit).isInstanceOf(CircuitBreakerResult.ShortCircuited::class.java)
            assertThat((shortCircuit as CircuitBreakerResult.ShortCircuited).fallbackValue).isEqualTo("cached")

            clock.currentMs = 6_000L
            assertThat(breaker.currentState()).isEqualTo(CircuitState.HALF_OPEN)
            val recovered = breaker.execute { "ok" }
            assertThat(recovered).isEqualTo(CircuitBreakerResult.Success("ok"))
            assertThat(breaker.currentState()).isEqualTo(CircuitState.CLOSED)
        }

    @Test
    fun `withOperationTimeout returns OperationTimeoutException and integrates with CircuitBreaker`() =
        runTest {
            val clock = FakeTimeProvider(1_000L)
            val breaker =
                CircuitBreaker(
                    name = "timeout-op",
                    failureThreshold = 1,
                    cooldownMs = 2_000L,
                    timeProvider = clock,
                )

            val timedOut =
                withOperationTimeout(
                    operationName = "slow-task",
                    timeoutMs = 25L,
                    circuitBreaker = breaker,
                    fallback = { "timeout-fallback" },
                ) {
                    delay(500L)
                    "late"
                }

            assertThat(timedOut).isInstanceOf(CircuitBreakerResult.Failed::class.java)
            val failed = timedOut as CircuitBreakerResult.Failed
            assertThat(failed.error).isInstanceOf(OperationTimeoutException::class.java)
            assertThat(failed.fallbackValue).isEqualTo("timeout-fallback")
            assertThat(breaker.currentState()).isEqualTo(CircuitState.OPEN)
        }

    @Test
    fun `RollbackManager commits on success and restores snapshot on failure`() =
        runTest {
            val events = mutableListOf<String>()
            val manager =
                RollbackManager { op, outcome, _ ->
                    events += "$op:$outcome"
                }
            var state = "initial"

            val committed =
                manager.runWithRollback(
                    operationName = "update-rule",
                    captureSnapshot = { state },
                    restoreSnapshot = { state = it },
                    action = {
                        state = "updated"
                        42
                    },
                )
            assertThat(committed).isEqualTo(RollbackOutcome.Committed(42, "update-rule"))
            assertThat(state).isEqualTo("updated")

            val rolledBack =
                manager.runWithRollback(
                    operationName = "failing-rule",
                    captureSnapshot = { state },
                    restoreSnapshot = { state = it },
                    action = {
                        state = "corrupted"
                        throw IllegalArgumentException("bad rule")
                    },
                )
            assertThat(rolledBack).isInstanceOf(RollbackOutcome.RolledBack::class.java)
            assertThat(state).isEqualTo("updated")

            val failedRollback =
                manager.runWithRollback(
                    operationName = "double-fail",
                    captureSnapshot = { state },
                    restoreSnapshot = { throw IOException("restore failed") },
                    action = { throw IllegalStateException("action failed") },
                )
            assertThat(failedRollback).isInstanceOf(RollbackOutcome.RollbackFailed::class.java)
            assertThat(events).containsExactly(
                "update-rule:COMMITTED",
                "failing-rule:ROLLED_BACK",
                "double-fail:ROLLBACK_FAILED",
            ).inOrder()
        }

    private class IOException(message: String) : Exception(message)
}
