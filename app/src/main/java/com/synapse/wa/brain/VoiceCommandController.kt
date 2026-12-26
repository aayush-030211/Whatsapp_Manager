package com.synapse.wa.brain

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

/**
 * Safe wrapper around Android's [SpeechRecognizer] that prefers on-device recognition
 * (API 31+, minSdk 33) and gracefully falls back to `EXTRA_PREFER_OFFLINE` when needed.
 */
class VoiceCommandController(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var onFinalResult: ((String) -> Unit)? = null

    private val _uiState = MutableStateFlow(VoiceUiState(isAvailable = checkAvailability()))
    val uiState: StateFlow<VoiceUiState> = _uiState.asStateFlow()

    fun startListening(onResult: (String) -> Unit) {
        if (!checkAvailability()) {
            _uiState.update {
                it.copy(
                    isAvailable = false,
                    isListening = false,
                    partialText = "",
                    errorMessage = UNAVAILABLE_MESSAGE,
                )
            }
            return
        }

        onFinalResult = onResult
        runOnMain {
            val active = ensureRecognizer()
            if (active == null) {
                _uiState.update {
                    it.copy(
                        isAvailable = false,
                        isListening = false,
                        partialText = "",
                        errorMessage = UNAVAILABLE_MESSAGE,
                    )
                }
                return@runOnMain
            }
            _uiState.update {
                it.copy(isListening = true, partialText = "", errorMessage = null, isAvailable = true)
            }
            runCatching { active.startListening(buildRecognizerIntent()) }
                .onFailure {
                    _uiState.update { state ->
                        state.copy(
                            isListening = false,
                            partialText = "",
                            errorMessage = "Couldn't start voice input. Try tapping the mic again.",
                        )
                    }
                }
        }
    }

    fun stopListening() {
        runOnMain {
            runCatching { recognizer?.stopListening() }
            _uiState.update { it.copy(isListening = false) }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun destroy() {
        onFinalResult = null
        runOnMain {
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
            _uiState.update { it.copy(isListening = false, partialText = "") }
        }
    }

    private fun checkAvailability(): Boolean =
        runCatching {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) ||
                SpeechRecognizer.isRecognitionAvailable(appContext)
        }.getOrDefault(false)

    private fun ensureRecognizer(): SpeechRecognizer? {
        recognizer?.let { return it }
        val created =
            runCatching {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(appContext)
                }
            }.getOrNull() ?: return null
        created.setRecognitionListener(createListener())
        recognizer = created
        return created
    }

    private fun createListener(): RecognitionListener =
        object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                _uiState.update { it.copy(isListening = true, errorMessage = null) }
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) = Unit

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                _uiState.update { it.copy(isListening = false) }
            }

            override fun onError(error: Int) {
                val message = mapSpeechError(error)
                _uiState.update {
                    it.copy(
                        isListening = false,
                        partialText = "",
                        errorMessage = message,
                    )
                }
            }

            override fun onResults(results: Bundle?) {
                val transcript =
                    results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                _uiState.update { it.copy(isListening = false, partialText = "", errorMessage = null) }
                if (transcript.isNotEmpty()) {
                    onFinalResult?.invoke(transcript)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial =
                    partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                if (partial.isNotEmpty()) {
                    _uiState.update { it.copy(partialText = partial) }
                }
            }

            override fun onEvent(
                eventType: Int,
                params: Bundle?,
            ) = Unit
        }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun mapSpeechError(errorCode: Int): String =
        when (errorCode) {
            SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that — try speaking a bit closer."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard. Tap the mic to try again."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                "Microphone permission is needed for voice commands."
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording issue. Please check your microphone."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice engine is busy. Try again in a moment."
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            -> "Offline speech model unavailable right now. You can type instead."
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
            -> "This language isn't downloaded for offline voice yet."
            else -> "Voice input stopped unexpectedly. Please try again or type."
        }

    companion object {
        private const val UNAVAILABLE_MESSAGE =
            "Voice recognition isn't available on this device. You can type your command instead."

        /** Builds a standard offline-preferred speech recognition intent for recognizer or fallback launchers. */
        fun buildRecognizerIntent(): Intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            }
    }
}

/** UI state emitted by [VoiceCommandController]. */
data class VoiceUiState(
    val isListening: Boolean = false,
    val partialText: String = "",
    val errorMessage: String? = null,
    val isAvailable: Boolean = true,
)
