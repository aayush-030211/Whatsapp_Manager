package com.synapse.wa.brain

import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.JunkQueueDao
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.TriggerSource
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.data.repository.SynapseRepository
import com.synapse.wa.data.storage.StorageSorter
import com.synapse.wa.domain.ttl.TtlRuleEngine
import com.synapse.wa.service.permission.PermissionManager
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import kotlinx.coroutines.flow.first
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of executing an approved [BrainPlan]. */
data class BrainExecutionOutcome(
    val succeeded: Boolean,
    val logLines: List<String>,
    val openCleanupDock: Boolean = false,
    val floatingBubbleRequest: Boolean? = null,
)

/**
 * Executes approved [BrainPlan] tasks safely using existing Synapse.WA domain engines.
 * Never bypasses `CleanupConfirmationGate` or `ConfirmToken` for real WhatsApp deletions.
 */
@Singleton
class BrainExecutor
    @Inject
    constructor(
        private val repository: SynapseRepository,
        private val chatDao: ChatDao,
        private val junkQueueDao: JunkQueueDao,
        private val storageSorter: StorageSorter,
        private val ttlRuleEngine: TtlRuleEngine,
        private val preferencesDataStore: SynapsePreferencesDataStore,
        private val consentRepository: ConsentRepository,
        private val permissionManager: PermissionManager,
        private val timeProvider: TimeProvider,
    ) {
        suspend fun execute(plan: BrainPlan): BrainExecutionOutcome {
            val logs = mutableListOf<String>()
            var allOk = true
            var openDock = false
            var bubbleRequest: Boolean? = null

            for (action in plan.actions) {
                when (action) {
                    PlannedAction.ShowStatusSummary -> logs += buildStatusSummary()
                    PlannedAction.ReconcileMedia -> {
                        val (ok, msg) = runReconcile()
                        allOk = allOk && ok
                        logs += msg
                    }
                    is PlannedAction.EvaluateCleanupRules -> {
                        val (ok, msg) = runRuleEvaluation(action.staleDaysHint)
                        allOk = allOk && ok
                        logs += msg
                        if (ok) openDock = true
                    }
                    is PlannedAction.QueueNamedChatsForDeletion -> {
                        logs += queueNamedChats(action.chatTitles, action.isGroup)
                        openDock = true
                    }
                    is PlannedAction.SetDryRun -> {
                        preferencesDataStore.setDryRunDefault(action.enabled)
                        logs += "OK: Dry Run set to ${if (action.enabled) "ON" else "OFF"}"
                    }
                    is PlannedAction.SetMoveMode -> {
                        preferencesDataStore.setMoveModeEnabled(action.enabled)
                        logs +=
                            if (action.enabled) {
                                "OK: Move Mode enabled (originals removed after verify)"
                            } else {
                                "OK: Copy Mode enabled (WhatsApp originals kept safe)"
                            }
                    }
                    is PlannedAction.SetStyleTwinPaused -> {
                        consentRepository.setGlobalPause(action.paused)
                        logs += "OK: Style Twin ${if (action.paused) "PAUSED" else "RESUMED"}"
                    }
                    is PlannedAction.SetMaxChatsPerRun -> {
                        preferencesDataStore.setMaxChatsPerRun(action.limit)
                        logs += "OK: Max chats per run set to ${action.limit}"
                    }
                    is PlannedAction.SetFloatingBubble -> {
                        bubbleRequest = action.enabled
                        logs +=
                            if (action.enabled) {
                                "OK: Turning on the Floating WhatsApp Bubble (grant overlay permission if prompted)"
                            } else {
                                "OK: Hiding the Floating WhatsApp Bubble"
                            }
                    }
                    PlannedAction.OpenCleanupDock -> {
                        openDock = true
                        logs += "READY: Open Cleanup Dock and hold 1.2s to confirm deletion in WhatsApp"
                    }
                }
            }
            return BrainExecutionOutcome(
                succeeded = allOk,
                logLines = logs,
                openCleanupDock = openDock,
                floatingBubbleRequest = bubbleRequest,
            )
        }

        private suspend fun buildStatusSummary(): String {
            permissionManager.refresh()
            val stats = repository.observeStorageStats().first()
            val ads = repository.observeAdsFlaggedCount().first()
            val pending = repository.observePendingDeletionCount().first()
            val prefs = preferencesDataStore.preferencesFlow.first()
            val perms = permissionManager.snapshot.value
            val savedMb = (stats.dedupedBytes + stats.freedBytes) / BYTES_PER_MB
            val mode = if (prefs.moveModeEnabled) "Move" else "Copy"
            val dryRun = if (prefs.dryRunDefault) "Dry Run" else "Live"
            return "STATUS: ${savedMb}MB saved · ${stats.totalVerifiedFiles} files · " +
                "$ads ads · $pending pending · $mode · $dryRun · " +
                "Storage=${if (perms.isStorageReady) "Ready" else "Off"} · " +
                "A11y=${if (perms.hasAccessibilityEnabled) "Ready" else "Off"}"
        }

        private suspend fun runReconcile(): Pair<Boolean, String> =
            when (val res = storageSorter.reconcileAll()) {
                is AppResult.Success -> {
                    val s = res.value
                    true to
                        "OK: Sorted scanned=${s.scannedCount}, sorted=${s.sortedCount}, " +
                        "deduped=${s.dedupedCount}, unsorted=${s.unsortedCount}"
                }
                is AppResult.Failure -> false to "BLOCKED: Reconcile failed (${res.error.code})"
            }

        private suspend fun runRuleEvaluation(staleDaysHint: Int?): Pair<Boolean, String> =
            when (val res = ttlRuleEngine.evaluate()) {
                is AppResult.Success -> {
                    val pending = repository.observePendingDeletionCount().first()
                    val suffix = if (staleDaysHint != null) " (hint >${staleDaysHint}d)" else ""
                    true to
                        "OK: Rules evaluated$suffix — newlyQueued=${res.value}, totalPending=$pending"
                }
                is AppResult.Failure -> false to "BLOCKED: Rule evaluation failed (${res.error.code})"
            }

        private suspend fun queueNamedChats(
            titles: List<String>,
            isGroup: Boolean,
        ): String {
            val nowMs = timeProvider.nowMs()
            var queuedCount = 0
            var skippedAllowlisted = 0
            for (rawTitle in titles) {
                val title = rawTitle.trim()
                if (title.isEmpty()) continue
                val normalized = title.lowercase()
                val chatKey = buildChatKey(WHATSAPP_PKG, isGroup, normalized)
                chatDao.recordActivity(
                    chatKey = chatKey,
                    sourcePackage = WHATSAPP_PKG,
                    displayTitle = title,
                    normalizedTitle = normalized,
                    isGroup = isGroup,
                    timestampMs = nowMs,
                )
                if (chatDao.getByKey(chatKey)?.isAllowlisted == true) {
                    skippedAllowlisted++
                } else {
                    val existing = junkQueueDao.findActiveByChatKey(chatKey)
                    if (existing == null) {
                        junkQueueDao.insert(
                            JunkQueueEntity(
                                chatKey = chatKey,
                                sourcePackage = WHATSAPP_PKG,
                                chatTitleSnapshot = title,
                                isGroup = isGroup,
                                status = JunkStatus.SELECTED,
                                matchedRuleId = BRAIN_RULE_ID,
                                matchedRuleLabel = "Brain Assignment (User Approved)",
                                spamScore = 1.0f,
                                triggerSource = TriggerSource.SPAM_CLASSIFIER,
                                lastMessageTimestampMs = nowMs,
                                queuedAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        )
                        queuedCount++
                    }
                }
            }
            val skippedNote =
                if (skippedAllowlisted > 0) " ($skippedAllowlisted protected by allowlist)" else ""
            return "OK: Queued $queuedCount chat(s) in Cleanup Dock for 1.2s hold confirmation$skippedNote"
        }

        private fun buildChatKey(
            pkg: String,
            isGroup: Boolean,
            normalizedTitle: String,
        ): String {
            val prefix = if (isGroup) "G" else "D"
            val hash =
                MessageDigest.getInstance("SHA-256")
                    .digest(normalizedTitle.toByteArray(Charsets.UTF_8))
                    .take(6)
                    .joinToString("") { "%02x".format(it) }
            return "$pkg:$prefix:$hash"
        }

        companion object {
            private const val WHATSAPP_PKG = "com.whatsapp"
            private const val BRAIN_RULE_ID = "brain_manual_assign"
            private const val BYTES_PER_MB = 1024L * 1024L
        }
    }
