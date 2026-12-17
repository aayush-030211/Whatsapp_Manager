package com.synapse.wa.styletwin.domain.ml

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.styletwin.data.db.ModelRuntimeType
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.style.ResolvedStyleProfile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Prompt + exemplar bundle passed to a [StyleModelProvider]. */
data class StyleGenerationRequest(
    val chatKey: String,
    val systemPrompt: String,
    val userPrompt: String,
    val profile: ResolvedStyleProfile?,
    val retrievedPairs: List<RetrievedExchangePair>,
    val retryHint: String? = null,
)

/** Raw text candidate emitted by a [StyleModelProvider] before post-processing and SafetyGate. */
data class StyleGenerationResponse(
    val runtimeType: ModelRuntimeType,
    val candidateText: String,
    val latencyMs: Long,
    val didFallbackFromLlm: Boolean = false,
)

/** Pluggable draft synthesis backend (`RetrievalOnly`, `LiteRT-LM`, or flavor-only `CloudBYO`). */
interface StyleModelProvider {
    val runtimeType: ModelRuntimeType

    suspend fun isReady(): Boolean

    suspend fun generateCandidate(request: StyleGenerationRequest): StyleGenerationResponse?

    fun unload()
}

/** Optional cloud provider hook implemented differently by `localOffline` vs `cloudOptIn` flavors. */
interface CloudOptInProviderHook {
    val isAvailableInBuild: Boolean

    suspend fun isConfigured(): Boolean

    suspend fun sanitizedPayloadPreview(request: StyleGenerationRequest): String

    suspend fun generateWithByoKey(request: StyleGenerationRequest): StyleGenerationResponse?
}

/**
 * Always-ready zero-network, zero-ML retrieval baseline selecting and ranking natural
 * few-shot replies from the contact's encrypted exemplar store (`< 60 ms`).
 */
@Singleton
class RetrievalOnlyStyleProvider
    @Inject
    constructor(
        private val timeProvider: TimeProvider,
    ) : StyleModelProvider {
        override val runtimeType: ModelRuntimeType = ModelRuntimeType.RETRIEVAL_ONLY

        override suspend fun isReady(): Boolean = true

        override suspend fun generateCandidate(request: StyleGenerationRequest): StyleGenerationResponse {
            val startedMs = timeProvider.nowMs()
            val pairs = request.retrievedPairs
            val selected =
                if (pairs.isNotEmpty()) {
                    val idx = if (request.retryHint != null && pairs.size > 1) 1 else 0
                    pairs[idx].entity.userReply
                } else {
                    synthesizeMinimalNaturalFallback(request.profile)
                }
            return StyleGenerationResponse(
                runtimeType = ModelRuntimeType.RETRIEVAL_ONLY,
                candidateText = selected,
                latencyMs = (timeProvider.nowMs() - startedMs).coerceAtLeast(1L),
                didFallbackFromLlm = false,
            )
        }

        override fun unload() = Unit

        private fun synthesizeMinimalNaturalFallback(profile: ResolvedStyleProfile?): String {
            val slang = profile?.topSlang.orEmpty()
            val ack = slang.firstOrNull { it in ACK_TOKENS } ?: "sounds good"
            val emoji =
                if ((profile?.profile?.emojiPerMsgRate ?: 0f) >= 0.3f) {
                    profile?.emojis?.firstOrNull()?.grapheme?.let { " $it" }.orEmpty()
                } else {
                    ""
                }
            return "$ack$emoji"
        }

        companion object {
            private val ACK_TOKENS = setOf("haan", "ok", "okay", "sure", "aight", "bet", "done", "yep", "sahi")
        }
    }

/**
 * On-device Gemma runtime backed by Google AI Edge `litertlm-android` (`.litertlm`).
 * Gated strictly on [ModelManager.verifyImportedModelIntegrity] + [DeviceBudgetSnapshot.canRunOnDeviceLlm],
 * enforces a hard 6s inference timeout, and auto-unloads after 180s idle or low-memory trim.
 */
@Singleton
class LiteRtLmStyleProvider
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val prefs: StyleTwinPreferences,
        private val modelManager: ModelManager,
        private val timeProvider: TimeProvider,
        private val dispatchers: DispatcherProvider,
    ) : StyleModelProvider {
        override val runtimeType: ModelRuntimeType = ModelRuntimeType.LITERT_LM

        private val lock = Any()
        private var engine: Engine? = null
        private var loadedPath: String? = null
        private var lastUsedAtMs: Long = 0L

        override suspend fun isReady(): Boolean {
            if (!modelManager.currentDeviceBudget().canRunOnDeviceLlm) return false
            return modelManager.verifyImportedModelIntegrity(SafModelRole.LLM_LITERT)
        }

        override suspend fun generateCandidate(request: StyleGenerationRequest): StyleGenerationResponse? =
            withContext(dispatchers.io) {
                if (!isReady()) return@withContext null
                val path = prefs.current().selectedModelPath ?: return@withContext null
                val startedMs = timeProvider.nowMs()

                val rawText =
                    runCatching {
                        withTimeout(HARD_TIMEOUT_MS) {
                            runInference(path, request)
                        }
                    }.onFailure { err ->
                        Timber.w(err, "LiteRT-LM generation failed; falling back")
                        unloadIfIdleOrFailed(force = true)
                    }.getOrNull()

                if (rawText.isNullOrBlank()) return@withContext null
                lastUsedAtMs = timeProvider.nowMs()
                StyleGenerationResponse(
                    runtimeType = ModelRuntimeType.LITERT_LM,
                    candidateText = rawText.trim(),
                    latencyMs = (lastUsedAtMs - startedMs).coerceAtLeast(1L),
                    didFallbackFromLlm = false,
                )
            }

        private fun runInference(
            modelPath: String,
            request: StyleGenerationRequest,
        ): String {
            synchronized(lock) {
                val activeEngine = ensureInitializedEngine(modelPath)
                val config =
                    ConversationConfig(
                        systemInstruction = Contents.of(request.systemPrompt),
                        samplerConfig = SamplerConfig(32, 0.9, 0.65, 42),
                    )
                activeEngine.createConversation(config).use { conversation ->
                    val prompt =
                        if (request.retryHint.isNullOrBlank()) {
                            request.userPrompt
                        } else {
                            "${request.userPrompt}\nRETRY_FOCUS: ${request.retryHint}"
                        }
                    val reply = conversation.sendMessage(Contents.of(prompt))
                    return reply.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString("") { it.text }
                        .trim()
                }
            }
        }

        private fun ensureInitializedEngine(modelPath: String): Engine {
            val current = engine
            if (current != null && loadedPath == modelPath && current.isInitialized()) {
                return current
            }
            unloadLocked()
            val cacheDir = File(context.cacheDir, "litertlm_cache").apply { mkdirs() }.absolutePath
            val backend =
                runCatching { Backend.GPU() }.getOrElse { Backend.CPU() }
            val cfg =
                EngineConfig(
                    modelPath = modelPath,
                    backend = backend,
                    visionBackend = null,
                    audioBackend = null,
                    maxNumTokens = MAX_TOKENS,
                    maxNumImages = null,
                    cacheDir = cacheDir,
                )
            return Engine(cfg).also {
                it.initialize()
                engine = it
                loadedPath = modelPath
            }
        }

        fun unloadIfIdleOrFailed(force: Boolean = false) {
            val now = timeProvider.nowMs()
            synchronized(lock) {
                if (force || (engine != null && (now - lastUsedAtMs) >= IDLE_UNLOAD_MS)) {
                    unloadLocked()
                }
            }
        }

        override fun unload() {
            synchronized(lock) { unloadLocked() }
        }

        private fun unloadLocked() {
            runCatching { engine?.close() }
            engine = null
            loadedPath = null
        }

        companion object {
            const val HARD_TIMEOUT_MS = 6_000L
            const val IDLE_UNLOAD_MS = 180_000L
            const val MAX_TOKENS = 512
        }
    }
