package ai.learnharness.platform

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import ai.learnharness.DictationController
import ai.learnharness.DictationState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Android SpeechRecognizer behind the pure [DictationController] contract.
 *
 * Owns its own RECORD_AUDIO permission request (registered in the activity's
 * onCreate window), so the Compose composer only starts/stops and renders
 * state. A missing recognition service degrades to [available] = false.
 */
class AndroidDictation(private val activity: ComponentActivity) : DictationController {
    private val _state = MutableStateFlow<DictationState>(DictationState.Idle)
    override val state: StateFlow<DictationState> = _state.asStateFlow()

    private val recognizer: SpeechRecognizer? =
        if (SpeechRecognizer.isRecognitionAvailable(activity)) {
            SpeechRecognizer.createSpeechRecognizer(activity)
        } else {
            null
        }

    override val available: Boolean get() = recognizer != null

    private var listening = false
    private var stopping = false

    private val permissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            beginListening()
        } else {
            _state.value = DictationState.Failed("Microphone permission is required for dictation.")
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            _state.value = DictationState.Listening("")
        }

        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            listening = false
            if (stopping) {
                stopping = false
                return
            }
            _state.value = DictationState.Failed(errorMessage(error))
        }

        override fun onResults(results: Bundle?) {
            listening = false
            if (stopping) {
                stopping = false
                return
            }
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            _state.value = if (text.isEmpty()) {
                DictationState.Failed("Didn't catch that — try again.")
            } else {
                DictationState.Result(text)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            if (!stopping) _state.value = DictationState.Listening(text)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    init {
        recognizer?.setRecognitionListener(listener)
    }

    override fun start() {
        if (recognizer == null) {
            _state.value = DictationState.Failed("Speech recognition isn't available on this device.")
            return
        }
        if (listening) return
        if (!hasAudioPermission()) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        beginListening()
    }

    private fun beginListening() {
        val engine = recognizer ?: return
        if (listening) return
        stopping = false
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName)
        }
        try {
            engine.startListening(intent)
            listening = true
            _state.value = DictationState.Listening("")
        } catch (err: Exception) {
            listening = false
            _state.value = DictationState.Failed("Could not start dictation: ${err.message ?: "unknown error"}")
        }
    }

    override fun stop() {
        if (!listening) {
            _state.value = DictationState.Idle
            return
        }
        stopping = true
        listening = false
        try {
            recognizer?.stopListening()
        } catch (_: Exception) {
            // The recognizer may already be gone; Idle is the honest state.
        }
        _state.value = DictationState.Idle
    }

    override fun clear() {
        if (listening) {
            stopping = true
            listening = false
            try {
                recognizer?.cancel()
            } catch (_: Exception) {
                // ignore
            }
        }
        _state.value = DictationState.Idle
    }

    fun close() {
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun errorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
        SpeechRecognizer.ERROR_CLIENT -> "Speech recognizer error."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required for dictation."
        SpeechRecognizer.ERROR_NETWORK -> "Network error during dictation."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout during dictation."
        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that — try again."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognition is busy."
        SpeechRecognizer.ERROR_SERVER -> "Speech service error."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected."
        else -> "Speech recognition error ($error)."
    }
}
