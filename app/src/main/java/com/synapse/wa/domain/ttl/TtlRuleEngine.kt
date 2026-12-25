package com.synapse.wa.domain.ttl

import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.JunkQueueDao
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.RulesDao
import com.synapse.wa.data.db.TriggerSource
import com.synapse.wa.data.db.TtlTargetType
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.temporal.ChronoUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Evaluates user-configured TTL retention rules against tracked chats using an injectable [TimeProvider].
 * Strictly outputs `PENDING` candidates to `junk_queue`; never triggers deletion.
 */
@Singleton
class TtlRuleEngine
    @Inject
    constructor(
        private val timeProvider: TimeProvider,
        private val dispatchers: DispatcherProvider,
        private val rulesDao: RulesDao,
        private val chatDao: ChatDao,
        private val junkQueueDao: JunkQueueDao,
    ) {
        /**
         * Evaluates enabled TTL rules at current clock instant and returns number of new queue items added.
         */
        suspend fun evaluate(): AppResult<Int> =
            withContext(dispatchers.default) {
                val nowInstant = Instant.now(timeProvider.clock)
                val nowMs = nowInstant.toEpochMilli()
                val enabledRules = rulesDao.getEnabledTtlRules()
                var newlyQueued = 0

                for (rule in enabledRules) {
                    if (rule.retentionDays <= 0) continue
                    // Use ChronoUnit.DAYS in UTC instant math so DST transitions never shorten retention windows by 1h.
                    val cutoffMs = nowInstant.minus(rule.retentionDays.toLong(), ChronoUnit.DAYS).toEpochMilli()
                    newlyQueued += evaluateRule(rule, cutoffMs, nowMs)
                }
                AppResult.Success(newlyQueued)
            }

        private suspend fun evaluateRule(
            rule: com.synapse.wa.data.db.TtlRuleEntity,
            cutoffMs: Long,
            nowMs: Long,
        ): Int {
            val staleChats =
                chatDao.findInactiveDms(
                    cutoffMs = cutoffMs,
                    excludeAllowlisted = rule.excludeAllowlisted,
                    excludePinned = rule.excludePinned,
                )
            val eligibleChats = staleChats.filter { it.lastActiveAtMs <= nowMs }
            val activeByChatKey =
                if (rule.targetType == TtlTargetType.PROMO_FLAGGED && eligibleChats.isNotEmpty()) {
                    eligibleChats
                        .map { it.chatKey }
                        .distinct()
                        .chunked(SQLITE_BATCH_SIZE)
                        .flatMap { junkQueueDao.findActiveByChatKeys(it) }
                        .associateBy { it.chatKey }
                } else {
                    emptyMap()
                }
            var added = 0
            for (chat in eligibleChats) {
                // Guard against manual clock rollbacks where lastActiveAtMs > nowMs
                if (tryQueueChatForRule(rule, chat, nowMs, activeByChatKey[chat.chatKey])) {
                    added++
                }
            }
            return added
        }

        private suspend fun tryQueueChatForRule(
            rule: com.synapse.wa.data.db.TtlRuleEntity,
            chat: com.synapse.wa.data.db.ChatEntity,
            nowMs: Long,
            existingActive: JunkQueueEntity?,
        ): Boolean {
            val triggerSource: TriggerSource
            val priorityScore: Float
            when (rule.targetType) {
                TtlTargetType.INACTIVE_DM -> {
                    triggerSource = TriggerSource.TTL_INACTIVE_DM
                    priorityScore = TTL_DEFAULT_PRIORITY_SCORE
                }
                TtlTargetType.PROMO_FLAGGED -> {
                    val skipExistingSpam =
                        existingActive != null && existingActive.triggerSource == TriggerSource.SPAM_CLASSIFIER
                    if (skipExistingSpam || existingActive != null || !chat.normalizedTitle.looksPromotionalHeader()) {
                        return false
                    }
                    triggerSource = TriggerSource.TTL_PROMO
                    priorityScore = TTL_PROMO_PRIORITY_SCORE
                }
            }
            return junkQueueDao.enqueueIfAbsent(
                JunkQueueEntity(
                    chatKey = chat.chatKey,
                    sourcePackage = chat.sourcePackage,
                    chatTitleSnapshot = chat.displayTitle,
                    isGroup = chat.isGroup,
                    status = JunkStatus.PENDING,
                    matchedRuleId = rule.ruleId,
                    matchedRuleLabel = rule.name,
                    spamScore = priorityScore,
                    triggerSource = triggerSource,
                    lastMessageTimestampMs = chat.lastActiveAtMs,
                    queuedAtMs = nowMs,
                    updatedAtMs = nowMs,
                ),
            )
        }

        private fun String.looksPromotionalHeader(): Boolean = PROMO_TITLE_REGEX.containsMatchIn(this)

        companion object {
            private const val TTL_DEFAULT_PRIORITY_SCORE = 0.50f
            private const val TTL_PROMO_PRIORITY_SCORE = 0.70f
            private const val SQLITE_BATCH_SIZE = 900
            private val PROMO_TITLE_REGEX =
                Regex(
                    """\b(promo|offers|deals|store|mart|shop|official|alerts|updates)\b""",
                    RegexOption.IGNORE_CASE,
                )
        }
    }
