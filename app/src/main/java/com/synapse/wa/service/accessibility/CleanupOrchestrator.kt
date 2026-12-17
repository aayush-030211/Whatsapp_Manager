package com.synapse.wa.service.accessibility

import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.CleanupAuditDao
import com.synapse.wa.data.db.CleanupItemEntity
import com.synapse.wa.data.db.CleanupItemOutcome
import com.synapse.wa.data.db.CleanupRunEntity
import com.synapse.wa.data.db.CleanupRunStatus
import com.synapse.wa.data.db.JunkQueueDao
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.SelectorTier
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.domain.safety.CleanupConfirmationGate
import com.synapse.wa.domain.safety.ConfirmToken
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Summary returned after a confirmed cleanup run concludes or aborts. */
data class CleanupExecutionSummary(
    val runId: String,
    val isDryRun: Boolean,
    val status: CleanupRunStatus,
    val deletedCount: Int,
    val failedCount: Int,
    val skippedCount: Int,
    val abortReason: String?,
)

/**
 * Orchestrates user-confirmed cleanup runs.
 * Strictly requires a single-use [ConfirmToken] from [CleanupConfirmationGate].
 */
@Singleton
class CleanupOrchestrator
    @Inject
    constructor(
        private val dispatchers: DispatcherProvider,
        private val timeProvider: TimeProvider,
        private val confirmationGate: CleanupConfirmationGate,
        private val junkQueueDao: JunkQueueDao,
        private val cleanupAuditDao: CleanupAuditDao,
        private val preferencesDataStore: SynapsePreferencesDataStore,
        private val bridge: CleanupExecutionBridge,
        private val automator: WhatsAppUiAutomator,
        private val notificationHelper: CleanupNotificationHelper,
    ) {
        private data class RunCounters(
            var deletedOrVerified: Int = 0,
            var failed: Int = 0,
            var skipped: Int = 0,
            var finalStatus: CleanupRunStatus = CleanupRunStatus.COMPLETED,
            var abortReason: String? = null,
        )

        /**
         * Executes deletion (or dry-run verification) for the chats encoded in [token].
         * No unauthenticated code path can invoke this method without a valid [ConfirmToken].
         */
        suspend fun execute(
            token: ConfirmToken,
            driverOverride: AccessibilityDriver? = null,
            allowedPackages: Set<String> = WhatsAppUiAutomator.DEFAULT_WHATSAPP_PACKAGES,
        ): AppResult<CleanupExecutionSummary> =
            withContext(dispatchers.default) {
                when (val consumeResult = confirmationGate.consumeToken(token)) {
                    is AppResult.Failure -> return@withContext consumeResult
                    is AppResult.Success -> Unit
                }
                val driver =
                    driverOverride ?: bridge.currentDriver()
                        ?: return@withContext AppResult.Failure(
                            AppError.PermissionDenied("Accessibility service is not connected"),
                        )

                val prefs = preferencesDataStore.preferencesFlow.first()
                if (token.targetQueueIds.size > prefs.maxChatsPerRun) {
                    return@withContext AppResult.Failure(
                        AppError.SafetyGateRejected(
                            "Token target count exceeds maxChatsPerRun=${prefs.maxChatsPerRun}",
                        ),
                    )
                }
                val items =
                    junkQueueDao.getByIds(token.targetQueueIds)
                        .filter { it.status == JunkStatus.PENDING || it.status == JunkStatus.SELECTED }
                if (items.isEmpty()) {
                    return@withContext AppResult.Failure(
                        AppError.DataConflict("No active queue items found for confirmed token"),
                    )
                }

                runConfirmedBatch(
                    token = token,
                    items = items,
                    driver = driver,
                    deleteMediaOnConfirm = prefs.deleteWhatsAppMediaOnCleanup,
                    allowedPackages = allowedPackages,
                )
            }

        private suspend fun runConfirmedBatch(
            token: ConfirmToken,
            items: List<JunkQueueEntity>,
            driver: AccessibilityDriver,
            deleteMediaOnConfirm: Boolean,
            allowedPackages: Set<String>,
        ): AppResult<CleanupExecutionSummary> {
            val runId = UUID.randomUUID().toString()
            cleanupAuditDao.insertRun(
                CleanupRunEntity(
                    runId = runId,
                    startedAtMs = timeProvider.nowMs(),
                    isDryRun = token.isDryRun,
                    confirmTokenDigest = token.payloadDigest.take(16),
                    requestedCount = items.size,
                    status = CleanupRunStatus.RUNNING,
                ),
            )
            val counters = RunCounters()
            val modeLabel = if (token.isDryRun) "DRY RUN" else "LIVE"
            bridge.beginRun(
                CleanupProgressState(
                    runId = runId,
                    isDryRun = token.isDryRun,
                    currentIndex = 0,
                    totalCount = items.size,
                    currentChatTitle = items.first().chatTitleSnapshot,
                    statusText = "ARMED ($modeLabel)",
                ),
            )

            try {
                processItemsLoop(
                    runId = runId,
                    token = token,
                    items = items,
                    driver = driver,
                    deleteMediaOnConfirm = deleteMediaOnConfirm,
                    allowedPackages = allowedPackages,
                    modeLabel = modeLabel,
                    counters = counters,
                )
            } finally {
                finalizeRunAudit(runId, token.isDryRun, counters)
            }

            return AppResult.Success(
                CleanupExecutionSummary(
                    runId = runId,
                    isDryRun = token.isDryRun,
                    status = counters.finalStatus,
                    deletedCount = counters.deletedOrVerified,
                    failedCount = counters.failed,
                    skippedCount = counters.skipped,
                    abortReason = counters.abortReason,
                ),
            )
        }

        private suspend fun processItemsLoop(
            runId: String,
            token: ConfirmToken,
            items: List<JunkQueueEntity>,
            driver: AccessibilityDriver,
            deleteMediaOnConfirm: Boolean,
            allowedPackages: Set<String>,
            modeLabel: String,
            counters: RunCounters,
        ) {
            for ((index, item) in items.withIndex()) {
                if (bridge.isAbortRequested()) {
                    counters.finalStatus = CleanupRunStatus.ABORTED_USER
                    counters.abortReason = bridge.abortReason()
                    markRemainingPending(runId, items.drop(index))
                    return
                }

                notificationHelper.showProgress(index + 1, items.size, modeLabel)
                bridge.updateProgress(
                    CleanupProgressState(
                        runId = runId,
                        isDryRun = token.isDryRun,
                        currentIndex = index + 1,
                        totalCount = items.size,
                        currentChatTitle = item.chatTitleSnapshot,
                        statusText = "PROCESSING ${index + 1}/${items.size}",
                    ),
                )

                val result =
                    automator.processChat(
                        item = item,
                        driver = driver,
                        isDryRun = token.isDryRun,
                        deleteMediaOnConfirm = deleteMediaOnConfirm,
                        allowedPackages = allowedPackages,
                    )
                when (result) {
                    is ChatAutomationResult.RunAborted -> {
                        counters.finalStatus = result.status
                        counters.abortReason = result.reason
                        markRemainingPending(runId, items.drop(index))
                        return
                    }
                    is ChatAutomationResult.ItemDone -> recordItemDone(runId, item, result, counters)
                }
            }
        }

        private suspend fun recordItemDone(
            runId: String,
            item: JunkQueueEntity,
            result: ChatAutomationResult.ItemDone,
            counters: RunCounters,
        ) {
            val nowMs = timeProvider.nowMs()
            cleanupAuditDao.insertItem(
                CleanupItemEntity(
                    runId = runId,
                    queueItemId = item.id,
                    chatKey = item.chatKey,
                    chatTitleSnapshot = item.chatTitleSnapshot,
                    sourcePackage = item.sourcePackage,
                    outcome = result.outcome,
                    selectorTierUsed = result.selectorTier,
                    failureReason = result.failureReason,
                    attemptedAtMs = nowMs,
                    durationMs = result.durationMs,
                ),
            )
            when (result.outcome) {
                CleanupItemOutcome.DELETED -> {
                    counters.deletedOrVerified++
                    junkQueueDao.updateStatus(item.id, JunkStatus.DELETED, nowMs)
                }
                CleanupItemOutcome.DRY_RUN_VERIFIED -> {
                    counters.deletedOrVerified++
                    junkQueueDao.updateStatus(item.id, JunkStatus.PENDING, nowMs)
                }
                CleanupItemOutcome.SKIPPED -> {
                    counters.skipped++
                    junkQueueDao.updateStatus(item.id, JunkStatus.SKIPPED, nowMs)
                }
                CleanupItemOutcome.FAILED -> {
                    counters.failed++
                    junkQueueDao.updateStatus(item.id, JunkStatus.FAILED, nowMs)
                }
                CleanupItemOutcome.PENDING, CleanupItemOutcome.ABORTED -> {
                    junkQueueDao.updateStatus(item.id, JunkStatus.PENDING, nowMs)
                }
            }
        }

        private suspend fun finalizeRunAudit(
            runId: String,
            isDryRun: Boolean,
            counters: RunCounters,
        ) {
            notificationHelper.dismiss()
            bridge.endRun()
            cleanupAuditDao.finalizeRun(
                runId = runId,
                finishedAtMs = timeProvider.nowMs(),
                deletedCount = counters.deletedOrVerified,
                failedCount = counters.failed,
                skippedCount = counters.skipped,
                status = counters.finalStatus,
                abortReason = counters.abortReason,
            )
            Timber.i(
                "CleanupRun finished status=%s dryRun=%s ok=%d failed=%d",
                counters.finalStatus.name,
                isDryRun,
                counters.deletedOrVerified,
                counters.failed,
            )
        }

        private suspend fun markRemainingPending(
            runId: String,
            remaining: List<JunkQueueEntity>,
        ) {
            if (remaining.isEmpty()) return
            val nowMs = timeProvider.nowMs()
            junkQueueDao.updateStatusBatch(remaining.map { it.id }, JunkStatus.PENDING, nowMs)
            for (item in remaining) {
                cleanupAuditDao.insertItem(
                    CleanupItemEntity(
                        runId = runId,
                        queueItemId = item.id,
                        chatKey = item.chatKey,
                        chatTitleSnapshot = item.chatTitleSnapshot,
                        sourcePackage = item.sourcePackage,
                        outcome = CleanupItemOutcome.ABORTED,
                        selectorTierUsed = SelectorTier.NONE,
                        failureReason = "RUN_ABORTED_LEFT_PENDING",
                        attemptedAtMs = nowMs,
                        durationMs = 0L,
                    ),
                )
            }
        }
    }
