package ai.learnharness.ui

/**
 * Device-local UI preferences that are not part of the portable settings
 * record: the first-run tour. Kept behind a seam so `commonMain` stays
 * Android-free and the JVM preview path can opt out.
 */
interface UiPrefs {
    fun onboardingDone(): Boolean
    fun setOnboardingDone(done: Boolean)
}

/** Preview / desktop default: no tour. */
object NoUiPrefs : UiPrefs {
    override fun onboardingDone(): Boolean = true
    override fun setOnboardingDone(done: Boolean) = Unit
}
