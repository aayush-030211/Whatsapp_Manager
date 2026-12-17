package com.synapse.wa.service.accessibility

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.CleanupItemOutcome
import com.synapse.wa.data.db.CleanupRunStatus
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.SelectorTier
import com.synapse.wa.data.db.TriggerSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class WhatsAppUiAutomatorMatrixTest {
    private class TestNode(
        override val viewIdResourceName: String? = null,
        override val className: String? = "android.view.View",
        override val text: String? = null,
        override val contentDescription: String? = null,
        override val packageName: String? = "com.whatsapp",
        override val isClickable: Boolean = false,
        override val isLongClickable: Boolean = false,
        override val isScrollable: Boolean = false,
        override val isCheckable: Boolean = false,
        override var isChecked: Boolean = false,
        override val isSelected: Boolean = false,
        override val children: MutableList<UiNode> = mutableListOf(),
        val onClick: () -> Boolean = { true },
        val onLongClick: () -> Boolean = { true },
        val onScroll: () -> Boolean = { false },
    ) : UiNode {
        override fun click(): Boolean = onClick()

        override fun longClick(): Boolean = onLongClick()

        override fun scrollForward(): Boolean = onScroll()
    }

    private enum class ScreenState {
        CHAT_LIST,
        ACTION_MODE,
        OVERFLOW_MENU,
        CONFIRM_DIALOG,
        UNEXPECTED_SETTINGS,
    }

    private fun queueItem(
        title: String = "Promo Deals",
        pkg: String = "com.whatsapp",
    ) = JunkQueueEntity(
        id = 1L,
        chatKey = "k1",
        sourcePackage = pkg,
        chatTitleSnapshot = title,
        isGroup = false,
        status = JunkStatus.SELECTED,
        matchedRuleId = "r1",
        matchedRuleLabel = "Promo",
        spamScore = 0.8f,
        triggerSource = TriggerSource.SPAM_CLASSIFIER,
        lastMessageTimestampMs = 100L,
        queuedAtMs = 100L,
        updatedAtMs = 100L,
    )

    private fun buildAutomator(): Pair<CleanupExecutionBridge, WhatsAppUiAutomator> {
        val bridge = CleanupExecutionBridge()
        val timeProvider =
            object : TimeProvider {
                override val clock: Clock = Clock.fixed(Instant.ofEpochMilli(10_000L), ZoneOffset.UTC)
            }
        return bridge to WhatsAppUiAutomator(bridge, timeProvider)
    }

    private fun driverWithScenario(
        pkg: String = "com.whatsapp",
        useViewIds: Boolean = true,
        duplicateTitles: Boolean = false,
        missingTarget: Boolean = false,
        deleteLabel: String = "Delete chat",
        confirmLabel: String = "Delete chat",
        cancelLabel: String = "Cancel",
        overflowLabel: String = "More options",
        dialogPrompt: String = "Delete this chat?",
        unexpectedScreenOnDialog: Boolean = false,
        locked: Boolean = false,
        deleteSucceedsOnRescan: Boolean = true,
    ): Pair<AccessibilityDriver, MutableList<Boolean>> {
        var screen = ScreenState.CHAT_LIST
        var deleted = false
        val checkboxStates = mutableListOf<Boolean>()

        val driver =
            object : AccessibilityDriver {
                override suspend fun launchPackage(packageName: String): Boolean = true

                override suspend fun awaitWindowUpdate(timeoutMs: Long): Boolean = true

                override fun performGlobalBack(): Boolean {
                    screen = ScreenState.CHAT_LIST
                    return true
                }

                override fun isDeviceLockedOrScreenOff(): Boolean = locked

                override fun rootNode(): UiNode? =
                    when (screen) {
                        ScreenState.CHAT_LIST ->
                            buildChatListTree(
                                pkg = pkg,
                                useViewIds = useViewIds,
                                missingTarget = missingTarget,
                                deleted = deleted,
                                deleteSucceedsOnRescan = deleteSucceedsOnRescan,
                                duplicateTitles = duplicateTitles,
                                onLongClickRow = {
                                    screen =
                                        if (unexpectedScreenOnDialog) {
                                            ScreenState.UNEXPECTED_SETTINGS
                                        } else {
                                            ScreenState.ACTION_MODE
                                        }
                                    true
                                },
                            )
                        ScreenState.ACTION_MODE ->
                            TestNode(
                                packageName = pkg,
                                children =
                                    mutableListOf(
                                        TestNode(
                                            viewIdResourceName =
                                                if (useViewIds) {
                                                    "com.whatsapp:id/menuitem_overflow"
                                                } else {
                                                    null
                                                },
                                            className = "android.widget.ImageButton",
                                            contentDescription = overflowLabel,
                                            packageName = pkg,
                                            isClickable = true,
                                            onClick = {
                                                screen = ScreenState.OVERFLOW_MENU
                                                true
                                            },
                                        ),
                                    ),
                            )
                        ScreenState.OVERFLOW_MENU ->
                            TestNode(
                                packageName = pkg,
                                children =
                                    mutableListOf(
                                        TestNode(
                                            viewIdResourceName =
                                                if (useViewIds) {
                                                    "com.whatsapp:id/menuitem_conversations_delete"
                                                } else {
                                                    null
                                                },
                                            className = "android.widget.TextView",
                                            text = deleteLabel,
                                            packageName = pkg,
                                            isClickable = true,
                                            onClick = {
                                                screen = ScreenState.CONFIRM_DIALOG
                                                true
                                            },
                                        ),
                                    ),
                            )
                        ScreenState.CONFIRM_DIALOG ->
                            buildConfirmDialogTree(
                                pkg = pkg,
                                useViewIds = useViewIds,
                                dialogPrompt = dialogPrompt,
                                cancelLabel = cancelLabel,
                                confirmLabel = confirmLabel,
                                onCancel = {
                                    screen = ScreenState.CHAT_LIST
                                    true
                                },
                                onConfirm = { isChecked ->
                                    checkboxStates += isChecked
                                    deleted = true
                                    screen = ScreenState.CHAT_LIST
                                    true
                                },
                            )
                        ScreenState.UNEXPECTED_SETTINGS ->
                            TestNode(
                                packageName = "com.android.settings",
                                children =
                                    mutableListOf(
                                        TestNode(text = "Wi-Fi Settings", packageName = "com.android.settings"),
                                    ),
                            )
                    }
            }
        return driver to checkboxStates
    }

    private fun buildChatListTree(
        pkg: String,
        useViewIds: Boolean,
        missingTarget: Boolean,
        deleted: Boolean,
        deleteSucceedsOnRescan: Boolean,
        duplicateTitles: Boolean,
        onLongClickRow: () -> Boolean,
    ): UiNode {
        val rows = mutableListOf<UiNode>()
        if (!missingTarget && (!deleted || !deleteSucceedsOnRescan)) {
            val rowCount = if (duplicateTitles) 2 else 1
            repeat(rowCount) {
                rows +=
                    TestNode(
                        viewIdResourceName = if (useViewIds) "com.whatsapp:id/contact_row_container" else null,
                        packageName = pkg,
                        isClickable = true,
                        isLongClickable = true,
                        onLongClick = onLongClickRow,
                        children =
                            mutableListOf(
                                TestNode(
                                    viewIdResourceName =
                                        if (useViewIds) {
                                            "com.whatsapp:id/conversations_row_contact_name"
                                        } else {
                                            null
                                        },
                                    className = "android.widget.TextView",
                                    text = "Promo Deals",
                                    packageName = pkg,
                                ),
                            ),
                    )
            }
        }
        return TestNode(
            viewIdResourceName = if (useViewIds) "com.whatsapp:id/conversations_list" else null,
            className = "androidx.recyclerview.widget.RecyclerView",
            packageName = pkg,
            isScrollable = false,
            children = rows,
        )
    }

    private fun buildConfirmDialogTree(
        pkg: String,
        useViewIds: Boolean,
        dialogPrompt: String,
        cancelLabel: String,
        confirmLabel: String,
        onCancel: () -> Boolean,
        onConfirm: (Boolean) -> Boolean,
    ): UiNode {
        val checkbox =
            TestNode(
                viewIdResourceName = if (useViewIds) "com.whatsapp:id/delete_media_checkbox" else null,
                className = "android.widget.CheckBox",
                packageName = pkg,
                isCheckable = true,
                isChecked = false,
                isClickable = true,
            )
        return TestNode(
            packageName = pkg,
            children =
                mutableListOf(
                    TestNode(className = "android.widget.TextView", text = dialogPrompt, packageName = pkg),
                    checkbox,
                    TestNode(
                        viewIdResourceName = if (useViewIds) "android:id/button2" else null,
                        className = "android.widget.Button",
                        text = cancelLabel,
                        packageName = pkg,
                        isClickable = true,
                        onClick = onCancel,
                    ),
                    TestNode(
                        viewIdResourceName = if (useViewIds) "android:id/button1" else null,
                        className = "android.widget.Button",
                        text = confirmLabel,
                        packageName = pkg,
                        isClickable = true,
                        onClick = { onConfirm(checkbox.isChecked) },
                    ),
                ),
        )
    }

    @Test
    fun `happy path live delete verifies removal and supports WhatsApp Business`() =
        runTest {
            val (_, automator) = buildAutomator()
            val (driver, cbStates) = driverWithScenario(pkg = "com.whatsapp.w4b", useViewIds = true)
            val res =
                automator.processChat(
                    item = queueItem(pkg = "com.whatsapp.w4b"),
                    driver = driver,
                    isDryRun = false,
                    deleteMediaOnConfirm = false,
                )
            assertThat(res).isInstanceOf(ChatAutomationResult.ItemDone::class.java)
            val done = res as ChatAutomationResult.ItemDone
            assertThat(done.outcome).isEqualTo(CleanupItemOutcome.DELETED)
            assertThat(done.selectorTier).isEqualTo(SelectorTier.VIEW_ID)
            assertThat(cbStates).containsExactly(false)
        }

    @Test
    fun `dry run cancels dialog and never deletes`() =
        runTest {
            val (_, automator) = buildAutomator()
            val (driver, cbStates) = driverWithScenario()
            val res = automator.processChat(queueItem(), driver, isDryRun = true, deleteMediaOnConfirm = false)
            val done = res as ChatAutomationResult.ItemDone
            assertThat(done.outcome).isEqualTo(CleanupItemOutcome.DRY_RUN_VERIFIED)
            assertThat(cbStates).isEmpty()
        }

    @Test
    fun `falls back cleanly when viewIds change and locale is Spanish`() =
        runTest {
            val (_, automator) = buildAutomator()
            val (driver, _) =
                driverWithScenario(
                    useViewIds = false,
                    deleteLabel = "Eliminar chat",
                    confirmLabel = "Eliminar chat",
                    cancelLabel = "Cancelar",
                    overflowLabel = "Más opciones",
                    dialogPrompt = "¿Eliminar este chat?",
                )
            val res =
                automator.processChat(
                    item = queueItem(),
                    driver = driver,
                    isDryRun = false,
                    deleteMediaOnConfirm = false,
                    locale = Locale.forLanguageTag("es"),
                )
            val done = res as ChatAutomationResult.ItemDone
            assertThat(done.outcome).isEqualTo(CleanupItemOutcome.DELETED)
            assertThat(done.selectorTier).isNotEqualTo(SelectorTier.VIEW_ID)
        }

    @Test
    fun `fails safely on duplicate visible titles, missing chats, and post-delete still present`() =
        runTest {
            val (_, automator) = buildAutomator()

            val (dupDriver, _) = driverWithScenario(duplicateTitles = true)
            val dupRes = automator.processChat(queueItem(), dupDriver, isDryRun = false, deleteMediaOnConfirm = false)
            assertThat((dupRes as ChatAutomationResult.ItemDone).failureReason).isEqualTo("AMBIGUOUS_DUPLICATE_TITLE")

            val (missingDriver, _) = driverWithScenario(missingTarget = true)
            val missRes =
                automator.processChat(
                    queueItem(),
                    missingDriver,
                    isDryRun = false,
                    deleteMediaOnConfirm = false,
                )
            assertThat((missRes as ChatAutomationResult.ItemDone).failureReason).isEqualTo("CHAT_NOT_FOUND")

            val (stillThereDriver, _) = driverWithScenario(deleteSucceedsOnRescan = false)
            val stillRes =
                automator.processChat(
                    queueItem(),
                    stillThereDriver,
                    isDryRun = false,
                    deleteMediaOnConfirm = false,
                )
            assertThat((stillRes as ChatAutomationResult.ItemDone).failureReason)
                .isEqualTo("POST_DELETE_VERIFICATION_STILL_PRESENT")
        }

    @Test
    fun `aborts immediately on lockscreen, unexpected foreground app, and abort signal`() =
        runTest {
            val (bridge, automator) = buildAutomator()

            val (lockedDriver, _) = driverWithScenario(locked = true)
            val lockedRes =
                automator.processChat(
                    queueItem(),
                    lockedDriver,
                    isDryRun = false,
                    deleteMediaOnConfirm = false,
                )
            assertThat((lockedRes as ChatAutomationResult.RunAborted).status)
                .isEqualTo(CleanupRunStatus.ABORTED_SYSTEM_INTERRUPT)

            val (unexpDriver, _) = driverWithScenario(unexpectedScreenOnDialog = true)
            val unexpRes =
                automator.processChat(
                    queueItem(),
                    unexpDriver,
                    isDryRun = false,
                    deleteMediaOnConfirm = false,
                )
            assertThat((unexpRes as ChatAutomationResult.RunAborted).status)
                .isEqualTo(CleanupRunStatus.ABORTED_SYSTEM_INTERRUPT)

            val (normalDriver, _) = driverWithScenario()
            bridge.requestAbort("USER_TAPPED_ABORT")
            val abortRes =
                automator.processChat(
                    queueItem(),
                    normalDriver,
                    isDryRun = false,
                    deleteMediaOnConfirm = false,
                )
            assertThat((abortRes as ChatAutomationResult.RunAborted).status)
                .isEqualTo(CleanupRunStatus.ABORTED_USER)
        }
}
