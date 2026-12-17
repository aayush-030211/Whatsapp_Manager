package com.synapse.wa.styletwin.domain.ml

import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.crypto.CryptoResult
import com.synapse.wa.crypto.SynapseCryptoFacade
import com.synapse.wa.styletwin.data.db.ModelRuntimeType
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Optional `cloudOptIn` flavor implementation allowing user-supplied BYO Gemini key
 * sealed via Envelope v2 (`DEK_CLOUD_BYO` + `"cloud_byo_api_key"` AAD), strictly after
 * explicit disclosure modal consent.
 */
@Singleton
class FlavorCloudStyleProvider
    @Inject
    constructor(
        private val prefs: StyleTwinPreferences,
        private val cryptoFacade: SynapseCryptoFacade,
        private val timeProvider: TimeProvider,
        private val dispatchers: DispatcherProvider,
    ) : CloudOptInProviderHook {
        override val isAvailableInBuild: Boolean = true

        override suspend fun isConfigured(): Boolean {
            val state = prefs.current()
            if (!state.cloudOptInAcknowledged) return false
            val sealed = prefs.getWrappedCloudApiKeyBlob() ?: return false
            val raw =
                when (val res = cryptoFacade.unsealCloudByoKey(sealed)) {
                    is CryptoResult.Success -> res.value
                    is CryptoResult.Failure -> return false
                }
            val valid = raw.isNotEmpty()
            raw.fill(0)
            return valid
        }

        suspend fun saveApiKey(rawKey: String) {
            val trimmed = rawKey.trim()
            if (trimmed.isEmpty()) {
                prefs.saveWrappedCloudApiKeyBlob(null)
            } else {
                val bytes = trimmed.toByteArray(StandardCharsets.UTF_8)
                try {
                    when (val sealed = cryptoFacade.sealCloudByoKey(bytes)) {
                        is CryptoResult.Success -> prefs.saveWrappedCloudApiKeyBlob(sealed.value)
                        is CryptoResult.Failure ->
                            error("Failed to seal cloud BYO API key: ${sealed.error}")
                    }
                } finally {
                    bytes.fill(0)
                }
            }
        }

        override suspend fun sanitizedPayloadPreview(request: StyleGenerationRequest): String =
            "MODEL: gemini-2.5-flash (BYO KEY)\n---\n${request.systemPrompt}\n---\n${request.userPrompt}"

        override suspend fun generateWithByoKey(request: StyleGenerationRequest): StyleGenerationResponse? =
            withContext(dispatchers.io) {
                val state = prefs.current()
                if (!state.cloudOptInAcknowledged) return@withContext null
                val sealed = prefs.getWrappedCloudApiKeyBlob() ?: return@withContext null
                val keyBytes =
                    when (val res = cryptoFacade.unsealCloudByoKey(sealed)) {
                        is CryptoResult.Success -> res.value
                        is CryptoResult.Failure -> return@withContext null
                    }
                val apiKey = String(keyBytes, StandardCharsets.UTF_8)
                keyBytes.fill(0)
                val startedMs = timeProvider.nowMs()
                runCatching {
                    val endpoint =
                        URL(
                            "https://generativelanguage.googleapis.com/v1beta/models/" +
                                "gemini-2.5-flash:generateContent",
                        )
                    val conn =
                        (endpoint.openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 5_000
                            readTimeout = 8_000
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json")
                            setRequestProperty("x-goog-api-key", apiKey)
                        }
                    val payload =
                        JSONObject().apply {
                            put(
                                "contents",
                                JSONArray().put(
                                    JSONObject().apply {
                                        put(
                                            "parts",
                                            JSONArray().put(
                                                JSONObject().put(
                                                    "text",
                                                    "${request.systemPrompt}\n\n${request.userPrompt}",
                                                ),
                                            ),
                                        )
                                    },
                                ),
                            )
                        }
                    OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                        writer.write(payload.toString())
                    }
                    if (conn.responseCode !in 200..299) {
                        return@withContext null
                    }
                    val responseJson = conn.inputStream.bufferedReader().use { it.readText() }
                    val root = JSONObject(responseJson)
                    val text =
                        root.optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                            ?.optJSONObject(0)
                            ?.optString("text")
                            ?.trim()
                            .orEmpty()
                    if (text.isBlank()) {
                        null
                    } else {
                        StyleGenerationResponse(
                            runtimeType = ModelRuntimeType.CLOUD_BYO,
                            candidateText = text,
                            latencyMs = (timeProvider.nowMs() - startedMs).coerceAtLeast(1L),
                            didFallbackFromLlm = false,
                        )
                    }
                }.onFailure { err ->
                    Timber.w(err, "Cloud opt-in BYO generation failed")
                }.getOrNull()
            }
    }
