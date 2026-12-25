package com.synapse.wa.core.observability

import com.synapse.wa.core.time.SystemTimeProvider
import com.synapse.wa.core.time.TimeProvider
import kotlin.math.ceil

/**
 * Latency percentile snapshot computed for a single tracked operation.
 */
data class LatencyStats(
    val operation: String,
    val count: Int,
    val p50Ms: Long,
    val p95Ms: Long,
    val p99Ms: Long,
    val maxMs: Long,
)

/**
 * Thread-safe bounded per-operation ring buffer that computes local count, p50, p95, p99,
 * and max latency in milliseconds without any network export.
 */
class LatencyTracker(
    private val maxSamplesPerOperation: Int = DEFAULT_MAX_SAMPLES,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
) {
    init {
        require(maxSamplesPerOperation > 0) { "maxSamplesPerOperation must be > 0" }
    }

    private class RingBuffer(private val capacity: Int) {
        private val samples = LongArray(capacity)
        private var writeIndex = 0
        private var count = 0

        fun add(value: Long) {
            samples[writeIndex] = value
            writeIndex = (writeIndex + 1) % capacity
            if (count < capacity) count += 1
        }

        fun snapshotSorted(): LongArray {
            val copy = LongArray(count)
            System.arraycopy(samples, 0, copy, 0, count)
            copy.sort()
            return copy
        }
    }

    private val lock = Any()
    private val buffers = linkedMapOf<String, RingBuffer>()

    /** Records a latency observation in milliseconds for [operation]. */
    fun record(
        operation: String,
        durationMs: Long,
    ) {
        require(operation.isNotBlank()) { "operation must not be blank" }
        val safeDuration = durationMs.coerceAtLeast(0L)
        synchronized(lock) {
            val buffer = buffers.getOrPut(operation) { RingBuffer(maxSamplesPerOperation) }
            buffer.add(safeDuration)
        }
    }

    /** Measures [block] execution duration using [timeProvider] and records it under [operation]. */
    inline fun <T> measure(
        operation: String,
        block: () -> T,
    ): T {
        val startMs = nowMs()
        return try {
            block()
        } finally {
            record(operation, nowMs() - startMs)
        }
    }

    /** Suspending variant of [measure]. */
    suspend inline fun <T> measureSuspend(
        operation: String,
        crossinline block: suspend () -> T,
    ): T {
        val startMs = nowMs()
        return try {
            block()
        } finally {
            record(operation, nowMs() - startMs)
        }
    }

    /** Returns current epoch ms from the injected [timeProvider]. */
    @PublishedApi
    internal fun nowMs(): Long = timeProvider.nowMs()

    /** Computes percentile statistics for [operation], or `null` if no samples exist. */
    fun stats(operation: String): LatencyStats? {
        val sorted =
            synchronized(lock) {
                buffers[operation]?.snapshotSorted()
            } ?: return null
        if (sorted.isEmpty()) return null

        return LatencyStats(
            operation = operation,
            count = sorted.size,
            p50Ms = percentile(sorted, P50),
            p95Ms = percentile(sorted, P95),
            p99Ms = percentile(sorted, P99),
            maxMs = sorted.last(),
        )
    }

    /** Returns statistics for all tracked operations. */
    fun allStats(): List<LatencyStats> =
        synchronized(lock) {
            buffers.keys.mapNotNull { op ->
                val sorted = buffers[op]?.snapshotSorted() ?: return@mapNotNull null
                if (sorted.isEmpty()) return@mapNotNull null
                LatencyStats(
                    operation = op,
                    count = sorted.size,
                    p50Ms = percentile(sorted, P50),
                    p95Ms = percentile(sorted, P95),
                    p99Ms = percentile(sorted, P99),
                    maxMs = sorted.last(),
                )
            }
        }

    /** Clears recorded samples for [operation]. */
    fun clear(operation: String) {
        synchronized(lock) {
            buffers.remove(operation)
        }
    }

    /** Clears all recorded samples across all operations. */
    fun clearAll() {
        synchronized(lock) {
            buffers.clear()
        }
    }

    private fun percentile(
        sorted: LongArray,
        p: Double,
    ): Long {
        if (sorted.size == 1) return sorted[0]
        val rank = ceil((p / HUNDRED) * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    companion object {
        const val DEFAULT_MAX_SAMPLES = 256
        private const val P50 = 50.0
        private const val P95 = 95.0
        private const val P99 = 99.0
        private const val HUNDRED = 100.0
    }
}
