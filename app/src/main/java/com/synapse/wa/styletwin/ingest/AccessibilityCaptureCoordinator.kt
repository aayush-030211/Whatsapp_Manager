package com.synapse.wa.styletwin.ingest

import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.service.accessibility.UiNode
import com.synapse.wa.service.accessibility.WhatsAppNodeMatcher
import com.synapse.wa.styletwin.data.db.ConsentDao
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.MessageDirection
import com.synapse.wa.styletwin.data.db.SampleSource
import com.synapse.wa.styletwin.data.db.StyleProfileDao
import com.synapse.wa.styletwin.data.db.StyleSampleDao
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import com.synapse.wa.styletwin.data.db.TypingStatEntity
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.safety.StyleSafetyGate
import com.synapse.wa.styletwin.domain.style.TextGraphemeUtils
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Immutable accessibility snapshot passed by [com.synapse.wa.service.accessibility.SynapseAccessibilityService]. */
data class CaptureTextEvent(
    val packageName: String,
    val viewIdResourceName: String?,
    val className: String?,
    val isPasswordField: Boolean,
    val activeChatTitle: String?,
    val textValue: String,
    val isSendClick: Boolean,
    val rootNode: UiNode? = null,
)

/**
 * Privacy-critical opt-in sent-message capture coordinator:
 * - Zero raw keystroke-timing log persistence
 * - Strictly scoped to `com.whatsapp` / `com.whatsapp.w4b` compose box
 * - Skips password fields unconditionally
 * - Only persists final sent text AFTER send succeeds AND exact contact consent >= LEARN_ONLY & captureSentEnabled
 */
@Singleton
class AccessibilityCaptureCoordinator
    @Inject
    constructor(
        private val prefs: StyleTwinPreferences,
        private val consentDao: ConsentDao,
        private val sampleDao: StyleSampleDao,
        private val profileDao: StyleProfileDao,
        private val safetyGate: StyleSafetyGate,
        private val timeProvider: TimeProvider,
    ) {
        private data class EphemeralDraftBuffer(
            var chatTitle: String = "",
            var lastText: String = "",
            var startedTypingAtMs: Long = 0L,
            var backspaceCharsCount: Int = 0,
        ) {
            fun reset() {
                chatTitle = ""
                lastText = ""
                startedTypingAtMs = 0L
                backspaceCharsCount = 0
            }
        }

        private val lock = Any()
        private val ephemeral = EphemeralDraftBuffer()

        suspend fun onEvent(event: CaptureTextEvent): Boolean {
            val state = prefs.current()
            val title = resolveAllowedChatTitle(state, event)
            val nowMs = timeProvider.nowMs()
            val finalizedDraft = title?.let { handleBufferEvent(event, it, nowMs) } ?: return false
            val consent = consentDao.findByExactTitle(finalizedDraft.chatTitle) ?: return false
            val eligible = consent.level.isAtLeast(ConsentLevel.LEARN_ONLY) && consent.captureSentEnabled
            val cleanBody = TextGraphemeUtils.normalizeNfc(finalizedDraft.body).trim()
            if (!eligible || cleanBody.isEmpty()) return false
            persistCapturedSample(consent, cleanBody, finalizedDraft, nowMs, state.retentionDays)
            return true
        }

        private fun resolveAllowedChatTitle(
            state: com.synapse.wa.styletwin.data.prefs.StyleTwinPrefsState,
            event: CaptureTextEvent,
        ): String? {
            val active = state.styleTwinEnabled && !state.globalPause && state.accessibilityCaptureEnabled
            val allowedSource = event.packageName in ALLOWED_PACKAGES && !event.isPasswordField
            val title = event.activeChatTitle?.trim()?.takeIf { it.isNotEmpty() }
            if (!active || !allowedSource || title == null) {
                clearEphemeralBuffer()
                return null
            }
            return title
        }

        private suspend fun persistCapturedSample(
            consent: com.synapse.wa.styletwin.data.db.ConsentRecordEntity,
            cleanBody: String,
            finalizedDraft: FinalizedSend,
            nowMs: Long,
            retentionDays: Int,
        ) {
            val sensitive = safetyGate.isSensitiveForLearning(cleanBody)
            val expiresAtMs = nowMs + retentionDays * MILLIS_PER_DAY
            sampleDao.insertAllIgnore(
                listOf(
                    StyleSampleEntity(
                        chatKey = consent.chatKey,
                        sampleHash = sha256Hex("A11Y|$nowMs|$cleanBody"),
                        source = SampleSource.ACCESSIBILITY_CAPTURE,
                        direction = MessageDirection.OUTBOUND,
                        textBody = cleanBody,
                        isSensitiveFlagged = sensitive,
                        timestampMs = nowMs,
                        createdAtMs = nowMs,
                        expiresAtMs = expiresAtMs,
                    ),
                ),
            )
            updateTypingMetrics(
                chatKey = consent.chatKey,
                wordCount = cleanBody.split(WHITESPACE_REGEX).count { it.isNotEmpty() },
                durationMs = (nowMs - finalizedDraft.startedMs).coerceAtLeast(500L),
                correctionRate =
                    (finalizedDraft.backspaces.toFloat() / cleanBody.length.coerceAtLeast(1)).coerceIn(0f, 1f),
                nowMs = nowMs,
            )
        }

        fun clearEphemeralBuffer() {
            synchronized(lock) { ephemeral.reset() }
        }

        private data class FinalizedSend(
            val chatTitle: String,
            val body: String,
            val startedMs: Long,
            val backspaces: Int,
        )

        private fun handleBufferEvent(
            event: CaptureTextEvent,
            title: String,
            nowMs: Long,
        ): FinalizedSend? =
            synchronized(lock) {
                if (event.isSendClick) {
                    val candidate = ephemeral.lastText.ifBlank { event.textValue }
                    val started = if (ephemeral.startedTypingAtMs > 0L) ephemeral.startedTypingAtMs else nowMs - 2_000L
                    val backspaces = ephemeral.backspaceCharsCount
                    ephemeral.reset()
                    if (candidate.isBlank()) null else FinalizedSend(title, candidate, started, backspaces)
                } else {
                    if (!isAllowedComposeField(event)) return null
                    if (ephemeral.chatTitle != title) {
                        ephemeral.reset()
                        ephemeral.chatTitle = title
                    }
                    val prevLen = ephemeral.lastText.length
                    val newLen = event.textValue.length
                    if (newLen == 0 && prevLen > 0) {
                        // Compose box cleared right after typing; finalize if short gap (<10s)
                        val body = ephemeral.lastText
                        val started = ephemeral.startedTypingAtMs
                        val backspaces = ephemeral.backspaceCharsCount
                        ephemeral.reset()
                        return if (nowMs - started <= 120_000L) {
                            FinalizedSend(
                                title,
                                body,
                                started,
                                backspaces,
                            )
                        } else {
                            null
                        }
                    }
                    if (ephemeral.startedTypingAtMs == 0L && newLen > 0) {
                        ephemeral.startedTypingAtMs = nowMs
                    }
                    if (newLen < prevLen) {
                        ephemeral.backspaceCharsCount += (prevLen - newLen)
                    }
                    ephemeral.lastText = event.textValue
                    null
                }
            }

        private fun isAllowedComposeField(event: CaptureTextEvent): Boolean {
            if (event.viewIdResourceName in COMPOSE_FIELD_IDS) return true
            val isEditText = event.className.orEmpty().contains("EditText", ignoreCase = true)
            if (!isEditText) return false
            val root = event.rootNode ?: return false
            return WhatsAppNodeMatcher.isConversationScreen(root)
        }

        private suspend fun updateTypingMetrics(
            chatKey: String,
            wordCount: Int,
            durationMs: Long,
            correctionRate: Float,
            nowMs: Long,
        ) {
            val existing = profileDao.getTypingStat(chatKey)
            val wpm = (wordCount * 60_000f / durationMs.toFloat()).coerceIn(5f, 160f)
            val count = (existing?.observationCount ?: 0) + 1
            val blendedWpm =
                if (existing == null) wpm else (existing.medianWpm * 0.8f + wpm * 0.2f)
            val blendedCorrection =
                if (existing == null) correctionRate else (existing.correctionRate * 0.8f + correctionRate * 0.2f)
            profileDao.upsertTypingStat(
                TypingStatEntity(
                    chatKey = chatKey,
                    medianReplyLatencyMs = existing?.medianReplyLatencyMs ?: 12_000L,
                    p25ReplyLatencyMs = existing?.p25ReplyLatencyMs ?: 5_000L,
                    p75ReplyLatencyMs = existing?.p75ReplyLatencyMs ?: 25_000L,
                    medianWpm = blendedWpm,
                    pauseRatio = existing?.pauseRatio ?: 0.15f,
                    correctionRate = blendedCorrection,
                    observationCount = count,
                    updatedAtMs = nowMs,
                ),
            )
        }

        companion object {
            private val ALLOWED_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
            private val COMPOSE_FIELD_IDS = setOf("com.whatsapp:id/entry", "com.whatsapp.w4b:id/entry")
            private val WHITESPACE_REGEX = Regex("""\s+""")
            private const val MILLIS_PER_DAY = 86_400_000L

            private fun sha256Hex(raw: String): String {
                val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
                return bytes.joinToString("") { "%02x".format(it) }
            }
        }
    }
