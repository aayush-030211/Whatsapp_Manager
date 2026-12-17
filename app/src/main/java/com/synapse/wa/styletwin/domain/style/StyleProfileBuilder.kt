package com.synapse.wa.styletwin.domain.style

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentDao
import com.synapse.wa.styletwin.data.db.EmojiStatEntity
import com.synapse.wa.styletwin.data.db.StyleProfileDao
import com.synapse.wa.styletwin.data.db.StyleProfileEntity
import com.synapse.wa.styletwin.data.db.StyleSampleDao
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/** Resolved contact + fallback cluster DNA bundle consumed by [DraftGenerator] and Style DNA UI. */
data class ResolvedStyleProfile(
    val profile: StyleProfileEntity,
    val emojis: List<EmojiStatEntity>,
    val scriptMix: Map<String, Float>,
    val topSlang: List<String>,
    val laughTokens: List<String>,
    val greetings: List<String>,
    val signoffs: List<String>,
    val isClusterFallback: Boolean,
)

/**
 * Deterministic language-agnostic statistical, structural, emoji, and script-mix profiler.
 * Rebuilds per-chat (`chat:<chatKey>`), cluster (`cluster:<ClusterTag>`), and `cluster:GLOBAL` profiles.
 */
@Singleton
class StyleProfileBuilder
    @Inject
    constructor(
        private val sampleDao: StyleSampleDao,
        private val profileDao: StyleProfileDao,
        private val consentDao: ConsentDao,
        private val timeProvider: TimeProvider,
    ) {
        suspend fun rebuildAll(): Int {
            val nowMs = timeProvider.nowMs()
            val active = consentDao.getAllActive()
            var built = 0
            val clusterCounts = HashMap<ClusterTag, MutableList<StyleSampleEntity>>()

            for (record in active) {
                val samples = sampleDao.getOutboundCleanForChat(record.chatKey)
                if (samples.isNotEmpty()) {
                    val key = chatProfileKey(record.chatKey)
                    computeAndStore(key, record.clusterTag, samples, nowMs)
                    built++
                    clusterCounts.getOrPut(record.clusterTag) { mutableListOf() }.addAll(samples)
                }
            }

            for ((cluster, clusterSamples) in clusterCounts) {
                if (clusterSamples.isNotEmpty()) {
                    computeAndStore(clusterProfileKey(cluster), cluster, clusterSamples, nowMs)
                    built++
                }
            }

            val globalSamples = sampleDao.getAllOutboundClean(MAX_GLOBAL_SCAN)
            if (globalSamples.isNotEmpty()) {
                computeAndStore(GLOBAL_PROFILE_KEY, ClusterTag.GLOBAL, globalSamples, nowMs)
                built++
            }
            return built
        }

        suspend fun rebuildForChat(chatKey: String): ResolvedStyleProfile? {
            val nowMs = timeProvider.nowMs()
            val record = consentDao.getByChatKey(chatKey)
            val cluster = record?.clusterTag ?: ClusterTag.CASUAL
            val samples = sampleDao.getOutboundCleanForChat(chatKey)
            if (samples.isNotEmpty()) {
                computeAndStore(chatProfileKey(chatKey), cluster, samples, nowMs)
            }
            val clusterSamples = sampleDao.getOutboundCleanForCluster(cluster, MAX_GLOBAL_SCAN)
            if (clusterSamples.isNotEmpty()) {
                computeAndStore(clusterProfileKey(cluster), cluster, clusterSamples, nowMs)
            }
            val globalSamples = sampleDao.getAllOutboundClean(MAX_GLOBAL_SCAN)
            if (globalSamples.isNotEmpty()) {
                computeAndStore(GLOBAL_PROFILE_KEY, ClusterTag.GLOBAL, globalSamples, nowMs)
            }
            return resolveForChat(chatKey, cluster)
        }

        suspend fun resolveForChat(
            chatKey: String,
            fallbackCluster: ClusterTag,
        ): ResolvedStyleProfile? {
            val chatProfile = profileDao.getProfile(chatProfileKey(chatKey))
            if (chatProfile != null && chatProfile.sampleCount >= MIN_DIRECT_SAMPLES) {
                return hydrate(chatProfile, profileDao.getTopEmojis(chatProfile.profileKey), isFallback = false)
            }
            val clusterProfile = profileDao.getProfile(clusterProfileKey(fallbackCluster))
            if (clusterProfile != null && clusterProfile.sampleCount >= 5) {
                return hydrate(clusterProfile, profileDao.getTopEmojis(clusterProfile.profileKey), isFallback = true)
            }
            if (chatProfile != null) {
                return hydrate(chatProfile, profileDao.getTopEmojis(chatProfile.profileKey), isFallback = false)
            }
            val globalProfile = profileDao.getProfile(GLOBAL_PROFILE_KEY) ?: return null
            return hydrate(globalProfile, profileDao.getTopEmojis(GLOBAL_PROFILE_KEY), isFallback = true)
        }

        suspend fun computeAndStore(
            profileKey: String,
            clusterTag: ClusterTag,
            samples: List<StyleSampleEntity>,
            nowMs: Long,
        ): StyleProfileEntity {
            val sortedSamples = samples.sortedBy { it.timestampMs }
            val lengths = sortedSamples.map { TextGraphemeUtils.graphemeLength(it.textBody) }.sorted()
            val medianLength = lengths[lengths.size / 2]
            val p75Length = lengths[(lengths.size * 0.75).toInt().coerceIn(lengths.indices)]

            val burstStats = computeBurstStats(sortedSamples)
            val styleCounts = computeStyleMetrics(sortedSamples)
            val combinedBody = sortedSamples.joinToString(" ") { it.textBody }
            val scriptMixJson =
                JSONObject(TextGraphemeUtils.detectScriptDistribution(combinedBody)).toString()

            val profile =
                StyleProfileEntity(
                    profileKey = profileKey,
                    clusterTag = clusterTag,
                    sampleCount = sortedSamples.size,
                    medianLength = medianLength,
                    p75Length = p75Length,
                    splitProbability = burstStats.splitProbability,
                    medianBurstParts = burstStats.medianParts,
                    lowercaseRatio = styleCounts.lowercaseRatio,
                    periodDropRate = styleCounts.periodDropRate,
                    questionRepeatRate = styleCounts.questionRepeatRate,
                    exclamationRate = styleCounts.exclamationRate,
                    elongationRate = styleCounts.elongationRate,
                    emojiPerMsgRate = styleCounts.emojiPerMsgRate,
                    scriptMixJson = scriptMixJson,
                    topSlangJson = JSONArray(styleCounts.topSlang).toString(),
                    laughTokensJson = JSONArray(styleCounts.laughTokens).toString(),
                    greetingsJson = JSONArray(styleCounts.greetings).toString(),
                    signoffsJson = JSONArray(styleCounts.signoffs).toString(),
                    updatedAtMs = nowMs,
                )

            val emojiEntities =
                styleCounts.emojis.entries
                    .sortedByDescending { it.value.usageCount }
                    .take(24)
                    .map { (grapheme, acc) ->
                        EmojiStatEntity(
                            profileKey = profileKey,
                            grapheme = grapheme,
                            usageCount = acc.usageCount,
                            inlineCount = acc.inlineCount,
                            endCount = acc.endCount,
                            standaloneCount = acc.standaloneCount,
                            repeatCount = acc.repeatCount,
                            primaryContext = acc.topContext(),
                            updatedAtMs = nowMs,
                        )
                    }

            profileDao.replaceProfileWithEmojis(profile, emojiEntities)
            return profile
        }

        private data class BurstStats(
            val splitProbability: Float,
            val medianParts: Float,
        )

        private fun computeBurstStats(sortedSamples: List<StyleSampleEntity>): BurstStats {
            if (sortedSamples.isEmpty()) return BurstStats(0f, 1f)
            val burstSizes = mutableListOf<Int>()
            var idx = 0
            while (idx < sortedSamples.size) {
                var end = idx + 1
                while (end < sortedSamples.size &&
                    (sortedSamples[end].timestampMs - sortedSamples[end - 1].timestampMs) in 0L..12_000L
                ) {
                    end++
                }
                val explicitParts =
                    sortedSamples[idx].textBody.split("|||").size.coerceAtLeast(1)
                burstSizes += maxOf(end - idx, explicitParts)
                idx = end
            }
            val splitRatio = burstSizes.count { it > 1 }.toFloat() / burstSizes.size.toFloat()
            val sortedBursts = burstSizes.sorted()
            val medBurst = sortedBursts[sortedBursts.size / 2].toFloat()
            return BurstStats(splitRatio, medBurst)
        }

        private class EmojiAccumulator {
            var usageCount = 0
            var inlineCount = 0
            var endCount = 0
            var standaloneCount = 0
            var repeatCount = 0
            private val contexts = HashMap<String, Int>()

            fun record(
                pos: EmojiPosition,
                repeatLen: Int,
                contextTag: String,
            ) {
                usageCount++
                when (pos) {
                    EmojiPosition.INLINE -> inlineCount++
                    EmojiPosition.END -> endCount++
                    EmojiPosition.STANDALONE -> standaloneCount++
                }
                if (repeatLen > 1) repeatCount++
                contexts[contextTag] = (contexts[contextTag] ?: 0) + 1
            }

            fun topContext(): String = contexts.maxByOrNull { it.value }?.key ?: "CASUAL"
        }

        private data class ComputedMetrics(
            val lowercaseRatio: Float,
            val periodDropRate: Float,
            val questionRepeatRate: Float,
            val exclamationRate: Float,
            val elongationRate: Float,
            val emojiPerMsgRate: Float,
            val topSlang: List<String>,
            val laughTokens: List<String>,
            val greetings: List<String>,
            val signoffs: List<String>,
            val emojis: Map<String, EmojiAccumulator>,
        )

        private fun computeStyleMetrics(sortedSamples: List<StyleSampleEntity>): ComputedMetrics {
            val acc = MetricsAccumulator(sortedSamples.size.coerceAtLeast(1).toFloat())
            for ((idx, sample) in sortedSamples.withIndex()) {
                val txt = sample.textBody.trim()
                if (txt.isEmpty()) continue
                acc.recordSurfaceTraits(txt)
                acc.recordEmojis(txt)
                val tokens = WORD_TOKEN_REGEX.findAll(txt.lowercase()).map { it.value }.toList()
                acc.recordTokens(tokens)
                acc.recordThreadBoundaries(idx, sortedSamples, tokens)
            }
            return acc.build()
        }

        private class MetricsAccumulator(
            private val total: Float,
        ) {
            private var lowercaseCount = 0
            private var periodDroppedCount = 0
            private var questionRepeatCount = 0
            private var exclamationCount = 0
            private var elongationCount = 0
            private var emojiMsgsCount = 0
            private val tokenFreq = HashMap<String, Int>()
            private val laughFreq = HashMap<String, Int>()
            private val greetingFreq = HashMap<String, Int>()
            private val signoffFreq = HashMap<String, Int>()
            private val emojiMap = HashMap<String, EmojiAccumulator>()

            fun recordSurfaceTraits(txt: String) {
                val letters = txt.filter { it.isLetter() }
                if (letters.isNotEmpty() && letters.all { it.isLowerCase() }) lowercaseCount++
                if (!txt.endsWith(".")) periodDroppedCount++
                if (QUESTION_REPEAT_REGEX.containsMatchIn(txt)) questionRepeatCount++
                if (txt.contains('!')) exclamationCount++
                if (ELONGATION_REGEX.containsMatchIn(txt)) elongationCount++
            }

            fun recordEmojis(txt: String) {
                val ctx = TextGraphemeUtils.detectContextTag(txt)
                val emojis = TextGraphemeUtils.extractEmojiOccurrences(txt)
                if (emojis.isNotEmpty()) emojiMsgsCount++
                for (occ in emojis) {
                    emojiMap.getOrPut(occ.grapheme) { EmojiAccumulator() }
                        .record(occ.position, occ.repeatLength, ctx)
                }
            }

            fun recordTokens(tokens: List<String>) {
                for (tok in tokens) {
                    if (tok.length in 2..18 && tok !in STOP_WORDS && !tok.all { it.isDigit() }) {
                        tokenFreq[tok] = (tokenFreq[tok] ?: 0) + 1
                    }
                    if (LAUGH_TOKEN_REGEX.matches(tok)) {
                        laughFreq[tok] = (laughFreq[tok] ?: 0) + 1
                    }
                }
            }

            fun recordThreadBoundaries(
                idx: Int,
                samples: List<StyleSampleEntity>,
                tokens: List<String>,
            ) {
                if (tokens.isEmpty()) return
                val sample = samples[idx]
                val prevDelta = if (idx == 0) 0L else sample.timestampMs - samples[idx - 1].timestampMs
                if (idx == 0 || prevDelta > THREAD_GAP_MS) {
                    val opener = tokens.first()
                    if (opener in GREETING_SEED || opener.length <= 8) {
                        greetingFreq[opener] = (greetingFreq[opener] ?: 0) + 1
                    }
                }
                val isBeforeGap =
                    idx == samples.lastIndex ||
                        (samples[idx + 1].timestampMs - sample.timestampMs) > THREAD_GAP_MS
                if (isBeforeGap) {
                    val closer = tokens.takeLast(2).joinToString(" ")
                    if (closer.length <= 24) {
                        signoffFreq[closer] = (signoffFreq[closer] ?: 0) + 1
                    }
                }
            }

            fun build(): ComputedMetrics =
                ComputedMetrics(
                    lowercaseRatio = lowercaseCount / total,
                    periodDropRate = periodDroppedCount / total,
                    questionRepeatRate = questionRepeatCount / total,
                    exclamationRate = exclamationCount / total,
                    elongationRate = elongationCount / total,
                    emojiPerMsgRate = emojiMsgsCount / total,
                    topSlang = tokenFreq.entries.sortedByDescending { it.value }.take(14).map { it.key },
                    laughTokens = laughFreq.entries.sortedByDescending { it.value }.take(6).map { it.key },
                    greetings = greetingFreq.entries.sortedByDescending { it.value }.take(6).map { it.key },
                    signoffs = signoffFreq.entries.sortedByDescending { it.value }.take(6).map { it.key },
                    emojis = emojiMap,
                )
        }

        private fun hydrate(
            entity: StyleProfileEntity,
            emojis: List<EmojiStatEntity>,
            isFallback: Boolean,
        ): ResolvedStyleProfile =
            ResolvedStyleProfile(
                profile = entity,
                emojis = emojis,
                scriptMix = parseFloatMap(entity.scriptMixJson),
                topSlang = parseStringArray(entity.topSlangJson),
                laughTokens = parseStringArray(entity.laughTokensJson),
                greetings = parseStringArray(entity.greetingsJson),
                signoffs = parseStringArray(entity.signoffsJson),
                isClusterFallback = isFallback,
            )

        private fun parseFloatMap(json: String): Map<String, Float> =
            runCatching {
                val obj = JSONObject(json)
                val out = LinkedHashMap<String, Float>()
                for (key in obj.keys()) {
                    out[key] = obj.optDouble(key, 0.0).toFloat()
                }
                out
            }.getOrDefault(emptyMap())

        private fun parseStringArray(json: String): List<String> =
            runCatching {
                val arr = JSONArray(json)
                List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
            }.getOrDefault(emptyList())

        companion object {
            const val MIN_DIRECT_SAMPLES = 15
            const val GLOBAL_PROFILE_KEY = "cluster:GLOBAL"
            private const val MAX_GLOBAL_SCAN = 4_000
            private const val THREAD_GAP_MS = 2L * 3_600_000L

            fun chatProfileKey(chatKey: String): String = "chat:$chatKey"

            fun clusterProfileKey(clusterTag: ClusterTag): String = "cluster:${clusterTag.name}"

            private val QUESTION_REPEAT_REGEX = Regex("""\?\?+""")
            private val ELONGATION_REGEX = Regex("""(\p{L})\1{2,}""")
            private val WORD_TOKEN_REGEX = Regex("""[\p{L}\p{N}_']+""")
            private val LAUGH_TOKEN_REGEX = Regex("""(?:ha(ha)+|lmao|lmfao|lol|rofl|jaja+|xd+|hehe+)""")
            private val GREETING_SEED =
                setOf("hi", "hey", "hello", "yo", "sup", "gm", "gn", "namaste", "hola", "salam", "bro", "yaar")
            private val STOP_WORDS =
                setOf(
                    "the", "and", "for", "that", "this", "with", "you", "are", "was", "have",
                    "hai", "ko", "ke", "ka", "ki", "se", "me", "to", "in", "on", "is", "it", "of",
                )
        }
    }

/** Background idle-and-charging WorkManager job rebuilding Style DNA profiles & pruning expired data. */
@HiltWorker
class StyleProfileWorkWorker
    @AssistedInject
    constructor(
        @Assisted appContext: Context,
        @Assisted params: WorkerParameters,
        private val prefs: StyleTwinPreferences,
        private val profileBuilder: StyleProfileBuilder,
    ) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            if (!prefs.current().styleTwinEnabled) return Result.success()
            return runCatching {
                profileBuilder.rebuildAll()
                Result.success()
            }.getOrElse { Result.retry() }
        }

        companion object {
            private const val WORK_NAME = "synapse_style_profile_rebuild"

            fun enqueueIdleRebuild(context: Context) {
                val constraints =
                    Constraints.Builder()
                        .setRequiresCharging(true)
                        .setRequiresDeviceIdle(true)
                        .setRequiresBatteryNotLow(true)
                        .build()
                val req =
                    OneTimeWorkRequestBuilder<StyleProfileWorkWorker>()
                        .setConstraints(constraints)
                        .build()
                WorkManager.getInstance(context)
                    .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
            }
        }
    }
