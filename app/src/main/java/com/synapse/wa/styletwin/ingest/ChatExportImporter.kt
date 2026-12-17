package com.synapse.wa.styletwin.ingest

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.DraftOutcome
import com.synapse.wa.styletwin.data.db.ExchangePairEntity
import com.synapse.wa.styletwin.data.db.MessageDirection
import com.synapse.wa.styletwin.data.db.SampleSource
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import com.synapse.wa.styletwin.data.db.TypingStatEntity
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.di.StyleTwinDaoBundle
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import com.synapse.wa.styletwin.domain.ml.EmbeddingService
import com.synapse.wa.styletwin.domain.safety.StyleSafetyGate
import com.synapse.wa.styletwin.domain.style.TextGraphemeUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome stats returned after selective WhatsApp export or manual sample ingestion. */
data class ExportImportSummary(
    val chatKey: String,
    val samplesInserted: Int,
    val pairsIndexed: Int,
    val sensitiveFlaggedCount: Int,
    val latencyObservations: Int,
)

/**
 * Multi-source Style Twin ingestion pipeline enforcing:
 * - Strict feature flag + per-contact consent >= [ConsentLevel.LEARN_ONLY]
 * - User confirmation of "Which participant name is YOU?"
 * - SHA-256 deduplication, sensitive-sample marking, and exchange-pair embedding
 */
@Singleton
class ChatExportImporter
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val db: SynapseDatabase,
        private val parser: ChatExportParser,
        private val consentRepository: ConsentRepository,
        private val daos: StyleTwinDaoBundle,
        private val embeddingService: EmbeddingService,
        private val safetyGate: StyleSafetyGate,
        private val prefs: StyleTwinPreferences,
        private val timeProvider: TimeProvider,
        private val dispatchers: DispatcherProvider,
    ) {
        suspend fun previewExportFromUri(
            uri: Uri,
            filenameHint: String,
        ): AppResult<ParsedChatExport> =
            withContext(dispatchers.io) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        parser.parse(stream, filenameHint)
                    } ?: error("Unable to open export stream")
                }.fold(
                    onSuccess = { AppResult.Success(it) },
                    onFailure = { AppResult.Failure(AppError.StorageIo("Failed to read chat export", it)) },
                )
            }

        suspend fun previewExportText(rawText: String): ParsedChatExport =
            withContext(dispatchers.default) {
                ByteArrayInputStream(rawText.toByteArray(StandardCharsets.UTF_8)).use {
                    parser.parseTextStream(it)
                }
            }

        suspend fun importParsedChat(
            parsed: ParsedChatExport,
            chatKey: String,
            selfParticipantNames: Set<String>,
            source: SampleSource = SampleSource.CHAT_EXPORT,
        ): AppResult<ExportImportSummary> =
            withContext(dispatchers.default) {
                val state = prefs.current()
                if (!state.styleTwinEnabled) {
                    return@withContext AppResult.Failure(
                        AppError.SafetyGateRejected("Enable Style Twin master flag before importing samples"),
                    )
                }
                val level = consentRepository.getEffectiveLevel(chatKey)
                if (!level.isAtLeast(ConsentLevel.LEARN_ONLY)) {
                    return@withContext AppResult.Failure(
                        AppError.SafetyGateRejected("Contact consent level must be >= LEARN_ONLY to import"),
                    )
                }
                val normalizedSelf =
                    selfParticipantNames
                        .map { it.trim().lowercase() }
                        .filter { it.isNotEmpty() }
                        .toSet()
                if (normalizedSelf.isEmpty()) {
                    return@withContext AppResult.Failure(
                        AppError.DataConflict("Confirm which participant name is YOU before importing"),
                    )
                }
                val consentRecord = consentRepository.getConsentRecord(chatKey)!!
                val nowMs = timeProvider.nowMs()
                val expiresAtMs = nowMs + state.retentionDays * MILLIS_PER_DAY

                val samplesToInsert = ArrayList<StyleSampleEntity>(parsed.messages.size)
                var sensitiveCount = 0
                for (msg in parsed.messages) {
                    val normBody = TextGraphemeUtils.normalizeNfc(msg.body).trim()
                    if (normBody.isEmpty()) continue
                    val dir =
                        if (msg.senderName.trim().lowercase() in normalizedSelf) {
                            MessageDirection.OUTBOUND
                        } else {
                            MessageDirection.INBOUND
                        }
                    val sensitive = safetyGate.isSensitiveForLearning(normBody)
                    if (sensitive) sensitiveCount++
                    val hash = sha256Hex("${dir.name}|${msg.timestampMs}|$normBody")
                    samplesToInsert +=
                        StyleSampleEntity(
                            chatKey = chatKey,
                            sampleHash = hash,
                            source = source,
                            direction = dir,
                            textBody = normBody,
                            isSensitiveFlagged = sensitive,
                            timestampMs = msg.timestampMs,
                            createdAtMs = nowMs,
                            expiresAtMs = expiresAtMs,
                        )
                }

                val pairBuild =
                    buildPairsAndLatencies(
                        parsed.messages,
                        normalizedSelf,
                        chatKey,
                        consentRecord.clusterTag,
                        expiresAtMs,
                    )

                var insertedCount = 0
                db.withTransaction {
                    val rowIds = daos.sampleDao.insertAllIgnore(samplesToInsert)
                    insertedCount = rowIds.count { it > 0L }
                    daos.sampleDao.trimExcessForChat(chatKey, MAX_SAMPLES_PER_CONTACT)
                    if (pairBuild.pairs.isNotEmpty()) {
                        daos.exchangePairDao.upsertPairs(pairBuild.pairs)
                        daos.exchangePairDao.trimToGlobalCap(ConsentRepository.MAX_GLOBAL_EXCHANGE_VECTORS)
                    }
                    if (pairBuild.latenciesMs.isNotEmpty()) {
                        upsertLatencyStats(chatKey, pairBuild.latenciesMs, nowMs)
                    }
                }
                AppResult.Success(
                    ExportImportSummary(
                        chatKey = chatKey,
                        samplesInserted = insertedCount,
                        pairsIndexed = pairBuild.pairs.size,
                        sensitiveFlaggedCount = sensitiveCount,
                        latencyObservations = pairBuild.latenciesMs.size,
                    ),
                )
            }

        suspend fun ingestManualPaste(
            chatKey: String,
            sampleLines: List<String>,
        ): AppResult<ExportImportSummary> {
            val state = prefs.current()
            val effective = consentRepository.getEffectiveLevel(chatKey)
            if (!state.styleTwinEnabled || !effective.isAtLeast(ConsentLevel.LEARN_ONLY)) {
                return AppResult.Failure(AppError.SafetyGateRejected("Consent >= LEARN_ONLY required"))
            }
            val nowMs = timeProvider.nowMs()
            val expiresAtMs = nowMs + state.retentionDays * MILLIS_PER_DAY
            val entities =
                sampleLines.mapIndexedNotNull { idx, raw ->
                    val body = TextGraphemeUtils.normalizeNfc(raw).trim()
                    if (body.isEmpty()) return@mapIndexedNotNull null
                    val sensitive = safetyGate.isSensitiveForLearning(body)
                    StyleSampleEntity(
                        chatKey = chatKey,
                        sampleHash = sha256Hex("MANUAL|$body"),
                        source = SampleSource.MANUAL_PASTE,
                        direction = MessageDirection.OUTBOUND,
                        textBody = body,
                        isSensitiveFlagged = sensitive,
                        timestampMs = nowMs - ((sampleLines.size - idx) * 60_000L),
                        createdAtMs = nowMs,
                        expiresAtMs = expiresAtMs,
                    )
                }
            val inserted = daos.sampleDao.insertAllIgnore(entities).count { it > 0L }
            daos.sampleDao.trimExcessForChat(chatKey, MAX_SAMPLES_PER_CONTACT)
            return AppResult.Success(
                ExportImportSummary(chatKey, inserted, 0, entities.count { it.isSensitiveFlagged }, 0),
            )
        }

        suspend fun recordDraftFeedback(
            draftId: String,
            inboundContext: String,
            outcome: DraftOutcome,
            finalEditedText: String? = null,
        ): AppResult<Unit> =
            withContext(dispatchers.default) {
                val existingDraft =
                    daos.draftAuditDao.getDraftById(draftId)
                        ?: return@withContext AppResult.Failure(AppError.DataConflict("Draft not found: $draftId"))
                daos.draftAuditDao.updateDraftOutcome(draftId, outcome, finalEditedText)
                val chosenText = (finalEditedText ?: existingDraft.generatedText).trim()
                if (chosenText.isEmpty() || outcome == DraftOutcome.REJECTED) {
                    return@withContext AppResult.Success(Unit)
                }
                val level = consentRepository.getEffectiveLevel(existingDraft.chatKey)
                if (!level.isAtLeast(ConsentLevel.LEARN_ONLY)) {
                    return@withContext AppResult.Success(Unit)
                }
                val record =
                    consentRepository.getConsentRecord(existingDraft.chatKey)
                        ?: return@withContext AppResult.Success(Unit)
                val nowMs = timeProvider.nowMs()
                val state = prefs.current()
                val expiresAtMs = nowMs + state.retentionDays * MILLIS_PER_DAY
                val weight = if (outcome == DraftOutcome.EDITED) WEIGHT_EDITED else WEIGHT_ACCEPTED
                val sensitive =
                    safetyGate.isSensitiveForLearning(chosenText) ||
                        safetyGate.isSensitiveForLearning(inboundContext)

                daos.sampleDao.insertAllIgnore(
                    listOf(
                        StyleSampleEntity(
                            chatKey = existingDraft.chatKey,
                            sampleHash = sha256Hex("FEEDBACK|$nowMs|$chosenText"),
                            source = SampleSource.DRAFT_FEEDBACK,
                            direction = MessageDirection.OUTBOUND,
                            textBody = chosenText,
                            isSensitiveFlagged = sensitive,
                            timestampMs = nowMs,
                            createdAtMs = nowMs,
                            expiresAtMs = expiresAtMs,
                        ),
                    ),
                )
                if (!sensitive && inboundContext.isNotBlank()) {
                    val vec = embeddingService.embed(inboundContext)
                    val pairHash = sha256Hex("${inboundContext.trim()}=>$chosenText")
                    daos.exchangePairDao.upsertPairs(
                        listOf(
                            ExchangePairEntity(
                                chatKey = existingDraft.chatKey,
                                clusterTag = record.clusterTag,
                                inboundContext = inboundContext.trim().take(240),
                                userReply = chosenText.take(280),
                                pairHash = pairHash,
                                embeddingBlob = embeddingService.packFloatArray(vec.values),
                                embeddingDim = vec.values.size,
                                embedderVersion = vec.version,
                                feedbackWeight = weight,
                                timestampMs = nowMs,
                                expiresAtMs = expiresAtMs,
                            ),
                        ),
                    )
                }
                AppResult.Success(Unit)
            }

        private data class PairBuildResult(
            val pairs: List<ExchangePairEntity>,
            val latenciesMs: List<Long>,
        )

        private fun buildPairsAndLatencies(
            messages: List<ParsedExportMessage>,
            normalizedSelf: Set<String>,
            chatKey: String,
            clusterTag: com.synapse.wa.styletwin.data.db.ClusterTag,
            expiresAtMs: Long,
        ): PairBuildResult {
            val pairs = mutableListOf<ExchangePairEntity>()
            val latencies = mutableListOf<Long>()
            var idx = 0
            while (idx < messages.size) {
                if (messages[idx].senderName.trim().lowercase() in normalizedSelf) {
                    idx++
                    continue
                }
                val inStart = idx
                while (idx < messages.size && messages[idx].senderName.trim().lowercase() !in normalizedSelf) {
                    idx++
                }
                val lastIn = messages[idx - 1]
                val inboundText =
                    messages.subList(inStart, idx)
                        .takeLast(2)
                        .joinToString(" / ") { TextGraphemeUtils.normalizeNfc(it.body).trim() }

                val outStart = idx
                idx = advanceOutboundBurstEnd(messages, idx, normalizedSelf)
                if (outStart < idx) {
                    maybeBuildPair(
                        inboundText = inboundText,
                        lastInMs = lastIn.timestampMs,
                        outMessages = messages.subList(outStart, idx),
                        chatKey = chatKey,
                        clusterTag = clusterTag,
                        expiresAtMs = expiresAtMs,
                        latenciesOut = latencies,
                    )?.let { pairs += it }
                }
            }
            return PairBuildResult(pairs, latencies)
        }

        private fun advanceOutboundBurstEnd(
            messages: List<ParsedExportMessage>,
            startIdx: Int,
            normalizedSelf: Set<String>,
        ): Int {
            var idx = startIdx
            while (idx < messages.size && messages[idx].senderName.trim().lowercase() in normalizedSelf) {
                if (idx > startIdx && (messages[idx].timestampMs - messages[idx - 1].timestampMs) > BURST_GAP_MS) {
                    break
                }
                idx++
            }
            return idx
        }

        private fun maybeBuildPair(
            inboundText: String,
            lastInMs: Long,
            outMessages: List<ParsedExportMessage>,
            chatKey: String,
            clusterTag: com.synapse.wa.styletwin.data.db.ClusterTag,
            expiresAtMs: Long,
            latenciesOut: MutableList<Long>,
        ): ExchangePairEntity? {
            val firstOut = outMessages.first()
            val deltaMs = firstOut.timestampMs - lastInMs
            if (deltaMs !in MIN_VALID_LATENCY_MS..MAX_VALID_LATENCY_MS) return null
            latenciesOut += deltaMs
            val outText =
                outMessages
                    .take(3)
                    .joinToString(" ||| ") { TextGraphemeUtils.normalizeNfc(it.body).trim() }
            val safe =
                !safetyGate.isSensitiveForLearning(inboundText) &&
                    !safetyGate.isSensitiveForLearning(outText)
            if (!safe || inboundText.isBlank() || outText.isBlank()) return null
            val vec = embeddingService.embed(inboundText)
            return ExchangePairEntity(
                chatKey = chatKey,
                clusterTag = clusterTag,
                inboundContext = inboundText.take(240),
                userReply = outText.take(280),
                pairHash = sha256Hex("$inboundText=>$outText"),
                embeddingBlob = embeddingService.packFloatArray(vec.values),
                embeddingDim = vec.values.size,
                embedderVersion = vec.version,
                feedbackWeight = WEIGHT_EXPORT,
                timestampMs = firstOut.timestampMs,
                expiresAtMs = expiresAtMs,
            )
        }

        private suspend fun upsertLatencyStats(
            chatKey: String,
            latencies: List<Long>,
            nowMs: Long,
        ) {
            val sorted = latencies.sorted()
            val p25 = sorted[(sorted.size * 0.25).toInt().coerceIn(sorted.indices)]
            val med = sorted[sorted.size / 2]
            val p75 = sorted[(sorted.size * 0.75).toInt().coerceIn(sorted.indices)]
            val existing = daos.profileDao.getTypingStat(chatKey)
            daos.profileDao.upsertTypingStat(
                TypingStatEntity(
                    chatKey = chatKey,
                    medianReplyLatencyMs = med,
                    p25ReplyLatencyMs = p25,
                    p75ReplyLatencyMs = p75,
                    medianWpm = existing?.medianWpm ?: DEFAULT_WPM,
                    pauseRatio = existing?.pauseRatio ?: 0.15f,
                    correctionRate = existing?.correctionRate ?: 0.08f,
                    observationCount = (existing?.observationCount ?: 0) + sorted.size,
                    updatedAtMs = nowMs,
                ),
            )
        }

        companion object {
            const val MAX_SAMPLES_PER_CONTACT = 2_000
            const val BURST_GAP_MS = 12_000L
            const val MIN_VALID_LATENCY_MS = 1_500L
            const val MAX_VALID_LATENCY_MS = 12L * 3_600_000L
            const val WEIGHT_EXPORT = 1.0f
            const val WEIGHT_ACCEPTED = 1.5f
            const val WEIGHT_EDITED = 3.0f
            private const val MILLIS_PER_DAY = 86_400_000L
            private const val DEFAULT_WPM = 36f

            fun sha256Hex(raw: String): String {
                val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
                return bytes.joinToString("") { "%02x".format(it) }
            }
        }
    }
