package com.synapse.wa.core.resilience

import com.synapse.wa.core.time.SystemTimeProvider
import com.synapse.wa.core.time.TimeProvider
import java.util.ArrayDeque

/**
 * Outcome returned by [SlidingWindowRateLimiter.tryAcquire].
 */
sealed interface RateLimitResult {
    /** Request is permitted within the active window. */
    data class Allowed(
        val remainingInWindow: Int,
        val resetAfterMs: Long,
    ) : RateLimitResult

    /** Request exceeded the configured window limit and must wait [retryAfterMs]. */
    data class Throttled(
        val retryAfterMs: Long,
        val limit: Int,
        val windowMs: Long,
    ) : RateLimitResult
}

/**
 * Thread-safe local per-key sliding-window rate limiter for draft generation, retries,
 * and opt-in cloud calls without any external Redis or network dependency.
 */
class SlidingWindowRateLimiter(
    private val defaultMaxRequests: Int = DEFAULT_MAX_REQUESTS,
    private val defaultWindowMs: Long = DEFAULT_WINDOW_MS,
    private val maxTrackedKeys: Int = DEFAULT_MAX_TRACKED_KEYS,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
) {
    init {
        require(defaultMaxRequests > 0) { "defaultMaxRequests must be > 0" }
        require(defaultWindowMs > 0L) { "defaultWindowMs must be > 0" }
        require(maxTrackedKeys > 0) { "maxTrackedKeys must be > 0" }
    }

    private val lock = Any()
    private val buckets =
        object : LinkedHashMap<String, ArrayDeque<Long>>(INITIAL_MAP_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArrayDeque<Long>>?): Boolean =
                size > maxTrackedKeys
        }

    /**
     * Attempts to record one event for [key] using either custom or default limits.
     */
    fun tryAcquire(
        key: String,
        maxRequests: Int = defaultMaxRequests,
        windowMs: Long = defaultWindowMs,
    ): RateLimitResult {
        require(key.isNotBlank()) { "Rate limit key must not be blank" }
        require(maxRequests > 0) { "maxRequests must be > 0" }
        require(windowMs > 0L) { "windowMs must be > 0" }

        val nowMs = timeProvider.nowMs()
        val cutoffMs = nowMs - windowMs

        return synchronized(lock) {
            val deque = buckets.getOrPut(key) { ArrayDeque() }
            while (deque.isNotEmpty() && deque.peekFirst() <= cutoffMs) {
                deque.removeFirst()
            }

            if (deque.size >= maxRequests) {
                val oldest = deque.peekFirst() ?: nowMs
                val retryAfter = (oldest + windowMs - nowMs).coerceAtLeast(1L)
                RateLimitResult.Throttled(
                    retryAfterMs = retryAfter,
                    limit = maxRequests,
                    windowMs = windowMs,
                )
            } else {
                deque.addLast(nowMs)
                val oldest = deque.peekFirst() ?: nowMs
                val resetAfter = (oldest + windowMs - nowMs).coerceAtLeast(0L)
                RateLimitResult.Allowed(
                    remainingInWindow = (maxRequests - deque.size).coerceAtLeast(0),
                    resetAfterMs = resetAfter,
                )
            }
        }
    }

    /** Returns the number of active requests currently recorded for [key] inside [windowMs]. */
    fun activeCount(
        key: String,
        windowMs: Long = defaultWindowMs,
    ): Int {
        val cutoffMs = timeProvider.nowMs() - windowMs
        return synchronized(lock) {
            val deque = buckets[key] ?: return@synchronized 0
            while (deque.isNotEmpty() && deque.peekFirst() <= cutoffMs) {
                deque.removeFirst()
            }
            deque.size
        }
    }

    /** Clears recorded timestamps for [key]. */
    fun reset(key: String) {
        synchronized(lock) {
            buckets.remove(key)
        }
    }

    /** Clears all tracked keys. */
    fun clear() {
        synchronized(lock) {
            buckets.clear()
        }
    }

    /** Number of distinct keys currently tracked. */
    fun trackedKeyCount(): Int = synchronized(lock) { buckets.size }

    companion object {
        const val DEFAULT_MAX_REQUESTS = 10
        const val DEFAULT_WINDOW_MS = 60_000L
        const val DEFAULT_MAX_TRACKED_KEYS = 256
        private const val INITIAL_MAP_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f

        /** Standard operation keys used across Synapse.WA. */
        const val KEY_DRAFT_GENERATION = "draft_generation"
        const val KEY_RETRY = "retry"
        const val KEY_CLOUD_OPT_IN = "cloud_opt_in"
    }
}
