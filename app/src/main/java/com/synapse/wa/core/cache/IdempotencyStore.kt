package com.synapse.wa.core.cache

/**
 * Bounded, thread-safe in-memory idempotency key registry preventing duplicate
 * cleanup, backup, or media-ingest runs within a configurable TTL window.
 */
class IdempotencyStore(
    val maxKeys: Int = DEFAULT_MAX_KEYS,
    val defaultTtlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    init {
        require(maxKeys > 0) { "maxKeys must be > 0, got $maxKeys" }
        require(defaultTtlMs > 0L) { "defaultTtlMs must be > 0, got $defaultTtlMs" }
    }

    private data class KeyRecord(
        val state: IdempotencyState,
        val expiresAtMs: Long,
        val resultSummary: String? = null,
    )

    private val lock = Any()
    private val records =
        object : LinkedHashMap<String, KeyRecord>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KeyRecord>?): Boolean =
                size > maxKeys
        }

    /** Atomically tries to acquire [key] for execution with [ttlMs] lease duration. */
    fun tryAcquire(
        key: String,
        ttlMs: Long = defaultTtlMs,
    ): AcquireResult {
        require(key.isNotBlank()) { "Idempotency key must not be blank" }
        require(ttlMs > 0L) { "ttlMs must be > 0, got $ttlMs" }
        return synchronized(lock) {
            val now = clockMs()
            val existing = records[key]
            if (existing != null && now < existing.expiresAtMs) {
                return@synchronized when (existing.state) {
                    IdempotencyState.IN_PROGRESS -> AcquireResult.AlreadyInProgress
                    IdempotencyState.COMPLETED -> AcquireResult.AlreadyCompleted(existing.resultSummary)
                    IdempotencyState.FAILED -> {
                        records[key] = KeyRecord(IdempotencyState.IN_PROGRESS, safeExpiry(now, ttlMs))
                        AcquireResult.Acquired
                    }
                }
            }
            records[key] = KeyRecord(IdempotencyState.IN_PROGRESS, safeExpiry(now, ttlMs))
            AcquireResult.Acquired
        }
    }

    /** Marks [key] as completed with optional non-PII [resultSummary]. */
    fun markCompleted(
        key: String,
        resultSummary: String? = null,
        ttlMs: Long = defaultTtlMs,
    ) {
        require(ttlMs > 0L) { "ttlMs must be > 0, got $ttlMs" }
        synchronized(lock) {
            records[key] =
                KeyRecord(
                    state = IdempotencyState.COMPLETED,
                    expiresAtMs = safeExpiry(clockMs(), ttlMs),
                    resultSummary = resultSummary,
                )
        }
    }

    /** Marks [key] as failed; when [releaseImmediately] is `true`, the key may be retried immediately. */
    fun markFailed(
        key: String,
        releaseImmediately: Boolean = true,
        ttlMs: Long = defaultTtlMs,
    ) {
        synchronized(lock) {
            if (releaseImmediately) {
                records.remove(key)
            } else {
                records[key] =
                    KeyRecord(
                        state = IdempotencyState.FAILED,
                        expiresAtMs = safeExpiry(clockMs(), ttlMs),
                    )
            }
        }
    }

    /** Executes [block] only if [key] is not currently in progress or recently completed. */
    suspend fun <T> executeOnce(
        key: String,
        ttlMs: Long = defaultTtlMs,
        summaryOf: (T) -> String? = { null },
        block: suspend () -> T,
    ): ExecutionOutcome<T> =
        when (val acquired = tryAcquire(key, ttlMs)) {
            is AcquireResult.AlreadyInProgress ->
                ExecutionOutcome.SkippedDuplicate(IdempotencyState.IN_PROGRESS, null)
            is AcquireResult.AlreadyCompleted ->
                ExecutionOutcome.SkippedDuplicate(IdempotencyState.COMPLETED, acquired.resultSummary)
            AcquireResult.Acquired -> {
                try {
                    val value = block()
                    markCompleted(key, summaryOf(value), ttlMs)
                    ExecutionOutcome.Executed(value)
                } catch (err: Throwable) {
                    markFailed(key, releaseImmediately = true)
                    throw err
                }
            }
        }

    /** Returns the current live state of [key], or `null` if absent or expired. */
    fun status(key: String): IdempotencyState? =
        synchronized(lock) {
            val record = records[key] ?: return null
            if (clockMs() >= record.expiresAtMs) {
                records.remove(key)
                return null
            }
            record.state
        }

    /** Removes all expired keys and returns the count purged. */
    fun purgeExpired(): Int =
        synchronized(lock) {
            val now = clockMs()
            var removed = 0
            val iterator = records.entries.iterator()
            while (iterator.hasNext()) {
                if (now >= iterator.next().value.expiresAtMs) {
                    iterator.remove()
                    removed++
                }
            }
            removed
        }

    /** Returns the count of live unexpired entries. */
    fun size(): Int =
        synchronized(lock) {
            val now = clockMs()
            records.entries.removeIf { now >= it.value.expiresAtMs }
            records.size
        }

    /** Removes all tracked idempotency keys. */
    fun clear() {
        synchronized(lock) {
            records.clear()
        }
    }

    private fun safeExpiry(
        nowMs: Long,
        ttlMs: Long,
    ): Long = if (Long.MAX_VALUE - nowMs < ttlMs) Long.MAX_VALUE else nowMs + ttlMs

    companion object {
        const val DEFAULT_MAX_KEYS = 512
        const val DEFAULT_TTL_MS = 60 * 60 * 1000L
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
    }
}

/** Lifecycle state of a tracked idempotency key. */
enum class IdempotencyState {
    IN_PROGRESS,
    COMPLETED,
    FAILED,
}

/** Result of attempting to claim an idempotency key before starting work. */
sealed interface AcquireResult {
    /** Caller owns the key and may proceed with the operation. */
    data object Acquired : AcquireResult

    /** Another execution with the same key is currently active. */
    data object AlreadyInProgress : AcquireResult

    /** The key already finished within its retention window. */
    data class AlreadyCompleted(
        val resultSummary: String?,
    ) : AcquireResult
}

/** Outcome of [IdempotencyStore.executeOnce]. */
sealed interface ExecutionOutcome<out T> {
    /** The wrapped block executed and produced [value]. */
    data class Executed<out T>(
        val value: T,
    ) : ExecutionOutcome<T>

    /** Execution was skipped because the key was already in progress or completed. */
    data class SkippedDuplicate(
        val state: IdempotencyState,
        val resultSummary: String?,
    ) : ExecutionOutcome<Nothing>
}
