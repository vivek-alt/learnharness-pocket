package ai.learnharness.core.propositions

import java.text.Normalizer

internal actual fun normalizeNfkc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKC)
