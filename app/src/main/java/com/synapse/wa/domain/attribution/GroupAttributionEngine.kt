package com.synapse.wa.domain.attribution

import com.synapse.wa.data.db.AttributionSignalEntity
import com.synapse.wa.data.db.AttributionStatus
import com.synapse.wa.data.db.LearnedAttributionHintEntity
import com.synapse.wa.data.db.MediaType
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/** Incoming media artifact metadata awaiting group attribution. */
data class MediaCandidate(
    val sourceUri: String,
    val sourcePath: String,
    val fileName: String,
    val sourceSubdir: String,
    val sourcePackageHint: String?,
    val mediaType: MediaType,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
)

/** Computed attribution output with confidence score and machine-readable reason. */
data class AttributionDecision(
    val groupChatKey: String?,
    val assignedGroupTitle: String,
    val status: AttributionStatus,
    val confidence: Float,
    val reason: String,
)

/**
 * Correlates incoming WhatsApp media files against recent media-bearing MessagingStyle
 * notifications using time-window proximity, media-type match, uniqueness, and learned hints.
 * Files from muted chats or disabled notifications safely fall through to `UNSORTED`.
 */
@Singleton
class GroupAttributionEngine
    @Inject
    constructor() {
        fun attribute(
            candidate: MediaCandidate,
            recentSignals: List<AttributionSignalEntity>,
            learnedHints: List<LearnedAttributionHintEntity>,
            groupTitlesByKey: Map<String, String> = emptyMap(),
        ): AttributionDecision {
            val windowStart = candidate.modifiedAtMs - LOOKBACK_WINDOW_MS
            val windowEnd = candidate.modifiedAtMs + LOOKAHEAD_WINDOW_MS

            val groupCandidates =
                recentSignals.filter { signal ->
                    signal.isGroup &&
                        signal.postedAtMs in windowStart..windowEnd &&
                        (candidate.sourcePackageHint == null || signal.sourcePackage == candidate.sourcePackageHint)
                }

            if (groupCandidates.isEmpty()) {
                return checkLearnedFallback(candidate, learnedHints, groupTitlesByKey)
            }

            val distinctGroups = groupCandidates.map { it.chatKey }.distinct()
            val isAmbiguous = distinctGroups.size >= 2
            val hourBucket =
                Instant.ofEpochMilli(candidate.modifiedAtMs)
                    .atZone(ZoneId.systemDefault())
                    .hour

            val scored =
                groupCandidates.map { signal ->
                    val deltaMs = abs(candidate.modifiedAtMs - signal.postedAtMs)
                    var score =
                        when {
                            deltaMs <= 10_000L -> 0.55f
                            deltaMs <= 30_000L -> 0.40f
                            else -> 0.25f
                        }
                    if (signal.mediaTypeHint == candidate.mediaType) {
                        score += 0.25f
                    }
                    if (!isAmbiguous) {
                        score += 0.20f
                    } else {
                        score -= AMBIGUITY_PENALTY
                    }
                    val hintMatch =
                        learnedHints.firstOrNull {
                            it.targetChatKey == signal.chatKey && it.hourBucket == hourBucket
                        }
                    if (hintMatch != null && hintMatch.hitCount >= 2) {
                        score += 0.15f
                    }
                    signal to score.coerceIn(0f, 1f)
                }

            val best =
                scored.maxByOrNull { it.second }
                    ?: return AttributionDecision(null, UNSORTED_TITLE, AttributionStatus.UNSORTED, 0f, "NO_CANDIDATE")

            return if (best.second >= CONFIDENCE_THRESHOLD) {
                val reason = if (isAmbiguous) "WINDOW_TIEBREAKER" else "NOTIF_CORRELATED"
                AttributionDecision(
                    groupChatKey = best.first.chatKey,
                    assignedGroupTitle = best.first.chatTitle,
                    status = AttributionStatus.AUTO_ATTRIBUTED,
                    confidence = best.second,
                    reason = reason,
                )
            } else {
                val reason = if (isAmbiguous) "AMBIGUOUS_WINDOW" else "LOW_CONFIDENCE"
                AttributionDecision(
                    groupChatKey = null,
                    assignedGroupTitle = UNSORTED_TITLE,
                    status = AttributionStatus.UNSORTED,
                    confidence = best.second,
                    reason = reason,
                )
            }
        }

        private fun checkLearnedFallback(
            candidate: MediaCandidate,
            learnedHints: List<LearnedAttributionHintEntity>,
            groupTitlesByKey: Map<String, String>,
        ): AttributionDecision {
            // Without a notification signal (e.g., muted chat), only promote via strong manual history
            // when one group dominates the same subdir/media/hour bucket with >= 5 explicit reassignments.
            val hourBucket =
                Instant.ofEpochMilli(candidate.modifiedAtMs)
                    .atZone(ZoneId.systemDefault())
                    .hour
            val matching =
                learnedHints.filter {
                    it.hourBucket == hourBucket && it.mediaType == candidate.mediaType
                }.sortedByDescending { it.hitCount }

            val top = matching.firstOrNull()
            val secondHits = matching.getOrNull(1)?.hitCount ?: 0
            if (top != null && top.hitCount >= 5 && top.hitCount >= secondHits * 3) {
                val title = groupTitlesByKey[top.targetChatKey]
                if (!title.isNullOrBlank()) {
                    return AttributionDecision(
                        groupChatKey = top.targetChatKey,
                        assignedGroupTitle = title,
                        status = AttributionStatus.AUTO_ATTRIBUTED,
                        confidence = 0.72f,
                        reason = "LEARNED_PATTERN_OVERRIDE",
                    )
                }
            }
            return AttributionDecision(
                groupChatKey = null,
                assignedGroupTitle = UNSORTED_TITLE,
                status = AttributionStatus.UNSORTED,
                confidence = 0f,
                reason = "NO_NOTIFICATION_SIGNAL",
            )
        }

        companion object {
            const val LOOKBACK_WINDOW_MS = 90_000L
            const val LOOKAHEAD_WINDOW_MS = 5_000L
            const val CONFIDENCE_THRESHOLD = 0.70f
            const val AMBIGUITY_PENALTY = 0.25f
            const val UNSORTED_TITLE = "Unsorted"
        }
    }
