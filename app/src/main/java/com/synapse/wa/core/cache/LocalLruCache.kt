package com.synapse.wa.core.cache

/**
 * Thread-safe bounded LRU + TTL in-memory cache with hit/miss/eviction metrics.
 *
 * Serves as the Android-native offline-first equivalent of Redis for Synapse.WA:
 * zero network calls, zero external services, bounded heap footprint.
 */
class LocalLruCache<K : Any, V : Any>(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val defaultTtlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    init {
        require(maxEntries > 0) { "maxEntries must be > 0, got $maxEntries" }
        require(defaultTtlMs > 0L) { "defaultTtlMs must be > 0, got $defaultTtlMs" }
    }

    private data class Entry<V>(
        val value: V,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private val entries =
        object : LinkedHashMap<K, Entry<V>>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>?): Boolean {
                val shouldEvict = size > maxEntries
                if (shouldEvict) {
                    evictions++
                }
                return shouldEvict
            }
        }

    private var hits = 0L
    private var misses = 0L
    private var expirations = 0L
    private var evictions = 0L
    private var puts = 0L

    /** Returns the cached value for [key] if present and unexpired, or `null` otherwise. */
    fun get(key: K): V? =
        synchronized(lock) {
            val entry = entries[key]
            if (entry == null) {
                misses++
                return null
            }
            if (isExpired(entry, clockMs())) {
                entries.remove(key)
                expirations++
                misses++
                return null
            }
            hits++
            entry.value
        }

    /** Inserts or replaces [key] with [value] expiring after [ttlMs] milliseconds. */
    fun put(
        key: K,
        value: V,
        ttlMs: Long = defaultTtlMs,
    ) {
        require(ttlMs > 0L) { "ttlMs must be > 0, got $ttlMs" }
        synchronized(lock) {
            val expiresAt = safeExpiry(clockMs(), ttlMs)
            entries[key] = Entry(value = value, expiresAtMs = expiresAt)
            puts++
        }
    }

    /**
     * Returns the cached value for [key] if present and valid; otherwise invokes [loader],
     * stores its result with [ttlMs], and returns it.
     */
    inline fun getOrPut(
        key: K,
        ttlMs: Long = defaultTtlMs,
        loader: () -> V,
    ): V {
        get(key)?.let { return it }
        val loaded = loader()
        put(key, loaded, ttlMs)
        return loaded
    }

    /** Returns `true` if [key] is present and has not expired. */
    fun containsKey(key: K): Boolean =
        synchronized(lock) {
            val entry = entries[key] ?: return false
            if (isExpired(entry, clockMs())) {
                entries.remove(key)
                expirations++
                return false
            }
            true
        }

    /** Removes [key] and returns its previous value if it existed and was unexpired. */
    fun remove(key: K): V? =
        synchronized(lock) {
            val removed = entries.remove(key) ?: return null
            if (isExpired(removed, clockMs())) {
                expirations++
                return null
            }
            removed.value
        }

    /** Clears all entries while preserving metrics until [resetMetrics] is called. */
    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    /** Evicts all entries whose TTL has elapsed and returns the number removed. */
    fun purgeExpired(): Int =
        synchronized(lock) {
            val now = clockMs()
            var removed = 0
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (isExpired(entry, now)) {
                    iterator.remove()
                    expirations++
                    removed++
                }
            }
            removed
        }

    /** Returns the number of currently live (unexpired) entries in the cache. */
    fun size(): Int =
        synchronized(lock) {
            purgeExpiredLocked(clockMs())
            entries.size
        }

    /** Returns a thread-safe snapshot of cache hit/miss/eviction metrics. */
    fun metrics(): CacheMetrics =
        synchronized(lock) {
            purgeExpiredLocked(clockMs())
            CacheMetrics(
                hits = hits,
                misses = misses,
                expirations = expirations,
                evictions = evictions,
                puts = puts,
                currentSize = entries.size,
                maxEntries = maxEntries,
            )
        }

    /** Resets hit, miss, expiration, eviction, and put counters to zero. */
    fun resetMetrics() {
        synchronized(lock) {
            hits = 0L
            misses = 0L
            expirations = 0L
            evictions = 0L
            puts = 0L
        }
    }

    private fun purgeExpiredLocked(nowMs: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (isExpired(iterator.next().value, nowMs)) {
                iterator.remove()
                expirations++
            }
        }
    }

    private fun isExpired(
        entry: Entry<V>,
        nowMs: Long,
    ): Boolean = nowMs >= entry.expiresAtMs

    private fun safeExpiry(
        nowMs: Long,
        ttlMs: Long,
    ): Long = if (Long.MAX_VALUE - nowMs < ttlMs) Long.MAX_VALUE else nowMs + ttlMs

    companion object {
        const val DEFAULT_MAX_ENTRIES = 256
        const val DEFAULT_TTL_MS = 5 * 60 * 1000L
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
    }
}

/** Immutable snapshot of [LocalLruCache] performance counters. */
data class CacheMetrics(
    val hits: Long,
    val misses: Long,
    val expirations: Long,
    val evictions: Long,
    val puts: Long,
    val currentSize: Int,
    val maxEntries: Int,
) {
    /** Ratio of cache hits to total lookup attempts in `[0.0, 1.0]`. */
    val hitRate: Double
        get() {
            val total = hits + misses
            return if (total == 0L) 0.0 else hits.toDouble() / total.toDouble()
        }
}
