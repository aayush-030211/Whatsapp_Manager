package com.synapse.wa.service.accessibility

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Recycling-safe immutable-snapshot abstraction over [AccessibilityNodeInfo]
 * enabling deterministic tree inspection in both Android AccessibilityService and tests.
 */
interface UiNode {
    val viewIdResourceName: String?
    val className: String?
    val text: String?
    val contentDescription: String?
    val packageName: String?
    val isClickable: Boolean
    val isLongClickable: Boolean
    val isScrollable: Boolean
    val isCheckable: Boolean
    val isChecked: Boolean
    val isSelected: Boolean
    val children: List<UiNode>

    fun click(): Boolean

    fun longClick(): Boolean

    fun scrollForward(): Boolean

    fun scrollBackward(): Boolean = false

    fun setText(text: String): Boolean = false
}

/** Live Android [AccessibilityNodeInfo]-backed node wrapper. */
class AndroidUiNode(
    private val node: AccessibilityNodeInfo,
) : UiNode {
    override val viewIdResourceName: String? = node.viewIdResourceName
    override val className: String? = node.className?.toString()
    override val text: String? = node.text?.toString()
    override val contentDescription: String? = node.contentDescription?.toString()
    override val packageName: String? = node.packageName?.toString()
    override val isClickable: Boolean = node.isClickable
    override val isLongClickable: Boolean = node.isLongClickable
    override val isScrollable: Boolean = node.isScrollable
    override val isCheckable: Boolean = node.isCheckable

    @Suppress("DEPRECATION")
    override val isChecked: Boolean = node.isChecked
    override val isSelected: Boolean = node.isSelected

    override val children: List<UiNode> by lazy {
        val list = ArrayList<UiNode>(node.childCount)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { list += AndroidUiNode(it) }
        }
        list
    }

    override fun click(): Boolean =
        findActionableNode(AccessibilityNodeInfo.ACTION_CLICK)
            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false

    override fun longClick(): Boolean =
        findActionableNode(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            ?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) ?: false

    override fun scrollForward(): Boolean = node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)

    override fun scrollBackward(): Boolean = node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)

    override fun setText(text: String): Boolean {
        val args =
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findActionableNode(action: Int): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            val matchesFlag =
                when (action) {
                    AccessibilityNodeInfo.ACTION_CLICK -> current.isClickable
                    AccessibilityNodeInfo.ACTION_LONG_CLICK -> current.isLongClickable
                    else -> false
                }
            if (matchesFlag) return current
            current = current.parent
            depth++
        }
        return node
    }
}

/** Platform abstraction driven by [WhatsAppUiAutomator]. */
interface AccessibilityDriver {
    suspend fun launchPackage(packageName: String): Boolean

    suspend fun awaitWindowUpdate(timeoutMs: Long): Boolean

    fun rootNode(): UiNode?

    fun performGlobalBack(): Boolean

    fun isDeviceLockedOrScreenOff(): Boolean
}
