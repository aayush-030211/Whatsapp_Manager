package com.synapse.wa.brain

import com.synapse.wa.data.prefs.SynapsePreferences
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Deterministic, offline-first natural-language planner converting user instructions
 * into inspectable, permission-gated [BrainPlan] steps without any network access.
 */
@Singleton
class BrainPlanner
    @Inject
    constructor() {
        fun buildPlan(rawInstruction: String): BrainPlan? {
            val trimmed = rawInstruction.trim()
            if (trimmed.isEmpty()) return null

            val lower = trimmed.lowercase()
            val actions = mutableListOf<PlannedAction>()

            extractStatusAction(lower, actions)
            extractReconcileAction(lower, actions)
            extractNamedDeleteActions(trimmed, lower, actions)
            extractSpamOrStaleAction(lower, actions)
            extractModeAndLimitActions(lower, actions)
            extractStyleTwinActions(lower, actions)

            if (actions.isEmpty()) {
                return BrainPlan(
                    id = UUID.randomUUID().toString(),
                    instruction = trimmed,
                    summary =
                        "I couldn't map that to a safe task yet. Try naming chats in quotes " +
                            "(e.g. Delete \"Spam Alerts\"), asking for status, sorting media, " +
                            "finding spam/inactive chats, switching copy/move mode, or pausing Style Twin.",
                    actions = emptyList(),
                    highestRisk = BrainRiskLevel.SAFE,
                    requiresDockHold = false,
                )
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
            val summary =
                when (highestRisk) {
                    BrainRiskLevel.DESTRUCTIVE ->
                        "Prepared ${actions.size} step(s). Chats will be queued safely in Cleanup Dock — " +
                            "nothing is deleted inside WhatsApp until you hold to confirm."
                    BrainRiskLevel.REVIEW ->
                        "Prepared ${actions.size} step(s) requiring review before applying."
                    BrainRiskLevel.SAFE ->
                        "Prepared ${actions.size} safe local step(s). Tap APPROVE & RUN to execute."
                }
            return BrainPlan(
                id = UUID.randomUUID().toString(),
                instruction = trimmed,
                summary = summary,
                actions = actions,
                highestRisk = highestRisk,
                requiresDockHold = requiresDock,
            )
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
                val days = DAYS_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
                out += PlannedAction.EvaluateCleanupRules(staleDaysHint = days)
            }
        }

        private fun extractNamedDeleteActions(
            raw: String,
            lower: String,
            out: MutableList<PlannedAction>,
        ) {
            val hasDeleteVerb = DELETE_VERBS.any { lower.contains(it) }
            if (!hasDeleteVerb) return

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
        }

        private fun extractModeAndLimitActions(
            lower: String,
            out: MutableList<PlannedAction>,
        ) {
            when {
                lower.contains("copy mode") || lower.contains("switch to copy") || lower.contains("keep original") ->
                    out += PlannedAction.SetMoveMode(enabled = false)
                lower.contains("move mode") || lower.contains("switch to move") ->
                    out += PlannedAction.SetMoveMode(enabled = true)
            }
            when {
                lower.contains("dry run on") || lower.contains("enable dry run") || lower.contains("turn on dry run") ->
                    out += PlannedAction.SetDryRun(enabled = true)
                lower.contains("dry run off") ||
                    lower.contains("disable dry run") ||
                    lower.contains("turn off dry run") ->
                    out += PlannedAction.SetDryRun(enabled = false)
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

        companion object {
            private const val MAX_QUEUED_CHATS = 25
            private val STATUS_KEYWORDS = listOf("status", "summary", "report", "how much", "overview", "stats")
            private val MEDIA_KEYWORDS = listOf("sort", "reconcile", "organize", "media", "photos", "images", "videos")
            private val SPAM_KEYWORDS = listOf("spam", "promo", "ads", "ad ", "unwanted", "junk", "messy")
            private val STALE_KEYWORDS = listOf("inactive", "stale", "old chat", "older than", "unused")
            private val DELETE_VERBS = listOf("delete", "remove", "clean", "clear", "purge", "queue")
            private val STOP_WORDS =
                setOf(
                    "spam",
                    "ads",
                    "ad",
                    "promo",
                    "promos",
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
                    "whatsapp",
                    "media",
                    "photos",
                    "for",
                    "me",
                )
            private val QUOTED_CHAT_REGEX = Regex(""""([^"]+)"""")
            private val NAMED_CHAT_REGEX =
                Regex(
                    "(?i)(?:delete|remove|queue)\\s+(?:the\\s+)?(?:chats?|groups?)\\s+(?:named|called)?\\s*" +
                        "(.+?)(?:\\s+and\\s+(?:turn|switch|set|sort|pause|resume)\\b|\$)",
                )
            private val LIST_SPLIT_REGEX = Regex("""(?i)\s*(?:,|\band\b)\s*""")
            private val DAYS_REGEX = Regex("""(\d{1,3})\s*(?:day|days|d)\b""")
            private val MAX_CHATS_REGEX = Regex("""(?i)(?:max|cap|limit)\s*(?:to\s*)?(\d{1,2})\s*chats?""")
        }
    }
