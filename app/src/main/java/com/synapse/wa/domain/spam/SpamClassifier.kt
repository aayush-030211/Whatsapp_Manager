package com.synapse.wa.domain.spam

import com.synapse.wa.data.db.MediaType
import com.synapse.wa.data.db.SpamRuleEntity
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory transient notification features extracted for classification and attribution.
 * Never persisted to Room or logged.
 */
data class TransientNotificationSignal(
    val dedupeKey: String,
    val chatKey: String,
    val sourcePackage: String,
    val displayTitle: String,
    val isGroup: Boolean,
    val senderSaltedHash: String,
    val timestampMs: Long,
    val mediaTypeHint: MediaType?,
    val transientBodyForClassifierOnly: String,
    val isUnknownSender: Boolean,
)

/** Classification verdict returned by [SpamClassifier]. */
data class SpamClassificationResult(
    val isSpam: Boolean,
    val totalScore: Float,
    val matchedRuleId: String?,
    val matchedRuleLabel: String?,
    val matchedRuleIds: List<String>,
)

/**
 * Evaluates incoming transient notification metadata against precompiled user/built-in
 * regex and keyword rules plus unknown-sender URL signals.
 */
@Singleton
class SpamClassifier
    @Inject
    constructor() {
        private val compiledCache = ConcurrentHashMap<String, Regex>()

        fun classify(
            signal: TransientNotificationSignal,
            rules: List<SpamRuleEntity>,
            isAllowlisted: Boolean,
            unknownSenderLinkWeight: Float = DEFAULT_UNKNOWN_LINK_WEIGHT,
        ): SpamClassificationResult {
            if (isAllowlisted) {
                return SpamClassificationResult(
                    isSpam = false,
                    totalScore = 0f,
                    matchedRuleId = null,
                    matchedRuleLabel = null,
                    matchedRuleIds = emptyList(),
                )
            }

            val text = signal.transientBodyForClassifierOnly
            if (text.isBlank()) {
                return SpamClassificationResult(false, 0f, null, null, emptyList())
            }

            var score = 0f
            var primaryRuleId: String? = null
            var primaryRuleLabel: String? = null
            var topWeight = -1f
            val matchedIds = mutableListOf<String>()

            for (rule in rules) {
                if (!rule.isEnabled || rule.pattern.isBlank()) continue
                val matched =
                    if (rule.isRegex) {
                        compileCached(rule.pattern)?.containsMatchIn(text) ?: false
                    } else {
                        text.contains(rule.pattern, ignoreCase = true)
                    }
                if (matched) {
                    matchedIds += rule.ruleId
                    score += rule.weight.coerceIn(0f, 1f)
                    if (rule.weight > topWeight) {
                        topWeight = rule.weight
                        primaryRuleId = rule.ruleId
                        primaryRuleLabel = rule.name
                    }
                }
            }

            val hasLink = URL_REGEX.containsMatchIn(text)
            if (hasLink && signal.isUnknownSender) {
                score += unknownSenderLinkWeight.coerceIn(0f, 1f)
                matchedIds += UNKNOWN_LINK_RULE_ID
                if (unknownSenderLinkWeight > topWeight || primaryRuleId == null) {
                    primaryRuleId = UNKNOWN_LINK_RULE_ID
                    primaryRuleLabel = "Link from Unknown Sender"
                }
            }

            val clamped = score.coerceIn(0f, 1f)
            val isSpam = clamped >= SPAM_THRESHOLD
            return SpamClassificationResult(
                isSpam = isSpam,
                totalScore = clamped,
                matchedRuleId = if (isSpam) primaryRuleId else null,
                matchedRuleLabel = if (isSpam) primaryRuleLabel else null,
                matchedRuleIds = if (isSpam) matchedIds else emptyList(),
            )
        }

        /** Clears precompiled regex cache when user updates custom rules. */
        fun invalidateCache() {
            compiledCache.clear()
        }

        private fun compileCached(pattern: String): Regex? =
            compiledCache[pattern] ?: runCatching {
                Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
            }.getOrNull()?.also { compiled ->
                compiledCache[pattern] = compiled
            }

        companion object {
            const val SPAM_THRESHOLD = 0.65f
            const val DEFAULT_UNKNOWN_LINK_WEIGHT = 0.40f
            const val UNKNOWN_LINK_RULE_ID = "signal_unknown_sender_link"
            private val URL_REGEX =
                Regex(
                    """(?:https?://|www\.|wa\.me/|bit\.ly/|t\.me/|tinyurl\.com/)[^\s]+""",
                    RegexOption.IGNORE_CASE,
                )
        }
    }
