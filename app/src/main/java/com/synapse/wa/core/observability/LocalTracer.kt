package com.synapse.wa.core.observability

import com.synapse.wa.core.logging.PiiRedactingTimberTree
import com.synapse.wa.core.time.SystemTimeProvider
import com.synapse.wa.core.time.TimeProvider
import kotlinx.coroutines.CancellationException
import java.security.SecureRandom
import java.util.ArrayDeque

/**
 * Status of a completed [LocalSpan].
 */
enum class SpanStatus {
    OK,
    ERROR,
    CANCELLED,
}

/**
 * OpenTelemetry-compatible local trace span record kept exclusively in memory.
 *
 * ZERO network export is ever performed.
 */
data class LocalSpan(
    val traceId: String,
    val spanId: String,
    val parentSpanId: String?,
    val name: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationMs: Long,
    val status: SpanStatus,
    val errorType: String? = null,
    val attributes: Map<String, String> = emptyMap(),
)

/**
 * Active in-flight span handle passed into [LocalTracer.withSpan] blocks.
 */
class ActiveSpan internal constructor(
    val traceId: String,
    val spanId: String,
    val parentSpanId: String?,
    val name: String,
    val startTimeMs: Long,
) {
    private val attrs = linkedMapOf<String, String>()

    /** Adds a PII-redacted attribute to the span. */
    fun setAttribute(
        key: String,
        value: String,
    ) {
        if (key.isNotBlank()) {
            attrs[key] = PiiRedactingTimberTree.redact(value)
        }
    }

    internal fun snapshotAttributes(): Map<String, String> = attrs.toMap()
}

/**
 * Local-only OpenTelemetry-compatible tracer backed by a bounded ring buffer.
 *
 * Uses [SecureRandom] for 128-bit `traceId` (32 hex chars) and 64-bit `spanId` (16 hex chars).
 * Zero network export or external collector dependency.
 */
class LocalTracer(
    private val maxSpans: Int = DEFAULT_MAX_SPANS,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
) {
    init {
        require(maxSpans > 0) { "maxSpans must be > 0" }
    }

    private val lock = Any()
    private val random = SecureRandom()
    private val ringBuffer = ArrayDeque<LocalSpan>(maxSpans)

    /**
     * Executes [block] inside a recorded local span linked optionally to [parent].
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> withSpan(
        name: String,
        parent: ActiveSpan? = null,
        attributes: Map<String, String> = emptyMap(),
        block: suspend (ActiveSpan) -> T,
    ): T {
        val span = startSpan(name = name, parent = parent, attributes = attributes)
        return try {
            val result = block(span)
            endSpan(span, SpanStatus.OK, errorType = null)
            result
        } catch (cancel: CancellationException) {
            endSpan(span, SpanStatus.CANCELLED, errorType = cancel::class.java.simpleName)
            throw cancel
        } catch (error: Throwable) {
            endSpan(span, SpanStatus.ERROR, errorType = error::class.java.simpleName)
            throw error
        }
    }

    /** Starts a new [ActiveSpan] manually; caller must finish it with [endSpan]. */
    fun startSpan(
        name: String,
        parent: ActiveSpan? = null,
        attributes: Map<String, String> = emptyMap(),
    ): ActiveSpan {
        require(name.isNotBlank()) { "Span name must not be blank" }
        val traceId = parent?.traceId ?: randomHex(TRACE_ID_BYTES)
        val spanId = randomHex(SPAN_ID_BYTES)
        val active =
            ActiveSpan(
                traceId = traceId,
                spanId = spanId,
                parentSpanId = parent?.spanId,
                name = name,
                startTimeMs = timeProvider.nowMs(),
            )
        attributes.forEach { (k, v) -> active.setAttribute(k, v) }
        return active
    }

    /** Completes [active] and appends the immutable [LocalSpan] to the bounded ring buffer. */
    fun endSpan(
        active: ActiveSpan,
        status: SpanStatus = SpanStatus.OK,
        errorType: String? = null,
    ): LocalSpan {
        val endMs = timeProvider.nowMs()
        val duration = (endMs - active.startTimeMs).coerceAtLeast(0L)
        val completed =
            LocalSpan(
                traceId = active.traceId,
                spanId = active.spanId,
                parentSpanId = active.parentSpanId,
                name = active.name,
                startTimeMs = active.startTimeMs,
                endTimeMs = endMs,
                durationMs = duration,
                status = status,
                errorType = errorType,
                attributes = active.snapshotAttributes(),
            )
        synchronized(lock) {
            while (ringBuffer.size >= maxSpans) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(completed)
        }
        return completed
    }

    /** Returns up to [limit] most recent completed spans (newest last). */
    fun recentSpans(limit: Int = maxSpans): List<LocalSpan> =
        synchronized(lock) {
            if (limit <= 0) return@synchronized emptyList()
            val all = ringBuffer.toList()
            if (all.size <= limit) all else all.takeLast(limit)
        }

    /** Returns all retained spans belonging to [traceId]. */
    fun spansForTrace(traceId: String): List<LocalSpan> =
        synchronized(lock) {
            ringBuffer.filter { it.traceId == traceId }
        }

    /** Removes all retained spans. */
    fun clear() {
        synchronized(lock) {
            ringBuffer.clear()
        }
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        val chars = CharArray(byteCount * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_DIGITS[v ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(chars)
    }

    companion object {
        const val DEFAULT_MAX_SPANS = 256
        private const val TRACE_ID_BYTES = 16
        private const val SPAN_ID_BYTES = 8
        private const val HEX_DIGITS = "0123456789abcdef"
    }
}
