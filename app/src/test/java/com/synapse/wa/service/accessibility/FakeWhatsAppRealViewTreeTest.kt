package com.synapse.wa.service.accessibility

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.CleanupItemOutcome
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.TriggerSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

/**
 * Drives [WhatsAppUiAutomator] against real Android View -> [AccessibilityNodeInfo] -> [AndroidUiNode]
 * hierarchies simulating FakeWhatsApp across ID-present and missing-ID / Spanish variants.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class FakeWhatsAppRealViewTreeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private enum class Phase { LIST, ACTION, OVERFLOW, DIALOG }

    private class CompositeAndroidUiNode(
        private val delegate: AndroidUiNode,
        override val children: List<UiNode> = emptyList(),
        private val onClickOverride: () -> Boolean = { false },
        private val onLongClickOverride: () -> Boolean = { false },
    ) : UiNode by delegate {
        override fun click(): Boolean = onClickOverride()

        override fun longClick(): Boolean = onLongClickOverride()
    }

    private suspend fun runAgainstAndroidViewHierarchy(
        omitViewIds: Boolean,
        spanishLocale: Boolean,
    ): ChatAutomationResult {
        var phase = Phase.LIST
        val items = mutableListOf("Core Engineering", "Spam Promo Blast", "Family Group")

        val driver =
            object : AccessibilityDriver {
                override suspend fun launchPackage(packageName: String): Boolean = true

                override suspend fun awaitWindowUpdate(timeoutMs: Long): Boolean = true

                override fun performGlobalBack(): Boolean {
                    phase = Phase.LIST
                    return true
                }

                override fun isDeviceLockedOrScreenOff(): Boolean = false

                override fun rootNode(): UiNode =
                    buildUiTreeForPhase(
                        phase = phase,
                        items = items,
                        omitViewIds = omitViewIds,
                        spanish = spanishLocale,
                        onTargetLongClick = {
                            phase = Phase.ACTION
                            true
                        },
                        onOverflowClick = {
                            phase = Phase.OVERFLOW
                            true
                        },
                        onDeleteMenuClick = {
                            phase = Phase.DIALOG
                            true
                        },
                        onConfirmClick = {
                            items.remove("Spam Promo Blast")
                            phase = Phase.LIST
                            true
                        },
                    )
            }

        val bridge = CleanupExecutionBridge()
        val timeProvider =
            object : TimeProvider {
                override val clock: Clock = Clock.fixed(Instant.ofEpochMilli(50_000L), ZoneOffset.UTC)
            }
        val automator = WhatsAppUiAutomator(bridge, timeProvider)
        val queueItem =
            JunkQueueEntity(
                id = 99L,
                chatKey = "k99",
                sourcePackage = "com.whatsapp",
                chatTitleSnapshot = "Spam Promo Blast",
                isGroup = false,
                status = JunkStatus.SELECTED,
                matchedRuleId = "r1",
                matchedRuleLabel = "Promo",
                spamScore = 0.85f,
                triggerSource = TriggerSource.SPAM_CLASSIFIER,
                lastMessageTimestampMs = 1_000L,
                queuedAtMs = 2_000L,
                updatedAtMs = 2_000L,
            )

        val result =
            automator.processChat(
                item = queueItem,
                driver = driver,
                isDryRun = false,
                deleteMediaOnConfirm = false,
                locale = if (spanishLocale) Locale.forLanguageTag("es") else Locale.ENGLISH,
            )
        check(result is ChatAutomationResult.ItemDone) { "Unexpected abort: $result" }
        check(result.outcome == CleanupItemOutcome.DELETED) {
            "Expected DELETED but got ${result.outcome} reason=${result.failureReason} tier=${result.selectorTier} " +
                "phase=$phase"
        }
        assertThat(items).doesNotContain("Spam Promo Blast")
        return result
    }

    private fun buildUiTreeForPhase(
        phase: Phase,
        items: List<String>,
        omitViewIds: Boolean,
        spanish: Boolean,
        onTargetLongClick: () -> Boolean,
        onOverflowClick: () -> Boolean,
        onDeleteMenuClick: () -> Boolean,
        onConfirmClick: () -> Boolean,
    ): UiNode {
        val rootInfo =
            LinearLayout(context).createAccessibilityNodeInfo().apply {
                packageName = "com.whatsapp"
            }
        return when (phase) {
            Phase.LIST -> buildListPhaseTree(rootInfo, items, omitViewIds, onTargetLongClick)
            Phase.ACTION -> buildActionPhaseTree(rootInfo, omitViewIds, spanish, onOverflowClick)
            Phase.OVERFLOW -> buildOverflowPhaseTree(rootInfo, omitViewIds, spanish, onDeleteMenuClick)
            Phase.DIALOG -> buildDialogPhaseTree(rootInfo, omitViewIds, spanish, onConfirmClick)
        }
    }

    private fun buildListPhaseTree(
        rootInfo: AccessibilityNodeInfo,
        items: List<String>,
        omitViewIds: Boolean,
        onTargetLongClick: () -> Boolean,
    ): UiNode {
        val rows =
            items.map { title ->
                val tvInfo =
                    TextView(context).apply { text = title }.createAccessibilityNodeInfo().apply {
                        packageName = "com.whatsapp"
                        viewIdResourceName = if (omitViewIds) null else "com.whatsapp:id/conversations_row_contact_name"
                    }
                val rowInfo =
                    LinearLayout(context).createAccessibilityNodeInfo().apply {
                        packageName = "com.whatsapp"
                        viewIdResourceName = if (omitViewIds) null else "com.whatsapp:id/contact_row_container"
                        isClickable = true
                        isLongClickable = true
                    }
                CompositeAndroidUiNode(
                    delegate = AndroidUiNode(rowInfo),
                    children = listOf(CompositeAndroidUiNode(AndroidUiNode(tvInfo))),
                    onLongClickOverride = onTargetLongClick,
                )
            }
        val listInfo =
            AccessibilityNodeInfo().apply {
                className = "androidx.recyclerview.widget.RecyclerView"
                packageName = "com.whatsapp"
                viewIdResourceName = if (omitViewIds) null else "com.whatsapp:id/conversations_list"
                isScrollable = true
            }
        return CompositeAndroidUiNode(
            delegate = AndroidUiNode(rootInfo),
            children = listOf(CompositeAndroidUiNode(AndroidUiNode(listInfo), children = rows)),
        )
    }

    private fun buildActionPhaseTree(
        rootInfo: AccessibilityNodeInfo,
        omitViewIds: Boolean,
        spanish: Boolean,
        onOverflowClick: () -> Boolean,
    ): UiNode {
        val btn =
            ImageButton(context).apply {
                contentDescription = if (spanish) "Más opciones" else "More options"
                isClickable = true
            }
        val btnInfo =
            btn.createAccessibilityNodeInfo().apply {
                packageName = "com.whatsapp"
                viewIdResourceName = if (omitViewIds) null else "com.whatsapp:id/menuitem_overflow"
                isClickable = true
                if (contentDescription == null) contentDescription = btn.contentDescription
                if (className == null) className = "android.widget.ImageButton"
            }
        check(!btnInfo.contentDescription.isNullOrBlank()) { "ImageButton desc missing: $btnInfo" }
        val child = CompositeAndroidUiNode(AndroidUiNode(btnInfo), onClickOverride = onOverflowClick)
        return CompositeAndroidUiNode(delegate = AndroidUiNode(rootInfo), children = listOf(child))
    }

    private fun buildOverflowPhaseTree(
        rootInfo: AccessibilityNodeInfo,
        omitViewIds: Boolean,
        spanish: Boolean,
        onDeleteMenuClick: () -> Boolean,
    ): UiNode {
        val delInfo =
            TextView(context).apply {
                text = if (spanish) "Eliminar chat" else "Delete chat"
            }.createAccessibilityNodeInfo().apply {
                packageName = "com.whatsapp"
                viewIdResourceName = if (omitViewIds) null else "com.whatsapp:id/menuitem_conversations_delete"
                isClickable = true
            }
        val child = CompositeAndroidUiNode(AndroidUiNode(delInfo), onClickOverride = onDeleteMenuClick)
        return CompositeAndroidUiNode(delegate = AndroidUiNode(rootInfo), children = listOf(child))
    }

    private fun buildDialogPhaseTree(
        rootInfo: AccessibilityNodeInfo,
        omitViewIds: Boolean,
        spanish: Boolean,
        onConfirmClick: () -> Boolean,
    ): UiNode {
        val promptInfo =
            TextView(context).apply {
                text = if (spanish) "¿Eliminar este chat?" else "Delete this chat?"
            }.createAccessibilityNodeInfo().apply { packageName = "com.whatsapp" }

        val cbInfo =
            CheckBox(context).apply { isChecked = false }.createAccessibilityNodeInfo().apply {
                packageName = "com.whatsapp"
                viewIdResourceName = if (omitViewIds) null else "com.whatsapp:id/delete_media_checkbox"
                isCheckable = true
                isClickable = true
            }
        val cancelInfo =
            Button(context).apply {
                text = if (spanish) "Cancelar" else "Cancel"
            }.createAccessibilityNodeInfo().apply {
                packageName = "com.whatsapp"
                viewIdResourceName = if (omitViewIds) null else "android:id/button2"
                isClickable = true
            }
        val confirmInfo =
            Button(context).apply {
                text = if (spanish) "Eliminar chat" else "Delete chat"
            }.createAccessibilityNodeInfo().apply {
                packageName = "com.whatsapp"
                viewIdResourceName = if (omitViewIds) null else "android:id/button1"
                isClickable = true
            }
        return CompositeAndroidUiNode(
            delegate = AndroidUiNode(rootInfo),
            children =
                listOf(
                    CompositeAndroidUiNode(AndroidUiNode(promptInfo)),
                    CompositeAndroidUiNode(AndroidUiNode(cbInfo)),
                    CompositeAndroidUiNode(AndroidUiNode(cancelInfo)),
                    CompositeAndroidUiNode(AndroidUiNode(confirmInfo), onClickOverride = onConfirmClick),
                ),
        )
    }

    @Test
    fun `deletes target chat from real Android AccessibilityNodeInfo tree with view IDs`() =
        runTest {
            val result = runAgainstAndroidViewHierarchy(omitViewIds = false, spanishLocale = false)
            assertThat(result).isInstanceOf(ChatAutomationResult.ItemDone::class.java)
            assertThat((result as ChatAutomationResult.ItemDone).outcome).isEqualTo(CleanupItemOutcome.DELETED)
        }

    @Test
    fun `deletes target chat from real Android AccessibilityNodeInfo tree missing IDs Spanish`() =
        runTest {
            val result = runAgainstAndroidViewHierarchy(omitViewIds = true, spanishLocale = true)
            assertThat(result).isInstanceOf(ChatAutomationResult.ItemDone::class.java)
            assertThat((result as ChatAutomationResult.ItemDone).outcome).isEqualTo(CleanupItemOutcome.DELETED)
        }
}
