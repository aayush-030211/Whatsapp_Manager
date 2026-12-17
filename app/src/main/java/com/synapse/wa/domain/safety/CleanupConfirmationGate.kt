package com.synapse.wa.domain.safety

import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.prefs.SynapsePreferences
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Marker interface restricted strictly to the Compose UI hold-to-confirm gesture surface.
 * Automated safety-gate tests fail if any Worker, Listener, RuleEngine, or Classifier implements it.
 */
interface UiHoldGestureOrigin {
    val holdDurationMs: Long
}

/**
 * Ephemeral proof minted strictly after a continuous >= 1200ms UI hold gesture completes.
 */
class HoldConfirmationProof internal constructor(
    val holdDurationMs: Long,
    val issuedAtMs: Long,
) {
    companion object {
        const val MIN_HOLD_DURATION_MS = 1_200L

        /**
         * Creates a [HoldConfirmationProof] exclusively from a [UiHoldGestureOrigin] inside `com.synapse.wa.ui.`.
         */
        fun fromUiOrigin(
            origin: UiHoldGestureOrigin,
            nowMs: Long,
        ): AppResult<HoldConfirmationProof> {
            val originPkg = origin::class.java.name
            if (!originPkg.startsWith("com.synapse.wa.ui.")) {
                return AppResult.Failure(
                    AppError.SafetyGateRejected("Non-UI caller rejected by Safety Gate: $originPkg"),
                )
            }
            if (origin.holdDurationMs < MIN_HOLD_DURATION_MS) {
                return AppResult.Failure(
                    AppError.SafetyGateRejected(
                        "Insufficient hold duration (${origin.holdDurationMs}ms < ${MIN_HOLD_DURATION_MS}ms)",
                    ),
                )
            }
            return AppResult.Success(
                HoldConfirmationProof(
                    holdDurationMs = origin.holdDurationMs,
                    issuedAtMs = nowMs,
                ),
            )
        }
    }
}

/**
 * Single-use authorization token required by `CleanupOrchestrator` & `WhatsAppUiAutomator`.
 * Constructor is `internal` so external callers cannot fabricate tokens.
 */
class ConfirmToken internal constructor(
    val tokenId: String,
    val targetQueueIds: List<Long>,
    val isDryRun: Boolean,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val payloadDigest: String,
) {
    private val consumed = AtomicBoolean(false)

    internal fun tryConsume(nowMs: Long): AppResult<Unit> {
        if (nowMs > expiresAtMs) {
            return AppResult.Failure(AppError.SafetyGateRejected("ConfirmToken expired"))
        }
        if (!consumed.compareAndSet(false, true)) {
            return AppResult.Failure(AppError.SafetyGateRejected("ConfirmToken already consumed"))
        }
        return AppResult.Success(Unit)
    }

    fun isSpent(): Boolean = consumed.get()
}

/**
 * Safety gate boundary enforcing explicit user confirmation, max-chats cap, expiry, and single-use consumption.
 */
@Singleton
class CleanupConfirmationGate
    @Inject
    constructor(
        private val timeProvider: TimeProvider,
    ) {
        /**
         * Mints a single-use [ConfirmToken] given a valid UI [proof], non-empty [selectedQueueIds],
         * and configured [maxChatsPerRun].
         */
        fun mintToken(
            proof: HoldConfirmationProof,
            selectedQueueIds: List<Long>,
            isDryRun: Boolean,
            maxChatsPerRun: Int,
        ): AppResult<ConfirmToken> {
            val nowMs = timeProvider.nowMs()
            if (proof.holdDurationMs < HoldConfirmationProof.MIN_HOLD_DURATION_MS) {
                return AppResult.Failure(AppError.SafetyGateRejected("Hold proof below minimum duration"))
            }
            if (nowMs - proof.issuedAtMs > PROOF_MAX_AGE_MS) {
                return AppResult.Failure(AppError.SafetyGateRejected("Hold proof expired before mint"))
            }
            val distinctIds = selectedQueueIds.distinct()
            if (distinctIds.isEmpty()) {
                return AppResult.Failure(AppError.SafetyGateRejected("No chats selected for cleanup"))
            }
            val boundedMax =
                maxChatsPerRun.coerceIn(
                    SynapsePreferences.MIN_CHATS_PER_RUN,
                    SynapsePreferences.HARD_MAX_CHATS_PER_RUN,
                )
            if (distinctIds.size > boundedMax) {
                return AppResult.Failure(
                    AppError.SafetyGateRejected("Selection ${distinctIds.size} exceeds maxChatsPerRun=$boundedMax"),
                )
            }
            val tokenId = UUID.randomUUID().toString()
            val digest = computeDigest(tokenId, distinctIds, isDryRun)
            return AppResult.Success(
                ConfirmToken(
                    tokenId = tokenId,
                    targetQueueIds = distinctIds,
                    isDryRun = isDryRun,
                    issuedAtMs = nowMs,
                    expiresAtMs = nowMs + TOKEN_TTL_MS,
                    payloadDigest = digest,
                ),
            )
        }

        /** Atomically consumes [token] if unexpired, unused, and matching its integrity digest. */
        fun consumeToken(token: ConfirmToken): AppResult<Unit> {
            val expectedDigest = computeDigest(token.tokenId, token.targetQueueIds, token.isDryRun)
            if (expectedDigest != token.payloadDigest) {
                return AppResult.Failure(AppError.SafetyGateRejected("ConfirmToken integrity digest mismatch"))
            }
            return token.tryConsume(timeProvider.nowMs())
        }

        private fun computeDigest(
            tokenId: String,
            ids: List<Long>,
            isDryRun: Boolean,
        ): String {
            val raw = "$tokenId|${ids.joinToString(",")}|$isDryRun"
            val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        companion object {
            const val TOKEN_TTL_MS = 120_000L
            const val PROOF_MAX_AGE_MS = 5_000L
        }
    }
