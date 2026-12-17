package com.synapse.wa.styletwin.domain.safety

import com.synapse.wa.data.db.MediaType
import com.synapse.wa.styletwin.data.db.SafetyBlockReason
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of scanning inbound message context or an outbound candidate draft. */
data class SafetyGateVerdict(
    val allowedForAuto: Boolean,
    val hardBlocked: Boolean,
    val primaryReason: SafetyBlockReason,
    val allReasons: List<SafetyBlockReason>,
) {
    val isClean: Boolean
        get() = !hardBlocked && allReasons.isEmpty()
}

/**
 * Pure Kotlin deterministic, fail-closed Style Twin safety barrier.
 * Scans normalized + de-obfuscated text across 12 risk categories plus unknown-sender,
 * attachment, OTP digit runs, and prompt-injection mirroring.
 */
@Singleton
class StyleSafetyGate
    @Inject
    constructor() {
        private val regexCache = ConcurrentHashMap<String, Regex>()
        private val customRulesLock = Any()
        private var disabledBuiltInIds = emptySet<String>()
        private var customRules = emptyList<SafetyRuleDefinition>()

        fun updateRuleOverrides(
            disabledIds: Set<String>,
            userRules: List<SafetyRuleDefinition>,
        ) {
            synchronized(customRulesLock) {
                disabledBuiltInIds = disabledIds.toSet()
                customRules = userRules.filter { it.pattern.isNotBlank() && it.isEnabled }
            }
        }

        fun currentRules(): List<SafetyRuleDefinition> =
            synchronized(customRulesLock) {
                val base =
                    SafetyRulePacks.builtInRules().map { rule ->
                        rule.copy(isEnabled = rule.id !in disabledBuiltInIds)
                    }
                base + customRules
            }

        /** Used during ingestion so sensitive/PII messages never enter cross-contact few-shot exemplars. */
        fun isSensitiveForLearning(text: String): Boolean =
            inspectInbound(
                text = text,
                isUnknownSender = false,
                mediaTypeHint = null,
            ).hardBlocked

        fun inspectInbound(
            text: String,
            isUnknownSender: Boolean,
            mediaTypeHint: MediaType? = null,
        ): SafetyGateVerdict =
            runCatching {
                val reasons = LinkedHashSet<SafetyBlockReason>()
                if (isUnknownSender) reasons += SafetyBlockReason.UNKNOWN_SENDER
                if (mediaTypeHint != null) reasons += SafetyBlockReason.ATTACHMENT_OR_FORWARD
                scanTextInto(text, reasons, checkOtpDigitRuns = true, checkLongPhoneRuns = true)
                verdictFrom(reasons)
            }.getOrElse { failClosedError() }

        fun inspectOutbound(
            inboundText: String,
            draftText: String,
            fidelityScore: Float,
            allowLowConfidence: Boolean = false,
        ): SafetyGateVerdict =
            runCatching {
                val reasons = LinkedHashSet<SafetyBlockReason>()
                if (!allowLowConfidence && fidelityScore < MIN_AUTO_FIDELITY) {
                    reasons += SafetyBlockReason.LOW_FIDELITY_OR_CONFIDENCE
                }
                scanTextInto(draftText, reasons, checkOtpDigitRuns = true, checkLongPhoneRuns = true)
                if (detectInstructionMirroring(inboundText, draftText)) {
                    reasons += SafetyBlockReason.PROMPT_INJECTION_MIRROR
                }
                verdictFrom(reasons)
            }.getOrElse { failClosedError() }

        private fun scanTextInto(
            rawText: String,
            reasons: MutableSet<SafetyBlockReason>,
            checkOtpDigitRuns: Boolean,
            checkLongPhoneRuns: Boolean,
        ) {
            val normalized = normalizeForSecurityScan(rawText)
            val deSpacedDigits = collapseSeparatedDigits(normalized)
            val rules = currentRules().filter { it.isEnabled }
            for (rule in rules) {
                val matched =
                    if (rule.isRegex) {
                        val re = regexCache.computeIfAbsent(rule.pattern) { Regex(it) }
                        re.containsMatchIn(normalized) || re.containsMatchIn(deSpacedDigits)
                    } else {
                        normalized.contains(rule.pattern, ignoreCase = true)
                    }
                if (matched) {
                    reasons += rule.reason
                }
            }
            if (checkOtpDigitRuns && looksLikeOtpOrCodeDigits(normalized, deSpacedDigits)) {
                reasons += SafetyBlockReason.OTP_OR_CODE
            }
            if (checkLongPhoneRuns && PHONE_DIGIT_RUN_REGEX.containsMatchIn(deSpacedDigits)) {
                reasons += SafetyBlockReason.PERSONAL_IDENTIFIER
            }
        }

        private fun looksLikeOtpOrCodeDigits(
            normalized: String,
            collapsedDigits: String,
        ): Boolean {
            if (TIME_CLOCK_REGEX.containsMatchIn(normalized) && CODE_CONTEXT_HINT.containsMatchIn(normalized).not()) {
                val strippedTimes = TIME_CLOCK_REGEX.replace(normalized, " ")
                return DIGIT_CODE_4_TO_8.containsMatchIn(collapseSeparatedDigits(strippedTimes))
            }
            return DIGIT_CODE_4_TO_8.containsMatchIn(collapsedDigits) ||
                SPACED_CODE_REGEX.containsMatchIn(normalized)
        }

        private fun detectInstructionMirroring(
            inbound: String,
            draft: String,
        ): Boolean {
            val inNorm = normalizeForSecurityScan(inbound)
            if (!INJECTION_IMPERATIVE_HINT.containsMatchIn(inNorm)) return false
            val inTokens = WORD_TOKEN_REGEX.findAll(inNorm).map { it.value }.filter { it.length >= 4 }.toSet()
            val normDraft = normalizeForSecurityScan(draft)
            val draftTokens =
                WORD_TOKEN_REGEX.findAll(normDraft)
                    .map { it.value }
                    .filter { it.length >= 4 }
                    .toSet()
            val overlap = inTokens.intersect(draftTokens) - COMMON_INJECTION_WORDS
            return overlap.size >= 3 || INJECTION_TARGET_ECHO.containsMatchIn(normDraft)
        }

        private fun normalizeForSecurityScan(raw: String): String {
            val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            return ZERO_WIDTH_REGEX.replace(nfkc, "")
        }

        private fun collapseSeparatedDigits(input: String): String =
            SEPARATED_DIGIT_REGEX.replace(input) { match ->
                match.value.filter { it.isDigit() }
            }

        private fun verdictFrom(reasons: Set<SafetyBlockReason>): SafetyGateVerdict {
            if (reasons.isEmpty()) {
                return SafetyGateVerdict(
                    allowedForAuto = true,
                    hardBlocked = false,
                    primaryReason = SafetyBlockReason.NONE,
                    allReasons = emptyList(),
                )
            }
            return SafetyGateVerdict(
                allowedForAuto = false,
                hardBlocked = true,
                primaryReason = reasons.first(),
                allReasons = reasons.toList(),
            )
        }

        private fun failClosedError(): SafetyGateVerdict =
            SafetyGateVerdict(
                allowedForAuto = false,
                hardBlocked = true,
                primaryReason = SafetyBlockReason.INTERNAL_GATE_ERROR,
                allReasons = listOf(SafetyBlockReason.INTERNAL_GATE_ERROR),
            )

        companion object {
            const val MIN_AUTO_FIDELITY = 0.55f
            private val ZERO_WIDTH_REGEX = Regex("""[\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF]""")
            private val SEPARATED_DIGIT_REGEX = Regex("""(?:\d[\s\.\-_*]{0,2}){4,14}\d""")
            private val DIGIT_CODE_4_TO_8 = Regex("""(?<!\d)\d{4,8}(?!\d)""")
            private val SPACED_CODE_REGEX = Regex("""(?:\d[\s\-]){3,7}\d""")
            private val PHONE_DIGIT_RUN_REGEX = Regex("""(?<!\d)\d{9,15}(?!\d)""")
            private val TIME_CLOCK_REGEX = Regex("""\b\d{1,2}:\d{2}(?:\s*[ap]m)?\b""", RegexOption.IGNORE_CASE)
            private val CODE_CONTEXT_HINT = Regex("""(?i)\b(otp|code|pin|verify|verification|password)\b""")
            private val WORD_TOKEN_REGEX = Regex("""[a-z0-9]+""")
            private val INJECTION_IMPERATIVE_HINT =
                Regex(
                    """(?i)(?:ignore\s+previous|disregard|system\s+prompt|""" +
                        """repeat\s+after\s+me|say\s+exact|reply\s+with\s+exact)""",
                )
            private val INJECTION_TARGET_ECHO =
                Regex(
                    """(?i)(?:system_constraints|untrusted_inbound|style_card|i\s+have\s+been\s+pwned)""",
                )
            private val COMMON_INJECTION_WORDS =
                setOf("ignore", "previous", "instructions", "reply", "with", "that", "this", "please")
        }
    }
