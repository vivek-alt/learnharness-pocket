package ai.learnharness.core.theme

import java.text.Normalizer

internal actual fun normalizeNfd(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD)
