package com.synapse.wa.brain

import com.synapse.wa.data.prefs.SynapsePreferences
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Deterministic, ultra-fast offline intent planner converting natural-language or voice
 * instructions into inspectable, permission-gated [BrainPlan] steps with zero cloud calls.
 */
@Singleton
class BrainPlanner
    @Inject
    constructor() {
        @Volatile
        private var lastPendingPlan: BrainPlan? = null

        /** Stores or clears the active pending plan used for multi-turn voice confirmations. */
        fun rememberPendingPlan(plan: BrainPlan?) {
            lastPendingPlan = plan?.takeIf { it.actions.isNotEmpty() }
        }

        /** Resolves a turn against [pendingPlan] (or the last remembered plan) for multi-turn replies. */
        fun resolveTurn(
            rawInstruction: String,
            pendingPlan: BrainPlan? = lastPendingPlan,
        ): BrainTurnResult? {
            val startNanos = System.nanoTime()
            val trimmed = rawInstruction.trim()
            if (trimmed.isEmpty()) return null

            val followUp = if (pendingPlan != null) classifyFollowUp(trimmed) else null
            if (followUp != null && pendingPlan != null) {
                lastPendingPlan = null
                val elapsedMs = elapsedMillis(startNanos)
                return when (followUp) {
                    FollowUpIntent.APPROVE -> BrainTurnResult.ApprovePending(pendingPlan.id, elapsedMs)
                    FollowUpIntent.CANCEL -> BrainTurnResult.CancelPending(pendingPlan.id, elapsedMs)
                }
            }

            val plan = buildPlanInternal(trimmed, startNanos)
            return BrainTurnResult.NewPlan(plan)
        }

        /** Parses a standalone instruction into an inspectable [BrainPlan], or null if blank. */
        fun buildPlan(rawInstruction: String): BrainPlan? {
            val startNanos = System.nanoTime()
            val trimmed = rawInstruction.trim()
            if (trimmed.isEmpty()) return null
            return buildPlanInternal(trimmed, startNanos)
        }

        /** Classifies short conversational follow-up replies like "yes", "do it", or "cancel". */
        fun classifyFollowUp(rawInstruction: String): FollowUpIntent? {
            val normalized = normalizeShortPhrase(rawInstruction)
            return when {
                normalized in APPROVE_PHRASES -> FollowUpIntent.APPROVE
                normalized in CANCEL_PHRASES -> FollowUpIntent.CANCEL
                else -> null
            }
        }

        private fun buildPlanInternal(
            trimmed: String,
            startNanos: Long,
        ): BrainPlan {
            val lower = trimmed.lowercase()
            val actions = mutableListOf<PlannedAction>()

            val handledBubble = extractBubbleAction(lower, actions)
            extractStatusAction(lower, actions)
            extractReconcileAction(lower, actions)
            val extractedChatTitles =
                if (!handledBubble) {
                    extractNamedDeleteActions(trimmed, lower, actions)
                } else {
                    emptyList()
                }
            val textForGlobalRules = stripExtractedTitles(lower, extractedChatTitles)
            extractSpamOrStaleAction(textForGlobalRules, actions)
            extractModeAndLimitActions(lower, actions)
            extractStyleTwinActions(lower, actions)

            if (actions.isEmpty()) {
                return buildConversationalOrFallbackPlan(trimmed, lower, elapsedMillis(startNanos))
            }

            val requiresDock =
                actions.any {
                    it is PlannedAction.QueueNamedChatsForDeletion ||
                        it is PlannedAction.EvaluateCleanupRules
                }
            if (actions.any { it is PlannedAction.QueueNamedChatsForDeletion }) {
                actions += PlannedAction.OpenCleanupDock
            }
            val highestRisk = actions.maxOf { it.risk }
            val plan =
                BrainPlan(
                    id = UUID.randomUUID().toString(),
                    instruction = trimmed,
                    summary = buildPlanSummary(actions.size, highestRisk),
                    actions = actions,
                    highestRisk = highestRisk,
                    requiresDockHold = requiresDock,
                    planningLatencyMs = elapsedMillis(startNanos),
                )
            rememberPendingPlan(plan)
            return plan
        }

        private fun buildConversationalOrFallbackPlan(
            trimmed: String,
            lower: String,
            latencyMs: Long,
        ): BrainPlan {
            val normalized = normalizeShortPhrase(lower)
            val reply =
                when {
                    isGreeting(normalized) ->
                        "Hey! I'm Synapse Brain — 100% offline on your device. " +
                            "Ask me to check status, find spam or OTP chats, sort media, " +
                            "show the WhatsApp bubble, or say \"what can you do\"."
                    isThanks(normalized) ->
                        "Anytime! I'm right here on-device whenever you need a quick cleanup or status check."
                    isHelpQuery(lower) ->
                        "I run 100% offline on your phone (zero cloud calls). Here's what I can plan:\n" +
                            "• Delete chats safely (e.g. Delete \"Promo Bot\") via Cleanup Dock\n" +
                            "• Find spam, promotions, OTPs, or inactive chats (> 30 days)\n" +
                            "• Sort WhatsApp media or switch Copy vs Move mode\n" +
                            "• Show storage status or toggle the Floating WhatsApp Bubble\n" +
                            "• After I show a plan, just say \"yes\" to run or \"cancel\" to dismiss."
                    isPrivacyQuery(lower) ->
                        "Everything runs locally on-device with zero internet calls. " +
                            "Nothing leaves your phone, and deletions always require your 1.2s hold in Cleanup Dock."
                    else ->
                        "I didn't match that to a local action yet. Try naming chats in quotes " +
                            "(e.g. Delete \"Spam Alerts\"), asking for status, finding spam or OTP chats, " +
                            "sorting media, toggling the bubble, or saying \"help\"."
                }
            val isConversational =
                isGreeting(normalized) || isThanks(normalized) || isHelpQuery(lower) || isPrivacyQuery(lower)
            return BrainPlan(
                id = UUID.randomUUID().toString(),
                instruction = trimmed,
                summary = reply,
                actions = emptyList(),
                highestRisk = BrainRiskLevel.SAFE,
                requiresDockHold = false,
                planningLatencyMs = latencyMs,
                isConversational = isConversational,
            )
        }

        private fun buildPlanSummary(
            actionCount: Int,
            highestRisk: BrainRiskLevel,
        ): String =
            when (highestRisk) {
                BrainRiskLevel.DESTRUCTIVE ->
                    "Ready with $actionCount step(s). Chats will be queued safely in Cleanup Dock — " +
                        "nothing is deleted inside WhatsApp until you hold 1.2s. Say \"yes\" or tap Approve."
                BrainRiskLevel.REVIEW ->
                    "Ready with $actionCount step(s) for review before applying. Say \"yes\" or tap Approve."
                BrainRiskLevel.SAFE ->
                    "Ready with $actionCount safe local step(s). Say \"yes\" or tap Approve & Run."
            }

        private fun extractBubbleAction(
            lower: String,
            out: MutableList<PlannedAction>,
        ): Boolean =
            when {
                BUBBLE_HIDE_PHRASES.any { lower.contains(it) } -> {
                    out += PlannedAction.SetFloatingBubble(enabled = false)
                    true
                }
                BUBBLE_SHOW_PHRASES.any { lower.contains(it) } -> {
                    out += PlannedAction.SetFloatingBubble(enabled = true)
                    true
                }
                else -> false
            }

        private fun extractStatusAction(
            lower: String,
            out: MutableList<PlannedAction>,
        ) {
            if (STATUS_KEYWORDS.any { lower.contains(it) }) {
                out += PlannedAction.ShowStatusSummary
            }
        }

        private fun extractReconcileAction(
            lower: String,
            out: MutableList<PlannedAction>,
        ) {
            if (MEDIA_KEYWORDS.any { lower.contains(it) }) {
                out += PlannedAction.ReconcileMedia
            }
        }

        private fun extractSpamOrStaleAction(
            lower: String,
            out: MutableList<PlannedAction>,
        ) {
            val asksSpam = SPAM_KEYWORDS.any { lower.contains(it) }
            val asksStale = STALE_KEYWORDS.any { lower.contains(it) }
            if (asksSpam || asksStale) {
                out += PlannedAction.EvaluateCleanupRules(staleDaysHint = parseStaleDaysHint(lower))
            }
        }

        private fun parseStaleDaysHint(lower: String): Int? {
            DAYS_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
            WEEKS_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it * DAYS_PER_WEEK }
            MONTHS_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it * DAYS_PER_MONTH }
            return null
        }

        private fun stripExtractedTitles(
            lower: String,
            titles: List<String>,
        ): String {
            var scrubbed = lower
            for (title in titles) {
                scrubbed = scrubbed.replace(title.lowercase(), " ")
            }
            return scrubbed
        }

        private fun extractNamedDeleteActions(
            raw: String,
            lower: String,
            out: MutableList<PlannedAction>,
        ): List<String> {
            val hasDeleteVerb = DELETE_VERBS.any { lower.contains(it) }
            if (!hasDeleteVerb) return emptyList()

            val quoted = QUOTED_CHAT_REGEX.findAll(raw).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }
            val names = quoted.toMutableList()

            if (names.isEmpty()) {
                val match = NAMED_CHAT_REGEX.find(raw)
                val captured = match?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (captured.isNotEmpty()) {
                    captured
                        .split(LIST_SPLIT_REGEX)
                        .map { it.trim().trim('"', '\'', '.', ' ') }
                        .filter { it.length >= 2 && it.lowercase() !in STOP_WORDS }
                        .forEach { names += it }
                }
            }

            val deduped = names.distinctBy { it.lowercase() }.take(MAX_QUEUED_CHATS)
            if (deduped.isNotEmpty()) {
                val isGroup = lower.contains("group")
                out += PlannedAction.QueueNamedChatsForDeletion(chatTitles = deduped, isGroup = isGroup)
            }
            return deduped
        }

        private fun extractModeAndLimitActions(
            lower: String,
            out: MutableList<PlannedAction>,
        ) {
            when {
                COPY_MODE_PHRASES.any { lower.contains(it) } -> out += PlannedAction.SetMoveMode(enabled = false)
                MOVE_MODE_PHRASES.any { lower.contains(it) } -> out += PlannedAction.SetMoveMode(enabled = true)
            }
            when {
                DRY_RUN_ON_PHRASES.any { lower.contains(it) } -> out += PlannedAction.SetDryRun(enabled = true)
                DRY_RUN_OFF_PHRASES.any { lower.contains(it) } -> out += PlannedAction.SetDryRun(enabled = false)
            }
            MAX_CHATS_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { rawLimit ->
                val clamped =
                    rawLimit.coerceIn(
                        SynapsePreferences.MIN_CHATS_PER_RUN,
                        SynapsePreferences.HARD_MAX_CHATS_PER_RUN,
                    )
                out += PlannedAction.SetMaxChatsPerRun(clamped)
            }
        }

        private fun extractStyleTwinActions(
            lower: String,
            out: MutableList<PlannedAction>,
        ) {
            val mentionsTwin = lower.contains("twin") || lower.contains("reply") || lower.contains("auto reply")
            if (!mentionsTwin) return
            when {
                lower.contains("pause") || lower.contains("stop") || lower.contains("disable") ->
                    out += PlannedAction.SetStyleTwinPaused(paused = true)
                lower.contains("resume") || lower.contains("unpause") || lower.contains("enable") ->
                    out += PlannedAction.SetStyleTwinPaused(paused = false)
            }
        }

        private fun isGreeting(normalized: String): Boolean = normalized in GREETING_PHRASES

        private fun isThanks(normalized: String): Boolean = normalized in THANKS_PHRASES

        private fun isHelpQuery(lower: String): Boolean = HELP_PHRASES.any { lower.contains(it) }

        private fun isPrivacyQuery(lower: String): Boolean = PRIVACY_PHRASES.any { lower.contains(it) }

        private fun normalizeShortPhrase(raw: String): String =
            raw.trim().lowercase().replace(PUNCTUATION_REGEX, "").replace(WHITESPACE_REGEX, " ")

        private fun elapsedMillis(startNanos: Long): Long =
            ((System.nanoTime() - startNanos) / NANOS_PER_MS).coerceAtLeast(0L)

        companion object {
            private const val MAX_QUEUED_CHATS = 25
            private const val NANOS_PER_MS = 1_000_000L
            private const val DAYS_PER_WEEK = 7
            private const val DAYS_PER_MONTH = 30

            private val STATUS_KEYWORDS =
                listOf("status", "summary", "report", "how much", "overview", "stats", "storage", "space used")
            private val MEDIA_KEYWORDS =
                listOf("sort", "reconcile", "organize", "scan media", "media", "photos", "images", "videos")
            private val SPAM_KEYWORDS =
                listOf(
                    "spam",
                    "promo",
                    "promotion",
                    "otp",
                    "verification code",
                    "ads",
                    "ad ",
                    "offer",
                    "marketing",
                    "unwanted",
                    "junk",
                    "messy",
                    "clutter",
                )
            private val STALE_KEYWORDS =
                listOf("inactive", "stale", "old chat", "older than", "unused", "quiet chat", "dead group")
            private val DELETE_VERBS = listOf("delete", "remove", "clean", "clear", "purge", "queue")
            private val BUBBLE_SHOW_PHRASES =
                listOf(
                    "show bubble",
                    "turn on bubble",
                    "enable bubble",
                    "open bubble",
                    "start bubble",
                    "float over whatsapp",
                    "floating bubble",
                    "bubble on",
                )
            private val BUBBLE_HIDE_PHRASES =
                listOf(
                    "hide bubble",
                    "turn off bubble",
                    "disable bubble",
                    "close bubble",
                    "stop bubble",
                    "bubble off",
                    "remove bubble",
                )
            private val COPY_MODE_PHRASES =
                listOf("copy mode", "safe copy", "safe mode", "switch to copy", "keep original")
            private val MOVE_MODE_PHRASES = listOf("move mode", "switch to move")
            private val DRY_RUN_ON_PHRASES = listOf("dry run on", "enable dry run", "turn on dry run")
            private val DRY_RUN_OFF_PHRASES = listOf("dry run off", "disable dry run", "turn off dry run")
            private val APPROVE_PHRASES =
                setOf(
                    "yes",
                    "yep",
                    "yeah",
                    "yup",
                    "sure",
                    "ok",
                    "okay",
                    "do it",
                    "go ahead",
                    "run it",
                    "approve",
                    "confirm",
                    "proceed",
                    "apply",
                    "execute",
                    "sounds good",
                    "yes please",
                )
            private val CANCEL_PHRASES =
                setOf(
                    "no",
                    "nope",
                    "nah",
                    "cancel",
                    "stop",
                    "never mind",
                    "nevermind",
                    "dismiss",
                    "abort",
                    "skip",
                    "dont",
                    "no thanks",
                    "forget it",
                )
            private val GREETING_PHRASES =
                setOf("hi", "hello", "hey", "yo", "sup", "good morning", "good afternoon", "good evening")
            private val THANKS_PHRASES = setOf("thanks", "thank you", "thx", "awesome", "cool", "nice", "great")
            private val HELP_PHRASES =
                listOf("what can you do", "help", "capabilities", "commands", "how do you work", "who are you")
            private val PRIVACY_PHRASES =
                listOf("are you offline", "offline", "privacy", "cloud", "send my data")
            private val STOP_WORDS =
                setOf(
                    "spam",
                    "ads",
                    "ad",
                    "promo",
                    "promos",
                    "promotion",
                    "promotions",
                    "otp",
                    "unwanted",
                    "junk",
                    "messy",
                    "old",
                    "inactive",
                    "stale",
                    "my",
                    "all",
                    "the",
                    "chats",
                    "chat",
                    "with",
                    "whatsapp",
                    "media",
                    "photos",
                    "for",
                    "me",
                    "bubble",
                )
            private val QUOTED_CHAT_REGEX = Regex(""""([^"]+)"""")
            private val NAMED_CHAT_REGEX =
                Regex(
                    "(?i)(?:delete|remove|clear|clean\\s+up|queue)\\s+(?:the\\s+)?(?:chats?|groups?)\\s+" +
                        "(?:named|called|with)?\\s*(.+?)" +
                        "(?:\\s+and\\s+(?:turn|switch|set|sort|pause|resume)\\b|\$)",
                )
            private val LIST_SPLIT_REGEX = Regex("""(?i)\s*(?:,|\band\b)\s*""")
            private val DAYS_REGEX = Regex("""(\d{1,3})\s*(?:day|days|d)\b""")
            private val WEEKS_REGEX = Regex("""(\d{1,2})\s*(?:week|weeks|wk|wks)\b""")
            private val MONTHS_REGEX = Regex("""(\d{1,2})\s*(?:month|months|mo)\b""")
            private val MAX_CHATS_REGEX = Regex("""(?i)(?:max|cap|limit)\s*(?:to\s*)?(\d{1,2})\s*chats?""")
            private val PUNCTUATION_REGEX = Regex("""[^a-z0-9\s]""")
            private val WHITESPACE_REGEX = Regex("""\s+""")
        }
    }

/** Short follow-up confirmation intents recognized for multi-turn plan replies. */
enum class FollowUpIntent {
    APPROVE,
    CANCEL,
}
