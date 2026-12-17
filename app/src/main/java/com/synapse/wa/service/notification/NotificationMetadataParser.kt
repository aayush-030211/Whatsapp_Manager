package com.synapse.wa.service.notification

import android.app.Notification
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.synapse.wa.data.db.MediaType
import com.synapse.wa.domain.spam.TransientNotificationSignal
import java.security.MessageDigest
import java.text.Normalizer
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Extracts MessagingStyle metadata from WhatsApp & WhatsApp Business notifications.
 * Message bodies are held solely in transient memory for classification and never returned
 * to persistent layers.
 */
@Singleton
class NotificationMetadataParser
    @Inject
    constructor() {
        fun parse(
            sbn: StatusBarNotification,
            localSalt: String,
        ): TransientNotificationSignal? {
            val extras = extractWhatsAppExtras(sbn) ?: return null
            val notification = sbn.notification
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            val isGroup =
                extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) ||
                    (style?.isGroupConversation == true)

            val displayTitle = extractDisplayTitle(style, extras) ?: return null
            val latestMessage = style?.messages?.lastOrNull()
            val senderName =
                latestMessage?.person?.name?.toString()?.trim()
                    ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()
                    ?: displayTitle
            val bodyText =
                latestMessage?.text?.toString()
                    ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                    ?: ""

            val timestampMs = latestMessage?.timestamp?.takeIf { it > 0L } ?: sbn.postTime
            val chatKey = buildChatKey(sbn.packageName, isGroup, displayTitle.lowercase(), localSalt)
            return TransientNotificationSignal(
                dedupeKey = sha256Hex("${sbn.key}:$timestampMs:${bodyText.length}:${bodyText.hashCode()}"),
                chatKey = chatKey,
                sourcePackage = sbn.packageName,
                displayTitle = displayTitle,
                isGroup = isGroup,
                senderSaltedHash = sha256Hex("$localSalt:$senderName").take(16),
                timestampMs = timestampMs,
                mediaTypeHint = detectMediaHint(bodyText, latestMessage?.dataMimeType),
                transientBodyForClassifierOnly = bodyText,
                isUnknownSender = looksLikeUnsavedPhoneOrPromoSender(displayTitle, senderName),
            )
        }

        private fun extractWhatsAppExtras(sbn: StatusBarNotification): Bundle? {
            if (sbn.packageName !in WHATSAPP_PACKAGES) return null
            val notification = sbn.notification ?: return null
            val isSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
            return if (isSummary) null else notification.extras
        }

        private fun extractDisplayTitle(
            style: NotificationCompat.MessagingStyle?,
            extras: Bundle,
        ): String? {
            val rawTitle =
                style?.conversationTitle?.toString()
                    ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
                    ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                    ?: return null
            return Normalizer.normalize(rawTitle.trim(), Normalizer.Form.NFC).takeIf { it.isNotBlank() }
        }

        fun detectMediaHint(
            text: String,
            mimeType: String?,
        ): MediaType? = detectMimeMediaHint(mimeType) ?: detectTextMediaHint(text)

        private fun detectMimeMediaHint(mimeType: String?): MediaType? {
            val mime = mimeType?.lowercase().orEmpty()
            return when {
                mime.startsWith("image/gif") -> MediaType.GIF
                mime.startsWith("image/") -> MediaType.IMAGE
                mime.startsWith("video/") -> MediaType.VIDEO
                mime.startsWith("audio/") -> MediaType.AUDIO
                mime.startsWith("application/") -> MediaType.DOCUMENT
                else -> null
            }
        }

        private fun detectTextMediaHint(text: String): MediaType? {
            val lower = text.lowercase()
            val hasVideoCue =
                lower.contains("🎥") ||
                    lower.contains("📹") ||
                    VIDEO_HINT_REGEX.containsMatchIn(lower)
            return when {
                lower.contains("📷") || IMAGE_HINT_REGEX.containsMatchIn(lower) -> MediaType.IMAGE
                hasVideoCue -> MediaType.VIDEO
                lower.contains("📄") || DOCUMENT_HINT_REGEX.containsMatchIn(lower) -> MediaType.DOCUMENT
                lower.contains("🎤") || VOICE_HINT_REGEX.containsMatchIn(lower) -> MediaType.VOICE_NOTE
                lower.contains("🎵") || AUDIO_HINT_REGEX.containsMatchIn(lower) -> MediaType.AUDIO
                GIF_HINT_REGEX.containsMatchIn(lower) -> MediaType.GIF
                else -> null
            }
        }

        private fun looksLikeUnsavedPhoneOrPromoSender(
            title: String,
            sender: String,
        ): Boolean {
            val target = if (title.startsWith("+") || title.firstOrNull()?.isDigit() == true) title else sender
            val digitsOnly = target.count { it.isDigit() }
            return digitsOnly >= 7 || PROMO_HEADER_HINT.containsMatchIn(target)
        }

        companion object {
            val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
            private val IMAGE_HINT_REGEX = Regex("""\b(photo|image)\b""")
            private val VIDEO_HINT_REGEX = Regex("""\bvideo\b""")
            private val DOCUMENT_HINT_REGEX = Regex("""\bdocument\b""")
            private val VOICE_HINT_REGEX = Regex("""\bvoice message\b""")
            private val AUDIO_HINT_REGEX = Regex("""\baudio\b""")
            private val GIF_HINT_REGEX = Regex("""\bgif\b""")
            private val PROMO_HEADER_HINT =
                Regex(
                    """\b(info|alert|promo|deals|verify|notice|offers|rewards)\b""",
                    RegexOption.IGNORE_CASE,
                )

            fun buildChatKey(
                sourcePackage: String,
                isGroup: Boolean,
                normalizedTitle: String,
                salt: String,
            ): String {
                val typeCode = if (isGroup) "G" else "D"
                val hash = sha256Hex("$salt:$sourcePackage:$typeCode:$normalizedTitle").take(20)
                return "$sourcePackage:$typeCode:$hash"
            }

            private fun sha256Hex(raw: String): String {
                val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
                return bytes.joinToString("") { "%02x".format(it) }
            }
        }
    }
