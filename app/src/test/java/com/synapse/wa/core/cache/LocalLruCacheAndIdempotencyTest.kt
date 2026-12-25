package com.synapse.wa.core.cache

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test

class LocalLruCacheAndIdempotencyTest {
    @Test
    fun `LocalLruCache returns cached entries and tracks hits and misses`() {
        var now = 1_000L
        val cache = LocalLruCache<String, String>(maxEntries = 3, defaultTtlMs = 500L, clockMs = { now })

        assertThat(cache.get("missing")).isNull()
        cache.put("a", "alpha")
        assertThat(cache.get("a")).isEqualTo("alpha")
        assertThat(cache.containsKey("a")).isTrue()

        val metrics = cache.metrics()
        assertThat(metrics.hits).isEqualTo(1L)
        assertThat(metrics.misses).isEqualTo(1L)
        assertThat(metrics.puts).isEqualTo(1L)
        assertThat(metrics.hitRate).isWithin(0.001).of(0.5)
    }

    @Test
    fun `LocalLruCache evicts least recently used entry when capacity exceeded`() {
        val now = 1_000L
        val cache = LocalLruCache<String, Int>(maxEntries = 2, defaultTtlMs = 10_000L, clockMs = { now })

        cache.put("a", 1)
        cache.put("b", 2)
        // Touch "a" so "b" becomes least recently used.
        assertThat(cache.get("a")).isEqualTo(1)
        cache.put("c", 3)

        assertThat(cache.get("b")).isNull()
        assertThat(cache.get("a")).isEqualTo(1)
        assertThat(cache.get("c")).isEqualTo(3)
        assertThat(cache.metrics().evictions).isEqualTo(1L)
    }

    @Test
    fun `LocalLruCache expires entries after TTL and purges expired keys`() {
        var now = 1_000L
        val cache = LocalLruCache<String, String>(maxEntries = 4, defaultTtlMs = 200L, clockMs = { now })

        cache.put("short", "v1", ttlMs = 100L)
        cache.put("long", "v2", ttlMs = 500L)
        now = 1_150L

        assertThat(cache.get("short")).isNull()
        assertThat(cache.get("long")).isEqualTo("v2")
        assertThat(cache.metrics().expirations).isEqualTo(1L)

        now = 1_600L
        assertThat(cache.purgeExpired()).isEqualTo(1)
        assertThat(cache.size()).isEqualTo(0)
    }

    @Test
    fun `LocalLruCache getOrPut loads only once while entry is live`() {
        var now = 1_000L
        var loads = 0
        val cache = LocalLruCache<String, Int>(maxEntries = 4, defaultTtlMs = 500L, clockMs = { now })

        val first =
            cache.getOrPut("k") {
                loads++
                42
            }
        val second =
            cache.getOrPut("k") {
                loads++
                99
            }

        assertThat(first).isEqualTo(42)
        assertThat(second).isEqualTo(42)
        assertThat(loads).isEqualTo(1)
    }

    @Test
    fun `IdempotencyStore prevents duplicate in-progress and completed runs`() {
        var now = 5_000L
        val store = IdempotencyStore(maxKeys = 4, defaultTtlMs = 1_000L, clockMs = { now })

        assertThat(store.tryAcquire("backup-2026-12-25")).isEqualTo(AcquireResult.Acquired)
        assertThat(store.tryAcquire("backup-2026-12-25")).isEqualTo(AcquireResult.AlreadyInProgress)

        store.markCompleted("backup-2026-12-25", resultSummary = "ok")
        assertThat(store.tryAcquire("backup-2026-12-25")).isEqualTo(AcquireResult.AlreadyCompleted("ok"))
        assertThat(store.status("backup-2026-12-25")).isEqualTo(IdempotencyState.COMPLETED)

        now = 6_001L
        assertThat(store.status("backup-2026-12-25")).isNull()
        assertThat(store.tryAcquire("backup-2026-12-25")).isEqualTo(AcquireResult.Acquired)
    }

    @Test
    fun `IdempotencyStore executeOnce skips duplicate and releases on failure`() =
        runTest {
            val now = 1_000L
            val store = IdempotencyStore(maxKeys = 8, defaultTtlMs = 5_000L, clockMs = { now })

            val first =
                store.executeOnce("op-1", summaryOf = { "items=$it" }) {
                    7
                }
            val duplicate =
                store.executeOnce("op-1") {
                    99
                }

            assertThat(first).isEqualTo(ExecutionOutcome.Executed(7))
            assertThat(duplicate).isEqualTo(
                ExecutionOutcome.SkippedDuplicate(IdempotencyState.COMPLETED, "items=7"),
            )

            var failedOnce = false
            try {
                store.executeOnce<Unit>("op-fail") {
                    failedOnce = true
                    error("boom")
                }
            } catch (_: IllegalStateException) {
                // Expected.
            }
            assertThat(failedOnce).isTrue()
            assertThat(store.status("op-fail")).isNull()
            assertThat(store.tryAcquire("op-fail")).isEqualTo(AcquireResult.Acquired)
        }
}
