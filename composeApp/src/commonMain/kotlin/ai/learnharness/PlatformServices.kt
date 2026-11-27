package ai.learnharness

import kotlinx.coroutines.flow.StateFlow

/**
 * Platform-service contracts consumed by the Compose UI.
 *
 * These interfaces are pure Kotlin on purpose: `commonMain` never imports an
 * Android type. The Android composition root supplies the implementations
 * (`androidMain`) and `App` degrades gracefully when one is absent (the
 * desktop/JVM preview path).
 */

/** Dictation (speech-to-text) lifecycle as the composer sees it. */
sealed interface DictationState {
    /** Not listening; nothing to show. */
    data object Idle : DictationState

    /** Recognition is running; [text] is the best partial transcript so far. */
    data class Listening(val text: String) : DictationState

    /** A final transcript is available; the composer appends it and calls
     *  [DictationController.clear]. */
    data class Result(val text: String) : DictationState

    /** Recognition failed (no match, no service, permission denied). */
    data class Failed(val message: String) : DictationState
}

/**
 * One-shot dictation session. [start] is idempotent while listening; the
 * implementation is responsible for its own runtime permission request.
 */
interface DictationController {
    val state: StateFlow<DictationState>
    val available: Boolean
    fun start()
    fun stop()

    /** Consume a final result or dismiss an error, returning to [DictationState.Idle]. */
    fun clear()
}

/** Read-aloud output (text-to-speech). */
interface SpeechOutput {
    val speaking: StateFlow<Boolean>
    val available: Boolean

    /** Speak [text], replacing any current utterance. */
    fun speak(text: String)
    fun stop()
}

/**
 * Biometric app lock. [enabled] mirrors the persisted user preference;
 * [unlocked] is the current session's gate. Implementations must fail open
 * when no biometric hardware/enrollment exists so the app never traps the
 * learner behind an unavailable prompt.
 */
interface AppLock {
    val enabled: StateFlow<Boolean>
    val unlocked: StateFlow<Boolean>
    val available: Boolean
    val lastError: StateFlow<String?>

    fun setEnabled(enabled: Boolean)

    /** Show the biometric prompt (no-op when unlocked/disabled). */
    fun requestUnlock()
}
