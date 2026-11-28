package ai.learnharness.ui

import androidx.compose.runtime.Composable

/**
 * The system back gesture / button.
 *
 * Compose Multiplatform 1.7's common back handler is still experimental, and
 * the app only ships an Android target, so the platform layer owns it: the
 * Android actual delegates to `BackHandler`, which routes through the
 * activity's OnBackPressedDispatcher — that is what makes the predictive-back
 * gesture animate into the previous screen instead of backgrounding the app.
 */
@Composable
expect fun SystemBackHandler(enabled: Boolean, onBack: () -> Unit)
