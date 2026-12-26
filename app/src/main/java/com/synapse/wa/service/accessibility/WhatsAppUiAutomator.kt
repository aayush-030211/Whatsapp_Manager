package com.synapse.wa.service.accessibility

import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.CleanupItemOutcome
import com.synapse.wa.data.db.CleanupRunStatus
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.SelectorTier
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** Result of executing automation for a single queued chat. */
sealed interface ChatAutomationResult {
    data class ItemDone(
        val item: JunkQueueEntity,
        val outcome: CleanupItemOutcome,
        val selectorTier: SelectorTier,
        val failureReason: String? = null,
        val durationMs: Long,
    ) : ChatAutomationResult

    data class RunAborted(
        val status: CleanupRunStatus,
        val reason: String,
    ) : ChatAutomationResult
}

/**
 * Event-driven Accessibility state machine for driving official WhatsApp & WhatsApp Business
 * chat deletion UI. Never uses fixed sleeps and halts on any unexpected screen or system interruption.
 */
@Singleton
class WhatsAppUiAutomator
    @Inject
    constructor(
        private val bridge: CleanupExecutionBridge,
        private val timeProvider: TimeProvider,
    ) {
        /** Processes [item] inside [targetPackage] using [driver]. */
        suspend fun processChat(
            item: JunkQueueEntity,
            driver: AccessibilityDriver,
            isDryRun: Boolean,
            deleteMediaOnConfirm: Boolean,
            locale: Locale = Locale.getDefault(),
            allowedPackages: Set<String> = DEFAULT_WHATSAPP_PACKAGES,
        ): ChatAutomationResult {
            val startedMs = timeProvider.nowMs()
            val strings = WhatsAppStringsMap.resolve(locale)
            val prepAbort = prepareWhatsAppChatList(item, driver, strings, allowedPackages)
            if (prepAbort != null) return prepAbort

            val targetPkg = item.sourcePackage
            return locateAndProcessChat(
                item = item,
                driver = driver,
                targetPkg = targetPkg,
                strings = strings,
                isDryRun = isDryRun,
                deleteMediaOnConfirm = deleteMediaOnConfirm,
                startedMs = startedMs,
            )
        }

        private suspend fun prepareWhatsAppChatList(
            item: JunkQueueEntity,
            driver: AccessibilityDriver,
            strings: WhatsAppStringsMap.LocaleStrings,
            allowedPackages: Set<String>,
        ): ChatAutomationResult.RunAborted? {
            val targetPkg = item.sourcePackage
            if (targetPkg !in allowedPackages) {
                return ChatAutomationResult.RunAborted(
                    CleanupRunStatus.ABORTED_UNEXPECTED_SCREEN,
                    "Unsupported package: $targetPkg",
                )
            }
            checkInterrupts(driver, targetPkg, checkForeground = false)?.let { return it }
            if (!driver.launchPackage(targetPkg)) {
                return ChatAutomationResult.RunAborted(
                    CleanupRunStatus.ABORTED_SYSTEM_INTERRUPT,
                    "Unable to launch $targetPkg",
                )
            }
            if (!waitForPackageAndChatList(driver, targetPkg, strings)) {
                return checkInterrupts(driver, targetPkg, checkForeground = true)
                    ?: ChatAutomationResult.RunAborted(
                        CleanupRunStatus.ABORTED_UNEXPECTED_SCREEN,
                        "Unexpected screen: WhatsApp chat list not active",
                    )
            }
            return null
        }

        private suspend fun locateAndProcessChat(
            item: JunkQueueEntity,
            driver: AccessibilityDriver,
            targetPkg: String,
            strings: WhatsAppStringsMap.LocaleStrings,
            isDryRun: Boolean,
            deleteMediaOnConfirm: Boolean,
            startedMs: Long,
        ): ChatAutomationResult {
            var matched: RowSearchResult.Found? = null
            var attempt = 0
            while (attempt <= MAX_TRANSIENT_RETRIES) {
                attempt++
                checkInterrupts(driver, targetPkg, checkForeground = true)?.let { return it }
                when (val found = findUniqueChatRow(driver, item.chatTitleSnapshot, targetPkg)) {
                    is RowSearchResult.Aborted -> return found.abort
                    is RowSearchResult.Ambiguous -> return ChatAutomationResult.ItemDone(
                        item = item,
                        outcome = CleanupItemOutcome.FAILED,
                        selectorTier = found.tier,
                        failureReason = "AMBIGUOUS_DUPLICATE_TITLE",
                        durationMs = timeProvider.nowMs() - startedMs,
                    )
                    is RowSearchResult.Found -> {
                        matched = found
                        break
                    }
                    is RowSearchResult.NotFound -> {
                        if (attempt <= MAX_TRANSIENT_RETRIES) {
                            driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
                        }
                    }
                }
            }
            val resolvedRow =
                matched?.resolved ?: return ChatAutomationResult.ItemDone(
                    item = item,
                    outcome = CleanupItemOutcome.FAILED,
                    selectorTier = SelectorTier.NONE,
                    failureReason = "CHAT_NOT_FOUND",
                    durationMs = timeProvider.nowMs() - startedMs,
                )
            return executeDeletionFlow(
                item = item,
                matchedRow = resolvedRow,
                driver = driver,
                targetPkg = targetPkg,
                strings = strings,
                isDryRun = isDryRun,
                deleteMediaOnConfirm = deleteMediaOnConfirm,
                startedMs = startedMs,
            )
        }

        private suspend fun executeDeletionFlow(
            item: JunkQueueEntity,
            matchedRow: ResolvedNode,
            driver: AccessibilityDriver,
            targetPkg: String,
            strings: WhatsAppStringsMap.LocaleStrings,
            isDryRun: Boolean,
            deleteMediaOnConfirm: Boolean,
            startedMs: Long,
        ): ChatAutomationResult {
            val opened = triggerDeleteActionToDialog(matchedRow, driver, targetPkg, strings)
            if (opened !is DeleteActionStep.DialogReady) {
                return mapFailedOrAbortedActionStep(item, opened, startedMs)
            }
            val rootDialog = waitForDeleteConfirmDialog(driver, targetPkg, strings)
            if (rootDialog !is DialogWindowResult.Ready) {
                return (rootDialog as DialogWindowResult.Aborted).abort
            }
            WhatsAppNodeMatcher.enforceDeleteMediaCheckbox(rootDialog.root, deleteMediaOnConfirm)
            return if (isDryRun) {
                handleDryRunDialog(item, rootDialog.root, driver, strings, opened.tier, startedMs)
            } else {
                confirmLiveDeleteAndVerify(item, rootDialog.root, driver, targetPkg, strings, opened.tier, startedMs)
            }
        }

        private sealed interface DialogWindowResult {
            data class Ready(val root: UiNode) : DialogWindowResult

            data class Aborted(val abort: ChatAutomationResult.RunAborted) : DialogWindowResult
        }

        private fun mapFailedOrAbortedActionStep(
            item: JunkQueueEntity,
            step: DeleteActionStep,
            startedMs: Long,
        ): ChatAutomationResult =
            when (step) {
                is DeleteActionStep.Failure ->
                    ChatAutomationResult.ItemDone(
                        item,
                        CleanupItemOutcome.FAILED,
                        step.tier,
                        step.reason,
                        timeProvider.nowMs() - startedMs,
                    )
                is DeleteActionStep.Aborted -> step.abort
                is DeleteActionStep.DialogReady -> error("Unreachable ready step")
            }

        private suspend fun waitForDeleteConfirmDialog(
            driver: AccessibilityDriver,
            targetPkg: String,
            strings: WhatsAppStringsMap.LocaleStrings,
        ): DialogWindowResult {
            repeat(MAX_DIALOG_WAIT_STEPS) { attempt ->
                checkInterrupts(driver, targetPkg, checkForeground = true)?.let {
                    return DialogWindowResult.Aborted(it)
                }
                val rootDialog = driver.rootNode()
                if (rootDialog != null && WhatsAppNodeMatcher.isDeleteConfirmDialog(rootDialog, strings)) {
                    return DialogWindowResult.Ready(rootDialog)
                }
                if (attempt < MAX_DIALOG_WAIT_STEPS - 1) {
                    driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
                }
            }
            val lastRoot = driver.rootNode()
            if (lastRoot == null) {
                return DialogWindowResult.Aborted(
                    ChatAutomationResult.RunAborted(
                        CleanupRunStatus.ABORTED_UNEXPECTED_SCREEN,
                        "Lost window on dialog",
                    ),
                )
            }
            driver.performGlobalBack()
            return DialogWindowResult.Aborted(
                ChatAutomationResult.RunAborted(
                    CleanupRunStatus.ABORTED_UNEXPECTED_SCREEN,
                    "Expected delete confirmation dialog not displayed",
                ),
            )
        }

        private sealed interface DeleteActionStep {
            data class DialogReady(val tier: SelectorTier) : DeleteActionStep

            data class Failure(val tier: SelectorTier, val reason: String) : DeleteActionStep

            data class Aborted(val abort: ChatAutomationResult.RunAborted) : DeleteActionStep
        }

        private suspend fun triggerDeleteActionToDialog(
            matchedRow: ResolvedNode,
            driver: AccessibilityDriver,
            targetPkg: String,
            strings: WhatsAppStringsMap.LocaleStrings,
        ): DeleteActionStep {
            var highestTier = matchedRow.tier
            if (!matchedRow.node.longClick()) {
                return DeleteActionStep.Failure(highestTier, "LONG_PRESS_UNSUPPORTED")
            }
            driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
            checkInterrupts(driver, targetPkg, checkForeground = true)?.let { return DeleteActionStep.Aborted(it) }

            val deleteStep = clickDirectOrOverflowDelete(driver, targetPkg, strings, highestTier)
            if (deleteStep !is DeleteActionStep.DialogReady) return deleteStep

            highestTier = deleteStep.tier
            driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
            checkInterrupts(driver, targetPkg, checkForeground = true)?.let { return DeleteActionStep.Aborted(it) }
            return DeleteActionStep.DialogReady(highestTier)
        }

        private suspend fun clickDirectOrOverflowDelete(
            driver: AccessibilityDriver,
            targetPkg: String,
            strings: WhatsAppStringsMap.LocaleStrings,
            baseTier: SelectorTier,
        ): DeleteActionStep {
            val directDelete = WhatsAppNodeMatcher.resolveDeleteAction(driver, strings)
            if (directDelete != null) {
                val tier = WhatsAppNodeMatcher.maxTier(baseTier, directDelete.tier)
                if (directDelete.node.click()) return DeleteActionStep.DialogReady(tier)
                driver.performGlobalBack()
                return DeleteActionStep.Failure(tier, "DELETE_CLICK_FAILED")
            }
            return clickDeleteFromOverflowMenu(driver, targetPkg, strings, baseTier)
        }

        private suspend fun clickDeleteFromOverflowMenu(
            driver: AccessibilityDriver,
            targetPkg: String,
            strings: WhatsAppStringsMap.LocaleStrings,
            baseTier: SelectorTier,
        ): DeleteActionStep {
            val overflow = WhatsAppNodeMatcher.resolveOverflowButton(driver, strings)
            if (overflow == null || !overflow.node.click()) {
                driver.performGlobalBack()
                return DeleteActionStep.Failure(baseTier, "DELETE_ACTION_NOT_FOUND")
            }
            val highestTier = WhatsAppNodeMatcher.maxTier(baseTier, overflow.tier)
            driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
            checkInterrupts(driver, targetPkg, checkForeground = true)?.let { return DeleteActionStep.Aborted(it) }

            val menuDelete = WhatsAppNodeMatcher.resolveDeleteAction(driver, strings)
            if (menuDelete == null || !menuDelete.node.click()) {
                driver.performGlobalBack()
                return DeleteActionStep.Failure(highestTier, "OVERFLOW_DELETE_NOT_FOUND")
            }
            return DeleteActionStep.DialogReady(WhatsAppNodeMatcher.maxTier(highestTier, menuDelete.tier))
        }

        private suspend fun handleDryRunDialog(
            item: JunkQueueEntity,
            rootDialog: UiNode,
            driver: AccessibilityDriver,
            strings: WhatsAppStringsMap.LocaleStrings,
            highestTier: SelectorTier,
            startedMs: Long,
        ): ChatAutomationResult {
            val cancelBtn = WhatsAppNodeMatcher.resolveCancelDialogButton(rootDialog, strings)
            val dismissed = if (cancelBtn != null) cancelBtn.node.click() else driver.performGlobalBack()
            driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
            return if (dismissed) {
                ChatAutomationResult.ItemDone(
                    item = item,
                    outcome = CleanupItemOutcome.DRY_RUN_VERIFIED,
                    selectorTier = highestTier,
                    durationMs = timeProvider.nowMs() - startedMs,
                )
            } else {
                ChatAutomationResult.RunAborted(
                    CleanupRunStatus.ABORTED_UNEXPECTED_SCREEN,
                    "Dry-run could not dismiss confirmation dialog",
                )
            }
        }

        private suspend fun confirmLiveDeleteAndVerify(
            item: JunkQueueEntity,
            rootDialog: UiNode,
            driver: AccessibilityDriver,
            targetPkg: String,
            strings: WhatsAppStringsMap.LocaleStrings,
            baseTier: SelectorTier,
            startedMs: Long,
        ): ChatAutomationResult {
            val confirmBtn =
                WhatsAppNodeMatcher.resolveConfirmDialogButton(rootDialog, strings)
                    ?: return ChatAutomationResult.RunAborted(
                        CleanupRunStatus.ABORTED_UNEXPECTED_SCREEN,
                        "Delete confirmation button missing",
                    )
            val highestTier = WhatsAppNodeMatcher.maxTier(baseTier, confirmBtn.tier)
            if (!confirmBtn.node.click()) {
                return ChatAutomationResult.ItemDone(
                    item,
                    CleanupItemOutcome.FAILED,
                    highestTier,
                    "CONFIRM_CLICK_FAILED",
                    timeProvider.nowMs() - startedMs,
                )
            }

            driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
            checkInterrupts(driver, targetPkg, checkForeground = true)?.let { return it }

            var stillPresent = false
            repeat(MAX_VERIFY_WAIT_STEPS) { attempt ->
                val postRoot = driver.rootNode()
                stillPresent =
                    postRoot != null &&
                    WhatsAppNodeMatcher.isChatListScreen(postRoot) &&
                    WhatsAppNodeMatcher.countVisibleTitleMatches(postRoot, item.chatTitleSnapshot).first > 0
                if (!stillPresent || attempt == MAX_VERIFY_WAIT_STEPS - 1) {
                    return@repeat
                }
                driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
            }
            return ChatAutomationResult.ItemDone(
                item = item,
                outcome = if (stillPresent) CleanupItemOutcome.FAILED else CleanupItemOutcome.DELETED,
                selectorTier = highestTier,
                failureReason = if (stillPresent) "POST_DELETE_VERIFICATION_STILL_PRESENT" else null,
                durationMs = timeProvider.nowMs() - startedMs,
            )
        }

        private suspend fun waitForPackageAndChatList(
            driver: AccessibilityDriver,
            targetPkg: String,
            strings: WhatsAppStringsMap.LocaleStrings,
        ): Boolean {
            var backAttempted = false
            var chatsTabClicked = false
            for (step in 0 until MAX_LAUNCH_WAIT_STEPS) {
                if (bridge.isAbortRequested() || driver.isDeviceLockedOrScreenOff()) return false
                val root = driver.rootNode()
                val outcome =
                    if (root != null && root.packageName == targetPkg) {
                        stepTowardChatList(root, driver, strings, step, backAttempted, chatsTabClicked)
                    } else {
                        LaunchStepOutcome.WAIT
                    }
                if (outcome == LaunchStepOutcome.READY) return true
                if (outcome == LaunchStepOutcome.ABORT) return false
                if (outcome == LaunchStepOutcome.BACK_SENT) backAttempted = true
                if (outcome == LaunchStepOutcome.CHATS_TAB_CLICKED) chatsTabClicked = true
                driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
            }
            val finalRoot = driver.rootNode()
            return finalRoot != null &&
                finalRoot.packageName == targetPkg &&
                WhatsAppNodeMatcher.isChatListScreen(finalRoot)
        }

        private enum class LaunchStepOutcome { READY, ABORT, BACK_SENT, CHATS_TAB_CLICKED, WAIT }

        private fun stepTowardChatList(
            root: UiNode,
            driver: AccessibilityDriver,
            strings: WhatsAppStringsMap.LocaleStrings,
            step: Int,
            backAttempted: Boolean,
            chatsTabClicked: Boolean,
        ): LaunchStepOutcome {
            if (WhatsAppNodeMatcher.isChatListScreen(root)) return LaunchStepOutcome.READY
            val isConversation = WhatsAppNodeMatcher.isConversationScreen(root)
            if (!backAttempted && isConversation && !WhatsAppNodeMatcher.isDeleteConfirmDialog(root, strings)) {
                driver.performGlobalBack()
                return LaunchStepOutcome.BACK_SENT
            }
            if (!chatsTabClicked) {
                val chatsTab = WhatsAppNodeMatcher.findChatsTabNode(root)
                if (chatsTab != null && chatsTab.click()) return LaunchStepOutcome.CHATS_TAB_CLICKED
            }
            val stallLimit = if (chatsTabClicked) 2 else 1
            return if (step > stallLimit && !isConversation) LaunchStepOutcome.ABORT else LaunchStepOutcome.WAIT
        }

        private sealed interface RowSearchResult {
            data class Found(val resolved: ResolvedNode) : RowSearchResult

            data class Ambiguous(val tier: SelectorTier) : RowSearchResult

            data object NotFound : RowSearchResult

            data class Aborted(val abort: ChatAutomationResult.RunAborted) : RowSearchResult
        }

        private suspend fun findUniqueChatRow(
            driver: AccessibilityDriver,
            rawTitle: String,
            targetPkg: String,
        ): RowSearchResult {
            var previousFingerprint = ""
            val normalizedTarget = WhatsAppNodeMatcher.normalizeTitle(rawTitle)
            for (page in 0 until MAX_SCROLL_PAGES) {
                val pageState = evaluateChatListPage(driver, targetPkg, normalizedTarget, page, previousFingerprint)
                if (pageState.terminalResult != null) return pageState.terminalResult
                previousFingerprint = pageState.fingerprint
                val listNode = pageState.listContainer ?: return RowSearchResult.NotFound
                if (!listNode.isScrollable || !listNode.scrollForward()) {
                    return RowSearchResult.NotFound
                }
                driver.awaitWindowUpdate(WINDOW_EVENT_TIMEOUT_MS)
            }
            return RowSearchResult.NotFound
        }

        private data class PageScanState(
            val terminalResult: RowSearchResult? = null,
            val fingerprint: String = "",
            val listContainer: UiNode? = null,
        )

        private fun evaluateChatListPage(
            driver: AccessibilityDriver,
            targetPkg: String,
            normalizedTarget: String,
            page: Int,
            previousFingerprint: String,
        ): PageScanState {
            val root = resolveChatListRootOrAbort(driver, targetPkg)
            if (root !is ChatListRootResult.Ready) {
                return PageScanState(terminalResult = (root as ChatListRootResult.Aborted).abort)
            }
            val rows = WhatsAppNodeMatcher.collectChatRowNodes(root.node)
            val matchedRows = rows.mapNotNull { WhatsAppNodeMatcher.matchRowTitle(it, normalizedTarget) }
            val resolved =
                when {
                    matchedRows.size > 1 -> RowSearchResult.Ambiguous(matchedRows.first().tier)
                    matchedRows.size == 1 -> RowSearchResult.Found(matchedRows.first())
                    else -> null
                }
            if (resolved != null) return PageScanState(terminalResult = resolved)

            val fingerprint =
                rows.joinToString("|") {
                    WhatsAppNodeMatcher.extractVisibleTexts(it).firstOrNull().orEmpty()
                }
            if (page > 0 && fingerprint == previousFingerprint) {
                return PageScanState(terminalResult = RowSearchResult.NotFound)
            }
            return PageScanState(
                fingerprint = fingerprint,
                listContainer = WhatsAppNodeMatcher.findChatListContainer(root.node),
            )
        }

        private sealed interface ChatListRootResult {
            data class Ready(val node: UiNode) : ChatListRootResult

            data class Aborted(val abort: RowSearchResult.Aborted) : ChatListRootResult
        }

        private fun resolveChatListRootOrAbort(
            driver: AccessibilityDriver,
            targetPkg: String,
        ): ChatListRootResult {
            checkInterrupts(driver, targetPkg, checkForeground = true)?.let {
                return ChatListRootResult.Aborted(RowSearchResult.Aborted(it))
            }
            val root =
                driver.rootNode() ?: return ChatListRootResult.Aborted(
                    RowSearchResult.Aborted(
                        ChatAutomationResult.RunAborted(
                            CleanupRunStatus.ABORTED_UNEXPECTED_SCREEN,
                            "Window root vanished",
                        ),
                    ),
                )
            if (!WhatsAppNodeMatcher.isChatListScreen(root)) {
                return ChatListRootResult.Aborted(
                    RowSearchResult.Aborted(
                        ChatAutomationResult.RunAborted(
                            CleanupRunStatus.ABORTED_UNEXPECTED_SCREEN,
                            "Navigated away from chat list",
                        ),
                    ),
                )
            }
            return ChatListRootResult.Ready(root)
        }

        private fun checkInterrupts(
            driver: AccessibilityDriver,
            targetPkg: String,
            checkForeground: Boolean,
        ): ChatAutomationResult.RunAborted? {
            if (bridge.isAbortRequested()) {
                return ChatAutomationResult.RunAborted(CleanupRunStatus.ABORTED_USER, bridge.abortReason())
            }
            if (driver.isDeviceLockedOrScreenOff()) {
                return ChatAutomationResult.RunAborted(
                    CleanupRunStatus.ABORTED_SYSTEM_INTERRUPT,
                    "Device locked or screen turned off",
                )
            }
            if (checkForeground) {
                val pkg = driver.rootNode()?.packageName
                if (pkg != null && pkg != targetPkg && pkg !in IGNORED_FOREGROUND_PACKAGES) {
                    return ChatAutomationResult.RunAborted(
                        CleanupRunStatus.ABORTED_SYSTEM_INTERRUPT,
                        "Interrupted by foreground app: $pkg",
                    )
                }
            }
            return null
        }

        companion object {
            val DEFAULT_WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
            private val IGNORED_FOREGROUND_PACKAGES = setOf("android", "com.synapse.wa")
            const val MAX_SCROLL_PAGES = 15
            const val MAX_TRANSIENT_RETRIES = 1
            const val MAX_DIALOG_WAIT_STEPS = 4
            const val MAX_VERIFY_WAIT_STEPS = 3
            const val MAX_LAUNCH_WAIT_STEPS = 6
            const val WINDOW_EVENT_TIMEOUT_MS = 2_500L
        }
    }
