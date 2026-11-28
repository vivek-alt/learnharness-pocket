package ai.learnharness.ui

import androidx.compose.runtime.Composable

/**
 * Keeps the status/navigation bar icon contrast in step with the APP's theme,
 * which can differ from the system (Light forced while the OS is dark).
 * A no-op on platforms that own their own chrome.
 */
@Composable
expect fun SystemBarsAppearance(darkTheme: Boolean)
