package com.synapse.wa.service.accessibility

import java.util.Locale

/**
 * 3-tier selector definitions for `com.whatsapp` and `com.whatsapp.w4b`.
 * Isolate WhatsApp DOM/view-ID churn here so updates require editing one file only.
 */
object WhatsAppSelectorRegistry {
    val chatListContainerIds =
        setOf(
            "android:id/list",
            "com.whatsapp:id/conversations_list",
            "com.whatsapp.w4b:id/conversations_list",
        )

    val chatRowContainerIds =
        setOf(
            "com.whatsapp:id/contact_row_container",
            "com.whatsapp.w4b:id/contact_row_container",
        )

    val chatRowTitleIds =
        setOf(
            "com.whatsapp:id/conversations_row_contact_name",
            "com.whatsapp.w4b:id/conversations_row_contact_name",
            "com.whatsapp:id/contact_name",
            "com.whatsapp.w4b:id/contact_name",
        )

    val actionModeDeleteIds =
        setOf(
            "com.whatsapp:id/menuitem_conversations_delete",
            "com.whatsapp.w4b:id/menuitem_conversations_delete",
            "com.whatsapp:id/delete",
            "com.whatsapp.w4b:id/delete",
            "com.whatsapp:id/delete_chat",
            "com.whatsapp.w4b:id/delete_chat",
            "com.whatsapp:id/action_delete",
            "com.whatsapp.w4b:id/action_delete",
        )

    val overflowMenuIds =
        setOf(
            "com.whatsapp:id/menuitem_overflow",
            "com.whatsapp.w4b:id/menuitem_overflow",
        )

    val confirmDialogPositiveIds =
        setOf(
            "android:id/button1",
            "com.whatsapp:id/confirm_delete_button",
            "com.whatsapp.w4b:id/confirm_delete_button",
        )

    val confirmDialogNegativeIds =
        setOf(
            "android:id/button2",
        )

    val deleteMediaCheckboxIds =
        setOf(
            "com.whatsapp:id/delete_media_checkbox",
            "com.whatsapp.w4b:id/delete_media_checkbox",
            "com.whatsapp:id/checkbox",
            "com.whatsapp.w4b:id/checkbox",
        )

    val conversationScreenMarkerIds =
        setOf(
            "com.whatsapp:id/entry",
            "com.whatsapp.w4b:id/entry",
            "com.whatsapp:id/conversation_contact_name",
            "com.whatsapp.w4b:id/conversation_contact_name",
        )

    val pinnedBadgeIds =
        setOf(
            "com.whatsapp:id/conversations_row_pin_icon",
            "com.whatsapp.w4b:id/conversations_row_pin_icon",
        )

    val chatsTabIds =
        setOf(
            "com.whatsapp:id/tab_chats",
            "com.whatsapp.w4b:id/tab_chats",
        )

    val archivedRowIds =
        setOf(
            "com.whatsapp:id/archived_row",
            "com.whatsapp.w4b:id/archived_row",
        )
}

/**
 * Localized UI string dictionary used as Tier-2 selector fallback when view IDs change.
 */
object WhatsAppStringsMap {
    data class LocaleStrings(
        val deleteChatLabels: Set<String>,
        val deleteConfirmLabels: Set<String>,
        val cancelLabels: Set<String>,
        val overflowDescriptions: Set<String>,
        val archivedLabels: Set<String>,
        val deleteDialogMarkers: Set<String>,
    )

    private val perLocale: Map<String, LocaleStrings> =
        mapOf(
            "en" to
                LocaleStrings(
                    deleteChatLabels = setOf("delete chat", "delete chats", "delete"),
                    deleteConfirmLabels = setOf("delete chat", "delete"),
                    cancelLabels = setOf("cancel"),
                    overflowDescriptions = setOf("more options", "more"),
                    archivedLabels = setOf("archived"),
                    deleteDialogMarkers = setOf("delete this chat", "delete chat"),
                ),
            "hi" to
                LocaleStrings(
                    deleteChatLabels = setOf("चैट मिटाएं", "मिटाएं", "delete chat"),
                    deleteConfirmLabels = setOf("चैट मिटाएं", "मिटाएं", "delete"),
                    cancelLabels = setOf("रद्द करें", "cancel"),
                    overflowDescriptions = setOf("अधिक विकल्प", "more options"),
                    archivedLabels = setOf("आर्काइव किया गया", "archived"),
                    deleteDialogMarkers = setOf("चैट मिटाएं", "delete this chat"),
                ),
            "es" to
                LocaleStrings(
                    deleteChatLabels = setOf("eliminar chat", "eliminar"),
                    deleteConfirmLabels = setOf("eliminar chat", "eliminar"),
                    cancelLabels = setOf("cancelar"),
                    overflowDescriptions = setOf("más opciones"),
                    archivedLabels = setOf("archivados"),
                    deleteDialogMarkers = setOf("eliminar este chat", "eliminar chat"),
                ),
            "de" to
                LocaleStrings(
                    deleteChatLabels = setOf("chat löschen", "löschen"),
                    deleteConfirmLabels = setOf("chat löschen", "löschen"),
                    cancelLabels = setOf("abbrechen"),
                    overflowDescriptions = setOf("weitere optionen"),
                    archivedLabels = setOf("archiviert"),
                    deleteDialogMarkers = setOf("diesen chat löschen", "chat löschen"),
                ),
            "fr" to
                LocaleStrings(
                    deleteChatLabels = setOf("supprimer la discussion", "supprimer"),
                    deleteConfirmLabels = setOf("supprimer", "supprimer la discussion"),
                    cancelLabels = setOf("annuler"),
                    overflowDescriptions = setOf("plus d'options"),
                    archivedLabels = setOf("archivées"),
                    deleteDialogMarkers = setOf("supprimer cette discussion"),
                ),
            "pt" to
                LocaleStrings(
                    deleteChatLabels = setOf("apagar conversa", "apagar"),
                    deleteConfirmLabels = setOf("apagar conversa", "apagar"),
                    cancelLabels = setOf("cancelar"),
                    overflowDescriptions = setOf("mais opções"),
                    archivedLabels = setOf("arquivadas"),
                    deleteDialogMarkers = setOf("apagar esta conversa"),
                ),
            "ar" to
                LocaleStrings(
                    deleteChatLabels = setOf("حذف الدردشة", "حذف"),
                    deleteConfirmLabels = setOf("حذف الدردشة", "حذف"),
                    cancelLabels = setOf("إلغاء"),
                    overflowDescriptions = setOf("المزيد من الخيارات"),
                    archivedLabels = setOf("المؤرشفة"),
                    deleteDialogMarkers = setOf("حذف هذه الدردشة"),
                ),
        )

    fun resolve(locale: Locale = Locale.getDefault()): LocaleStrings {
        val current = perLocale[locale.language.lowercase()]
        val en = perLocale.getValue("en")
        return if (current == null || current === en) {
            en
        } else {
            LocaleStrings(
                deleteChatLabels = current.deleteChatLabels + en.deleteChatLabels,
                deleteConfirmLabels = current.deleteConfirmLabels + en.deleteConfirmLabels,
                cancelLabels = current.cancelLabels + en.cancelLabels,
                overflowDescriptions = current.overflowDescriptions + en.overflowDescriptions,
                archivedLabels = current.archivedLabels + en.archivedLabels,
                deleteDialogMarkers = current.deleteDialogMarkers + en.deleteDialogMarkers,
            )
        }
    }
}
