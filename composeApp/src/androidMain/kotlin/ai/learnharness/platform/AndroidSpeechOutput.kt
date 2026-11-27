package ai.learnharness.platform

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import ai.learnharness.SpeechOutput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android TextToSpeech behind the pure [SpeechOutput] contract.
 *
 * The engine initializes asynchronously; the first [speak] is retained until
 * init completes. A device with no TTS engine reports [available] = false and
 * the UI hides the read-aloud action.
 */
class AndroidSpeechOutput(context: Context) : SpeechOutput {
    private val _speaking = MutableStateFlow(false)
    override val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private var engine: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null
    private val utteranceIds = AtomicInteger()

    init {
        engine = TextToSpeech(context.applicationContext) { status -> onInit(status) }
    }

    override val available: Boolean get() = ready

    private fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ready = false
            _speaking.value = false
            pending = null
            return
        }
        val textToSpeech = engine ?: return
        textToSpeech.language = Locale.getDefault()
        textToSpeech.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _speaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                _speaking.value = false
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                _speaking.value = false
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                _speaking.value = false
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                _speaking.value = false
            }
        })
        ready = true
        pending?.let { text ->
            pending = null
            speak(text)
        }
    }

    override fun speak(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val textToSpeech = engine
        if (textToSpeech == null || !ready) {
            pending = trimmed
            return
        }
        pending = null
        val result = textToSpeech.speak(
            trimmed,
            TextToSpeech.QUEUE_FLUSH,
            null,
            "lh-${utteranceIds.incrementAndGet()}",
        )
        _speaking.value = result == TextToSpeech.SUCCESS
    }

    override fun stop() {
        pending = null
        try {
            engine?.stop()
        } finally {
            _speaking.value = false
        }
    }

    fun close() {
        pending = null
        ready = false
        try {
            engine?.stop()
            engine?.shutdown()
        } catch (_: Exception) {
            // Engine teardown is best-effort.
        }
        engine = null
        _speaking.value = false
    }
}
