package com.synapse.wa.core.observability

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.logging.StructuredLogEvent
import com.synapse.wa.core.time.TimeProvider
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ObservabilityAndLoggingTest {
    private class FakeTimeProvider(var currentMs: Long = 100L) : TimeProvider {
        override val clock: Clock
            get() = Clock.fixed(Instant.ofEpochMilli(currentMs), ZoneOffset.UTC)

        override fun nowMs(): Long = currentMs
    }

    @Test
    fun `StructuredLogEvent redacts sensitive keys phone numbers and escapes JSON`() {
        val clock = FakeTimeProvider(123456L)
        val event =
            StructuredLogEvent.create(
                component = "Cleanup",
                event = "run_done",
                message = "Processed +1 555-123-4567 with \"quotes\"\nline2",
                traceId = "0123456789abcdef0123456789abcdef",
                spanId = "0123456789abcdef",
                durationMs = 42L,
                attributes =
                    mapOf(
                        "chatTitle" to "Family Group",
                        "phone" to "+91 9876543210",
                        "count" to "5",
                    ),
                timeProvider = clock,
            )

        val json = event.toJson()
        assertThat(json).contains("\"ts\":123456")
        assertThat(json).contains("\"durationMs\":42")
        assertThat(json).contains("\"chatTitle\":\"[REDACTED]\"")
        assertThat(json).contains("\"phone\":\"[REDACTED]\"")
        assertThat(json).contains("\"count\":\"5\"")
        assertThat(json).doesNotContain("Family Group")
        assertThat(json).doesNotContain("9876543210")
        assertThat(json).doesNotContain("555-123-4567")
        assertThat(json).doesNotContain("\n")
    }

    @Test
    fun `LocalTracer links parent and child spans and bounds ring buffer`() =
        runTest {
            val clock = FakeTimeProvider(1_000L)
            val tracer = LocalTracer(maxSpans = 3, timeProvider = clock)

            tracer.withSpan("parent", attributes = mapOf("note" to "call +1 555-222-3333")) { parent ->
                clock.currentMs = 1_010L
                tracer.withSpan("child", parent = parent) {
                    clock.currentMs = 1_035L
                    "ok"
                }
                clock.currentMs = 1_050L
            }

            val spans = tracer.recentSpans()
            assertThat(spans).hasSize(2)
            val child = spans.first { it.name == "child" }
            val parent = spans.first { it.name == "parent" }
            assertThat(child.traceId).isEqualTo(parent.traceId)
            assertThat(child.parentSpanId).isEqualTo(parent.spanId)
            assertThat(child.durationMs).isEqualTo(25L)
            assertThat(parent.durationMs).isEqualTo(50L)
            assertThat(parent.traceId).hasLength(32)
            assertThat(parent.spanId).hasLength(16)
            assertThat(parent.attributes["note"]).doesNotContain("555-222-3333")

            repeat(3) { idx ->
                tracer.withSpan("extra-$idx") { idx }
            }
            assertThat(tracer.recentSpans()).hasSize(3)
        }

    @Test
    fun `LatencyTracker computes count p50 p95 p99 and max over bounded ring buffer`() {
        val tracker = LatencyTracker(maxSamplesPerOperation = 100)
        for (i in 1L..100L) {
            tracker.record("db_query", i)
        }

        val stats = tracker.stats("db_query")
        assertThat(stats).isNotNull()
        assertThat(stats!!.count).isEqualTo(100)
        assertThat(stats.p50Ms).isEqualTo(50L)
        assertThat(stats.p95Ms).isEqualTo(95L)
        assertThat(stats.p99Ms).isEqualTo(99L)
        assertThat(stats.maxMs).isEqualTo(100L)

        // Wrap around ring buffer with newer larger values.
        for (i in 101L..150L) {
            tracker.record("db_query", i)
        }
        val wrapped = tracker.stats("db_query")!!
        assertThat(wrapped.count).isEqualTo(100)
        assertThat(wrapped.maxMs).isEqualTo(150L)
    }
}
