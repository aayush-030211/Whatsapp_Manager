package com.synapse.wa.core.logging

import android.util.Log
import com.synapse.wa.core.time.SystemTimeProvider
import com.synapse.wa.core.time.TimeProvider
import timber.log.Timber

/**
 * Structured, JSON-formatted log event whose message and string attributes are automatically
 * redacted using [PiiRedactingTimberTree.redact] so no phone numbers, chat titles, or message
 * snippets leak into logs.
 */
data class StructuredLogEvent(
    val timestampMs: Long,
    val level: String,
    val component: String,
    val event: String,
    val message: String,
    val traceId: String? = null,
    val spanId: String? = null,
    val durationMs: Long? = null,
    val attributes: Map<String, String> = emptyMap(),
) {
    /** Serializes this event as a compact single-line JSON string with proper escaping. */
    fun toJson(): String {
        val sb = StringBuilder(INITIAL_JSON_CAPACITY)
        sb.append('{')
        appendField(sb, "ts", timestampMs.toString(), isString = false)
        sb.append(',')
        appendField(sb, "level", level)
        sb.append(',')
        appendField(sb, "component", component)
        sb.append(',')
        appendField(sb, "event", event)
        sb.append(',')
        appendField(sb, "msg", PiiRedactingTimberTree.redact(message))

        if (traceId != null) {
            sb.append(',')
            appendField(sb, "traceId", traceId)
        }
        if (spanId != null) {
            sb.append(',')
            appendField(sb, "spanId", spanId)
        }
        if (durationMs != null) {
            sb.append(',')
            appendField(sb, "durationMs", durationMs.toString(), isString = false)
        }
        if (attributes.isNotEmpty()) {
            sb.append(",\"attrs\":{")
            attributes.entries.forEachIndexed { index, (key, rawValue) ->
                if (index > 0) sb.append(',')
                val redactedValue =
                    if (isSensitiveKey(key)) {
                        "[REDACTED]"
                    } else {
                        PiiRedactingTimberTree.redact(rawValue)
                    }
                appendField(sb, key, redactedValue)
            }
            sb.append('}')
        }
        sb.append('}')
        return sb.toString()
    }

    /** Emits this structured event through [Timber] using the configured Android priority. */
    fun emit(
        priority: Int = Log.INFO,
        tag: String = component,
    ) {
        Timber.tag(tag).log(priority, toJson())
    }

    private fun appendField(
        sb: StringBuilder,
        key: String,
        value: String,
        isString: Boolean = true,
    ) {
        sb.append('"').append(escapeJson(key)).append("\":")
        if (isString) {
            sb.append('"').append(escapeJson(value)).append('"')
        } else {
            sb.append(value)
        }
    }

    companion object {
        private const val INITIAL_JSON_CAPACITY = 160
        private val SENSITIVE_KEYS =
            setOf(
                "body",
                "text",
                "message",
                "title",
                "sender",
                "chattitle",
                "draft",
                "reply",
                "prompt",
                "sample",
                "inbound",
                "phone",
                "phonenumber",
                "token",
                "apikey",
                "passphrase",
                "password",
                "secret",
                "key",
            )

        /** Creates a redacted [StructuredLogEvent] stamped using [timeProvider]. */
        fun create(
            component: String,
            event: String,
            message: String,
            level: String = "INFO",
            traceId: String? = null,
            spanId: String? = null,
            durationMs: Long? = null,
            attributes: Map<String, String> = emptyMap(),
            timeProvider: TimeProvider = SystemTimeProvider(),
        ): StructuredLogEvent =
            StructuredLogEvent(
                timestampMs = timeProvider.nowMs(),
                level = level,
                component = component,
                event = event,
                message = PiiRedactingTimberTree.redact(message),
                traceId = traceId,
                spanId = spanId,
                durationMs = durationMs,
                attributes =
                    attributes.mapValues { (k, v) ->
                        if (isSensitiveKey(k)) "[REDACTED]" else PiiRedactingTimberTree.redact(v)
                    },
            )

        private fun isSensitiveKey(key: String): Boolean = key.lowercase() in SENSITIVE_KEYS

        internal fun escapeJson(value: String): String {
            val out = StringBuilder(value.length + 8)
            for (ch in value) {
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\b' -> out.append("\\b")
                    '\u000C' -> out.append("\\f")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else -> {
                        if (ch < ' ') {
                            out.append("\\u%04x".format(ch.code))
                        } else {
                            out.append(ch)
                        }
                    }
                }
            }
            return out.toString()
        }
    }
}
