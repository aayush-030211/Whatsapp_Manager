package com.synapse.wa.styletwin.domain.consent

import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Marker interface identifying an explicit UI-originated reply action (SUGGEST preview or APPROVE send). */
interface ReplyUiOrigin {
    val actionTag: String
}

/** UI click origin emitted when user explicitly approves/inserts a draft in Reply Studio or Notification. */
data class ExplicitReplyApprovalOrigin(
    override val actionTag: String,
    val approvedAtMs: Long,
) : ReplyUiOrigin

/**
 * Cryptographically-bound single-use reply token completely isolated from deletion
 * [com.synapse.wa.domain.safety.ConfirmToken].
 * Constructor is `internal` so arbitrary background components or external callers cannot mint tokens.
 */
class ReplyConsentToken internal constructor(
    val tokenId: String,
    val chatKey: String,
    val consentLevel: ConsentLevel,
    val sampleDigest: String,
    val dailyQuotaWindow: Long,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val digest: String,
)

/**
 * Single-use token issuer and verifier enforcing:
 * - No overlap with deletion tokens
 * - Exact `(chatKey, consentLevel, sampleDigest, dailyQuotaWindow)` binding
 * - Nonce replay rejection and tight 120s TTL
 */
@Singleton
class ReplyConsentGate
    @Inject
    constructor(
        private val timeProvider: TimeProvider,
        private val prefs: StyleTwinPreferences,
    ) {
        private val activeTokens = ConcurrentHashMap<String, ReplyConsentToken>()
        private val consumedTokenIds = ConcurrentHashMap.newKeySet<String>()

        suspend fun issueSuggestToken(
            chatKey: String,
            draftBody: String,
        ): AppResult<ReplyConsentToken> =
            issueInternal(
                chatKey = chatKey,
                level = ConsentLevel.SUGGEST,
                sampleDigest = sha256Hex(draftBody),
            )

        suspend fun issueApproveToken(
            chatKey: String,
            draftBody: String,
            uiOrigin: ReplyUiOrigin,
        ): AppResult<ReplyConsentToken> {
            if (uiOrigin.actionTag.isBlank()) {
                return AppResult.Failure(AppError.SafetyGateRejected("Invalid reply UI origin"))
            }
            return issueInternal(
                chatKey = chatKey,
                level = ConsentLevel.APPROVE,
                sampleDigest = sha256Hex(draftBody),
            )
        }

        internal suspend fun issueAutoDispatchToken(
            chatKey: String,
            draftBody: String,
            enrolledGrantOriginValid: Boolean,
        ): AppResult<ReplyConsentToken> {
            if (!enrolledGrantOriginValid) {
                return AppResult.Failure(
                    AppError.SafetyGateRejected("AUTO dispatch requires verified hold-enrolled consent"),
                )
            }
            return issueInternal(
                chatKey = chatKey,
                level = ConsentLevel.AUTO,
                sampleDigest = sha256Hex(draftBody),
            )
        }

        fun validateAutoEnrollmentHold(holdOrigin: UiHoldGestureOrigin?): AppResult<Unit> {
            if (holdOrigin == null || holdOrigin.holdDurationMs < MIN_AUTO_HOLD_MS) {
                return AppResult.Failure(
                    AppError.SafetyGateRejected(
                        "AUTO mode requires >= ${MIN_AUTO_HOLD_MS}ms continuous Dithered Hold confirmation",
                    ),
                )
            }
            return AppResult.Success(Unit)
        }

        private suspend fun issueInternal(
            chatKey: String,
            level: ConsentLevel,
            sampleDigest: String,
        ): AppResult<ReplyConsentToken> {
            val state = prefs.current()
            if (!state.styleTwinEnabled) {
                return AppResult.Failure(AppError.SafetyGateRejected("Style Twin feature flag is disabled"))
            }
            if (state.globalPause && level != ConsentLevel.SUGGEST) {
                return AppResult.Failure(AppError.SafetyGateRejected("Style Twin is globally paused"))
            }
            val nowMs = timeProvider.nowMs()
            pruneExpired(nowMs)
            val epochDay = nowMs / MILLIS_PER_DAY
            val tokenId = UUID.randomUUID().toString()
            val expiresAtMs = nowMs + TOKEN_TTL_MS
            val digest = computeDigest(tokenId, chatKey, level, sampleDigest, epochDay, nowMs, expiresAtMs)
            val token =
                ReplyConsentToken(
                    tokenId = tokenId,
                    chatKey = chatKey,
                    consentLevel = level,
                    sampleDigest = sampleDigest,
                    dailyQuotaWindow = epochDay,
                    issuedAtMs = nowMs,
                    expiresAtMs = expiresAtMs,
                    digest = digest,
                )
            activeTokens[tokenId] = token
            return AppResult.Success(token)
        }

        suspend fun consumeToken(
            token: ReplyConsentToken,
            requiredLevel: ConsentLevel,
            expectedChatKey: String,
            draftBody: String,
        ): AppResult<Unit> {
            validateTokenPreconditions(token, requiredLevel, expectedChatKey, draftBody)?.let { err ->
                return AppResult.Failure(err)
            }
            val nowMs = timeProvider.nowMs()
            if (nowMs > token.expiresAtMs) {
                activeTokens.remove(token.tokenId)
                return AppResult.Failure(AppError.SafetyGateRejected("ReplyConsentToken expired"))
            }
            if (!consumedTokenIds.add(token.tokenId) || activeTokens.remove(token.tokenId) == null) {
                return AppResult.Failure(AppError.SafetyGateRejected("ReplyConsentToken missing or already spent"))
            }
            return AppResult.Success(Unit)
        }

        private suspend fun validateTokenPreconditions(
            token: ReplyConsentToken,
            requiredLevel: ConsentLevel,
            expectedChatKey: String,
            draftBody: String,
        ): AppError? {
            val state = prefs.current()
            val sampleDigest = sha256Hex(draftBody)
            val expectedDigest =
                computeDigest(
                    token.tokenId,
                    token.chatKey,
                    token.consentLevel,
                    token.sampleDigest,
                    token.dailyQuotaWindow,
                    token.issuedAtMs,
                    token.expiresAtMs,
                )
            return when {
                !state.styleTwinEnabled -> AppError.SafetyGateRejected("Style Twin feature flag disabled")
                state.globalPause && requiredLevel != ConsentLevel.SUGGEST ->
                    AppError.SafetyGateRejected("Global PAUSE TWIN active")
                token.chatKey != expectedChatKey || token.consentLevel != requiredLevel ->
                    AppError.SafetyGateRejected("Token chatKey/level mismatch")
                token.sampleDigest != sampleDigest ->
                    AppError.SafetyGateRejected("Draft text modified after token minting")
                expectedDigest != token.digest -> AppError.SafetyGateRejected("Token signature mismatch")
                else -> null
            }
        }

        fun revokeTokensForChat(chatKey: String) {
            activeTokens.entries.removeIf { it.value.chatKey == chatKey }
        }

        fun revokeAllTokens() {
            activeTokens.clear()
        }

        private fun pruneExpired(nowMs: Long) {
            activeTokens.entries.removeIf { it.value.expiresAtMs < nowMs }
        }

        companion object {
            const val TOKEN_TTL_MS = 120_000L
            const val MIN_AUTO_HOLD_MS = 1200L
            const val MILLIS_PER_DAY = 86_400_000L

            fun sha256Hex(raw: String): String {
                val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
                return bytes.joinToString("") { "%02x".format(it) }
            }

            private fun computeDigest(
                tokenId: String,
                chatKey: String,
                level: ConsentLevel,
                sampleDigest: String,
                day: Long,
                issuedAtMs: Long,
                expiresAtMs: Long,
            ): String = sha256Hex("$tokenId|$chatKey|${level.name}|$sampleDigest|$day|$issuedAtMs|$expiresAtMs")
        }
    }
