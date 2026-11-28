package ai.learnharness.ui

import android.content.Context

/** SharedPreferences-backed device prefs (first-run tour). */
class AndroidUiPrefs(context: Context) : UiPrefs {
    private val prefs = context.getSharedPreferences("learnharness.ui", Context.MODE_PRIVATE)

    override fun onboardingDone(): Boolean = prefs.getBoolean("onboarding.done", false)

    override fun setOnboardingDone(done: Boolean) {
        prefs.edit().putBoolean("onboarding.done", done).apply()
    }
}
