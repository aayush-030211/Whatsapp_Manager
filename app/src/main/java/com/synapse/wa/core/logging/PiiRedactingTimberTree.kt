package com.synapse.wa.core.logging

import android.util.Log
import timber.log.Timber
import java.security.MessageDigest

/**
 * Timber logging tree that strips phone numbers, WhatsApp paths, message-like snippets,
 * and replaces bracketed PII tokens with short SHA-256 hashes.
 */
class PiiRedactingTimberTree(
    private val minPriority: Int = Log.INFO,
) : Timber.Tree() {
    override fun isLoggable(
        tag: String?,
        priority: Int,
    ): Boolean = priority >= minPriority

    override fun log(
        priority: Int,
        tag: String?,
        message: String,
        t: Throwable?,
    ) {
        val redacted = redact(message)
        val safeThrowableMsg = t?.let { "${it::class.java.simpleName}: ${redact(it.message.orEmpty())}" }
        val finalMessage = if (safeThrowableMsg != null) "$redacted | err=$safeThrowableMsg" else redacted
        Log.println(priority, tag ?: "SynapseWA", finalMessage)
    }

    companion object {
        private val PHONE_REGEX = Regex("""\+?\d[\d\s\-()]{6,}\d""")
        private val PATH_CHAT_REGEX = Regex("""(Groups|Unsorted)[/\\][^/\r\n]+""")
        private val KV_BODY_REGEX =
            Regex(
                """(?i)(body|text|message|title|sender|chatTitle|draft|reply|prompt|sample|inbound)\s*=\s*[^,\s;|]+""",
            )
        private val QUOTED_REGEX = Regex(""""[^"]{3,}"""")

        /** Redacts potentially sensitive chat titles, phone numbers, and message snippets. */
        fun redact(input: String): String {
            var out = input
            out =
                KV_BODY_REGEX.replace(out) { m ->
                    val key = m.groupValues[1]
                    "$key=[REDACTED:${shortHash(m.value)}]"
                }
            out = PHONE_REGEX.replace(out) { m -> "[PHONE:${shortHash(m.value)}]" }
            out = PATH_CHAT_REGEX.replace(out) { m -> "${m.groupValues[1]}/[FOLDER:${shortHash(m.value)}]" }
            out = QUOTED_REGEX.replace(out) { m -> "\"[REDACTED:${shortHash(m.value)}]\"" }
            return out
        }

        private fun shortHash(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.take(3).joinToString("") { "%02x".format(it) }
        }
    }
}
