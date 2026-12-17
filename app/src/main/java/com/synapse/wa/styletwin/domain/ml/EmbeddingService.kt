package com.synapse.wa.styletwin.domain.ml

import android.content.Context
import com.google.mediapipe.tasks.text.textembedder.TextEmbedder
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ExchangePairDao
import com.synapse.wa.styletwin.data.db.ExchangePairEntity
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.style.TextGraphemeUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.runBlocking
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.exp
import kotlin.math.sqrt

/** Dense L2-normalized embedding output paired with model space version tag. */
data class DenseEmbedding(
    val values: FloatArray,
    val version: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DenseEmbedding) return false
        return version == other.version && values.contentEquals(other.values)
    }

    override fun hashCode(): Int = 31 * version + values.contentHashCode()
}

/** Ranked exchange pair retrieved via semantic similarity, recency decay, and feedback weight. */
data class RetrievedExchangePair(
    val entity: ExchangePairEntity,
    val cosineSimilarity: Float,
    val combinedScore: Float,
    val isClusterPeer: Boolean,
)

/**
 * Offline multilingual embedding engine supporting:
 * 1) Zero-bloat built-in FNV-1a signed subword + character n-gram feature hash embedder (`256`-dim)
 * 2) Optional MediaPipe `TextEmbedder` `.tflite` asset imported via SAF (`version = 2`)
 * Enforces strict contact isolation (same chatKey first; safe cluster peers secondary).
 */
@Singleton
class EmbeddingService
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val exchangePairDao: ExchangePairDao,
        private val prefs: StyleTwinPreferences,
        private val timeProvider: TimeProvider,
    ) : AutoCloseable {
        private val lock = Any()
        private var loadedEmbedderPath: String? = null
        private var mediaPipeEmbedder: TextEmbedder? = null

        fun embed(rawText: String): DenseEmbedding {
            val normalized = TextGraphemeUtils.normalizeNfc(rawText).trim()
            if (normalized.isEmpty()) {
                return DenseEmbedding(FloatArray(HASH_EMBEDDING_DIM), EMBEDDER_VERSION_HASH)
            }
            tryMediaPipeEmbed(normalized)?.let { return it }
            return DenseEmbedding(computeMultilingualFeatureHash(normalized), EMBEDDER_VERSION_HASH)
        }

        suspend fun retrieveTopPairs(
            chatKey: String,
            clusterTag: ClusterTag,
            queryText: String,
            k: Int = DEFAULT_TOP_K,
        ): List<RetrievedExchangePair> {
            val queryVec = embed(queryText)
            val nowMs = timeProvider.nowMs()

            val sameChat = exchangePairDao.getForChat(chatKey, limit = MAX_SCAN_PER_BUCKET)
            val primaryRanked =
                scoreBucket(sameChat, queryVec, nowMs, isClusterPeer = false)
            if (primaryRanked.size >= k && primaryRanked.first().cosineSimilarity >= 0.25f) {
                return primaryRanked.take(k)
            }

            val clusterPeers =
                exchangePairDao.getForCluster(clusterTag, limit = MAX_SCAN_PER_BUCKET)
                    .filter { it.chatKey != chatKey }
            val peerRanked = scoreBucket(clusterPeers, queryVec, nowMs, isClusterPeer = true)

            val combined =
                (primaryRanked + peerRanked)
                    .distinctBy { it.entity.pairHash }
                    .sortedByDescending { it.combinedScore }
            if (combined.isNotEmpty()) return combined.take(k)

            val globalFallback =
                exchangePairDao.getRecentGlobal(limit = MAX_SCAN_PER_BUCKET)
                    .filter { it.chatKey != chatKey }
            return scoreBucket(globalFallback, queryVec, nowMs, isClusterPeer = true).take(k)
        }

        private fun scoreBucket(
            candidates: List<ExchangePairEntity>,
            query: DenseEmbedding,
            nowMs: Long,
            isClusterPeer: Boolean,
        ): List<RetrievedExchangePair> =
            candidates.mapNotNull { candidate ->
                val vec =
                    if (candidate.embedderVersion == query.version &&
                        candidate.embeddingDim == query.values.size
                    ) {
                        unpackFloatArray(candidate.embeddingBlob, candidate.embeddingDim)
                    } else if (query.version == EMBEDDER_VERSION_HASH &&
                        candidate.embedderVersion == EMBEDDER_VERSION_HASH
                    ) {
                        unpackFloatArray(candidate.embeddingBlob, candidate.embeddingDim)
                    } else {
                        // Re-embed transiently into active space if user toggled optional .tflite embedder
                        embed(candidate.inboundContext).values
                    }
                val sim = cosineSimilarity(query.values, vec).coerceIn(-1f, 1f)
                val ageDays = ((nowMs - candidate.timestampMs).coerceAtLeast(0L) / MILLIS_PER_DAY.toFloat())
                val recency = exp(-0.025f * ageDays)
                val feedbackBoost = candidate.feedbackWeight.coerceIn(0.2f, 3.0f)
                val peerPenalty = if (isClusterPeer) 0.88f else 1.0f
                val score = ((0.85f * sim) + (0.15f * recency)) * (0.75f + 0.25f * feedbackBoost) * peerPenalty
                RetrievedExchangePair(candidate, sim, score, isClusterPeer)
            }.sortedByDescending { it.combinedScore }

        fun packFloatArray(values: FloatArray): ByteArray {
            val buf = ByteBuffer.allocate(values.size * 4).order(ByteOrder.BIG_ENDIAN)
            for (v in values) buf.putFloat(v)
            return buf.array()
        }

        fun unpackFloatArray(
            bytes: ByteArray,
            expectedDim: Int,
        ): FloatArray {
            val actual = minOf(expectedDim, bytes.size / 4)
            val out = FloatArray(actual)
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            for (i in 0 until actual) {
                out[i] = buf.float
            }
            return out
        }

        fun cosineSimilarity(
            a: FloatArray,
            b: FloatArray,
        ): Float {
            val len = minOf(a.size, b.size)
            if (len == 0) return 0f
            var dot = 0f
            for (i in 0 until len) dot += a[i] * b[i]
            return dot
        }

        fun computeMultilingualFeatureHash(normalized: String): FloatArray {
            val vec = FloatArray(HASH_EMBEDDING_DIM)
            val lower = normalized.lowercase()
            val words = WORD_REGEX.findAll(lower).map { it.value }.toList()
            for (w in words) {
                addHashedFeature(vec, "w:$w", 1.4f)
                addCharNgrams(vec, w)
            }
            for (i in 0 until words.size - 1) {
                addHashedFeature(vec, "bg:${words[i]}_${words[i + 1]}", 1.1f)
            }
            for (occ in TextGraphemeUtils.extractEmojiOccurrences(normalized)) {
                addHashedFeature(vec, "em:${occ.grapheme}", 1.3f)
            }
            val scriptMix = TextGraphemeUtils.detectScriptDistribution(normalized)
            for ((script, share) in scriptMix) {
                addHashedFeature(vec, "sc:$script", share * 0.6f)
            }
            l2Normalize(vec)
            return vec
        }

        private fun addCharNgrams(
            vec: FloatArray,
            word: String,
        ) {
            val chars = "$$word$"
            for (n in 3..4) {
                for (i in 0..(chars.length - n)) {
                    addHashedFeature(vec, "c:${chars.substring(i, i + n)}", 0.7f)
                }
            }
        }

        private fun tryMediaPipeEmbed(text: String): DenseEmbedding? {
            val path = runBlocking { prefs.current().selectedEmbedderPath } ?: return null
            val file = File(path)
            if (!file.exists()) return null
            return synchronized(lock) {
                runCatching {
                    if (loadedEmbedderPath != path) {
                        mediaPipeEmbedder?.close()
                        mediaPipeEmbedder = TextEmbedder.createFromFile(context, file)
                        loadedEmbedderPath = path
                    }
                    val result = mediaPipeEmbedder?.embed(text)
                    val raw = result?.embeddingResult()?.embeddings()?.firstOrNull()?.floatEmbedding()
                    if (raw != null && raw.isNotEmpty()) {
                        l2Normalize(raw)
                        DenseEmbedding(raw, EMBEDDER_VERSION_MEDIAPIPE)
                    } else {
                        null
                    }
                }.onFailure { err ->
                    Timber.w(err, "MediaPipe TextEmbedder unavailable; using built-in multilingual hash")
                    mediaPipeEmbedder?.close()
                    mediaPipeEmbedder = null
                    loadedEmbedderPath = null
                }.getOrNull()
            }
        }

        override fun close() {
            synchronized(lock) {
                mediaPipeEmbedder?.close()
                mediaPipeEmbedder = null
                loadedEmbedderPath = null
            }
        }

        private fun addHashedFeature(
            vec: FloatArray,
            token: String,
            weight: Float,
        ) {
            val h1 = fnv1a32(token)
            val h2 = fnv1a32("s:$token")
            val bucket = (h1 and 0x7FFF_FFFF) % HASH_EMBEDDING_DIM
            val sign = if ((h2 and 1) == 0) 1f else -1f
            vec[bucket] += sign * weight
        }

        private fun fnv1a32(input: String): Int {
            var hash = 0x811C9DC5.toInt()
            for (ch in input) {
                hash = hash xor ch.code
                hash *= 0x01000193
            }
            return hash
        }

        private fun l2Normalize(vec: FloatArray) {
            var sumSq = 0f
            for (v in vec) sumSq += v * v
            val norm = sqrt(sumSq)
            if (norm > 1e-6f) {
                for (i in vec.indices) vec[i] /= norm
            }
        }

        companion object {
            const val HASH_EMBEDDING_DIM = 256
            const val EMBEDDER_VERSION_HASH = 1
            const val EMBEDDER_VERSION_MEDIAPIPE = 2
            const val DEFAULT_TOP_K = 5
            private const val MAX_SCAN_PER_BUCKET = 250
            private const val MILLIS_PER_DAY = 86_400_000L
            private val WORD_REGEX = Regex("""[\p{L}\p{N}_']+""")
        }
    }
