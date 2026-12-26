package com.synapse.wa.service.accessibility

import com.synapse.wa.data.db.SelectorTier
import java.text.Normalizer

internal data class ResolvedNode(
    val node: UiNode,
    val tier: SelectorTier,
)

/**
 * Stateless 3-tier Accessibility tree matcher and BFS node utility for WhatsApp screens.
 */
internal object WhatsAppNodeMatcher {
    fun isChatListScreen(root: UiNode): Boolean {
        if (isConversationScreen(root)) return false
        val hasListId =
            findFirstNode(root) {
                it.viewIdResourceName in WhatsAppSelectorRegistry.chatListContainerIds
            } != null
        if (hasListId) return true
        val hasTitleId =
            findFirstNode(root) {
                it.viewIdResourceName in WhatsAppSelectorRegistry.chatRowTitleIds
            } != null
        if (hasTitleId) return true
        return findFirstNode(root) {
            val cls = it.className.orEmpty()
            (cls.contains("RecyclerView") || cls.contains("ListView")) && it.children.isNotEmpty()
        } != null
    }

    fun isConversationScreen(root: UiNode): Boolean =
        findFirstNode(root) {
            it.viewIdResourceName in WhatsAppSelectorRegistry.conversationScreenMarkerIds
        } != null

    fun findChatListContainer(root: UiNode): UiNode? =
        findFirstNode(root) { it.viewIdResourceName in WhatsAppSelectorRegistry.chatListContainerIds }
            ?: findFirstNode(root) {
                val cls = it.className.orEmpty()
                (cls.contains("RecyclerView") || cls.contains("ListView")) && it.isScrollable
            }
            ?: findFirstNode(root) {
                val cls = it.className.orEmpty()
                (cls.contains("RecyclerView") || cls.contains("ListView")) && it.children.isNotEmpty()
            }

    fun collectChatRowNodes(root: UiNode): List<UiNode> {
        val idRows = collectAllNodes(root) { it.viewIdResourceName in WhatsAppSelectorRegistry.chatRowContainerIds }
        if (idRows.isNotEmpty()) return idRows
        val list = findChatListContainer(root) ?: return emptyList()
        return list.children.filter { it.isClickable || it.isLongClickable || extractVisibleTexts(it).isNotEmpty() }
    }

    fun matchRowTitle(
        row: UiNode,
        normalizedTarget: String,
    ): ResolvedNode? {
        val titleById = findFirstNode(row) { it.viewIdResourceName in WhatsAppSelectorRegistry.chatRowTitleIds }
        if (titleById != null && matchesNormalizedTitle(titleById.text.orEmpty(), normalizedTarget)) {
            return ResolvedNode(row, SelectorTier.VIEW_ID)
        }
        val anyTextMatch =
            findFirstNode(row) {
                val txt = it.text?.toString().orEmpty()
                txt.isNotBlank() && matchesNormalizedTitle(txt, normalizedTarget)
            }
        return if (anyTextMatch != null) {
            val tier =
                if (row.viewIdResourceName in WhatsAppSelectorRegistry.chatRowContainerIds) {
                    SelectorTier.LOCALIZED_TEXT
                } else {
                    SelectorTier.STRUCTURAL
                }
            ResolvedNode(row, tier)
        } else {
            null
        }
    }

    fun findChatsTabNode(root: UiNode): UiNode? =
        findFirstNode(root) { it.viewIdResourceName in WhatsAppSelectorRegistry.chatsTabIds && it.isClickable }
            ?: findFirstNode(root) { node ->
                val txt = normalizeTitle(node.text.orEmpty())
                val desc = normalizeTitle(node.contentDescription.orEmpty())
                (txt == "chats" || desc == "chats") && node.isClickable
            }

    fun countVisibleTitleMatches(
        root: UiNode,
        rawTitle: String,
    ): Pair<Int, SelectorTier> {
        val target = normalizeTitle(rawTitle)
        var count = 0
        var tier = SelectorTier.NONE
        for (row in collectChatRowNodes(root)) {
            val matched = matchRowTitle(row, target)
            if (matched != null) {
                count++
                tier = matched.tier
            }
        }
        return count to tier
    }

    fun resolveDeleteAction(
        driver: AccessibilityDriver,
        strings: WhatsAppStringsMap.LocaleStrings,
    ): ResolvedNode? {
        val root = driver.rootNode() ?: return null
        findFirstNode(root) { it.viewIdResourceName in WhatsAppSelectorRegistry.actionModeDeleteIds }
            ?.let { return ResolvedNode(it, SelectorTier.VIEW_ID) }

        findFirstNode(root) { node ->
            val txt = node.text?.trim()?.lowercase().orEmpty()
            val desc = node.contentDescription?.trim()?.lowercase().orEmpty()
            txt in strings.deleteChatLabels || desc in strings.deleteChatLabels
        }?.let { return ResolvedNode(it, SelectorTier.LOCALIZED_TEXT) }

        return null
    }

    fun resolveOverflowButton(
        driver: AccessibilityDriver,
        strings: WhatsAppStringsMap.LocaleStrings,
    ): ResolvedNode? {
        val root = driver.rootNode() ?: return null
        findFirstNode(root) { it.viewIdResourceName in WhatsAppSelectorRegistry.overflowMenuIds }
            ?.let { return ResolvedNode(it, SelectorTier.VIEW_ID) }

        findFirstNode(root) { node ->
            val desc = node.contentDescription?.trim()?.lowercase().orEmpty()
            val txt = node.text?.trim()?.lowercase().orEmpty()
            desc in strings.overflowDescriptions || txt in strings.overflowDescriptions
        }?.let { return ResolvedNode(it, SelectorTier.LOCALIZED_TEXT) }

        val toolbarOverflow =
            collectAllNodes(root) { node ->
                node.isClickable && node.className?.contains("ImageButton") == true
            }.lastOrNull()
        return toolbarOverflow?.let { ResolvedNode(it, SelectorTier.STRUCTURAL) }
    }

    fun isDeleteConfirmDialog(
        root: UiNode,
        strings: WhatsAppStringsMap.LocaleStrings,
    ): Boolean {
        val hasPositiveId =
            findFirstNode(root) {
                it.viewIdResourceName in WhatsAppSelectorRegistry.confirmDialogPositiveIds
            } != null
        if (hasPositiveId) {
            return true
        }
        val hasMarkerText =
            findFirstNode(root) { node ->
                val lower = node.text?.trim()?.lowercase().orEmpty()
                strings.deleteDialogMarkers.any { marker -> lower.contains(marker) }
            } != null
        if (hasMarkerText) return true

        val buttons = collectAllNodes(root) { it.className?.contains("Button") == true && it.isClickable }
        return buttons.size >= 2 && findFirstNode(root) {
            val lower = it.text?.trim()?.lowercase().orEmpty()
            lower in strings.deleteConfirmLabels
        } != null
    }

    fun enforceDeleteMediaCheckbox(
        root: UiNode,
        shouldBeChecked: Boolean,
    ) {
        val cb =
            findFirstNode(root) {
                it.viewIdResourceName in WhatsAppSelectorRegistry.deleteMediaCheckboxIds || it.isCheckable
            } ?: return
        if (cb.isChecked != shouldBeChecked) {
            cb.click()
        }
    }

    fun resolveConfirmDialogButton(
        root: UiNode,
        strings: WhatsAppStringsMap.LocaleStrings,
    ): ResolvedNode? {
        findFirstNode(root) { it.viewIdResourceName in WhatsAppSelectorRegistry.confirmDialogPositiveIds }
            ?.let { return ResolvedNode(it, SelectorTier.VIEW_ID) }

        findFirstNode(root) { node ->
            val lower = node.text?.trim()?.lowercase().orEmpty()
            node.isClickable && lower in strings.deleteConfirmLabels
        }?.let { return ResolvedNode(it, SelectorTier.LOCALIZED_TEXT) }

        val buttons = collectAllNodes(root) { it.className?.contains("Button") == true && it.isClickable }
        return buttons.lastOrNull()?.let { ResolvedNode(it, SelectorTier.STRUCTURAL) }
    }

    fun resolveCancelDialogButton(
        root: UiNode,
        strings: WhatsAppStringsMap.LocaleStrings,
    ): ResolvedNode? {
        findFirstNode(root) { it.viewIdResourceName in WhatsAppSelectorRegistry.confirmDialogNegativeIds }
            ?.let { return ResolvedNode(it, SelectorTier.VIEW_ID) }

        findFirstNode(root) { node ->
            val lower = node.text?.trim()?.lowercase().orEmpty()
            node.isClickable && lower in strings.cancelLabels
        }?.let { return ResolvedNode(it, SelectorTier.LOCALIZED_TEXT) }

        val buttons = collectAllNodes(root) { it.className?.contains("Button") == true && it.isClickable }
        return buttons.firstOrNull()?.let { ResolvedNode(it, SelectorTier.STRUCTURAL) }
    }

    fun extractVisibleTexts(root: UiNode): List<String> =
        collectAllNodes(root) { !it.text.isNullOrBlank() }.mapNotNull { it.text?.trim() }

    private fun matchesNormalizedTitle(
        candidateRaw: String,
        normalizedTarget: String,
    ): Boolean {
        val candidate = normalizeTitle(candidateRaw)
        if (candidate == normalizedTarget) return true
        val strippedCandidate = candidate.removePrefix("~").trim()
        val strippedTarget = normalizedTarget.removePrefix("~").trim()
        return strippedCandidate.isNotEmpty() && strippedCandidate == strippedTarget
    }

    fun normalizeTitle(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFC)
            .replace(INVISIBLE_FORMAT_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .lowercase()

    private val INVISIBLE_FORMAT_REGEX = Regex("""[\u200E\u200F\u202A-\u202E\u2066-\u2069\uFEFF]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun maxTier(
        a: SelectorTier,
        b: SelectorTier,
    ): SelectorTier = if (a.ordinal >= b.ordinal) a else b

    fun findFirstNode(
        root: UiNode,
        predicate: (UiNode) -> Boolean,
    ): UiNode? {
        val queue = ArrayDeque<UiNode>()
        queue.addLast(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (predicate(current)) return current
            for (child in current.children) {
                queue.addLast(child)
            }
        }
        return null
    }

    private fun collectAllNodes(
        root: UiNode,
        predicate: (UiNode) -> Boolean,
    ): List<UiNode> {
        val matches = mutableListOf<UiNode>()
        val queue = ArrayDeque<UiNode>()
        queue.addLast(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (predicate(current)) matches += current
            for (child in current.children) {
                queue.addLast(child)
            }
        }
        return matches
    }
}
