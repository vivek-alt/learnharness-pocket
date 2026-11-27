package ai.learnharness.data.platform

import ai.learnharness.core.util.Sha256
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

// The reference's new Date().toISOString(): UTC, always three fractional
// digits. A fixed-width stamp keeps lexicographic ordering == time ordering.
private val ISO_UTC: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

actual fun currentIsoTime(): String = ISO_UTC.format(Instant.now())

actual fun base64Sha256(data: String): String? = try {
    Sha256.hexOf(Base64.getDecoder().decode(data))
} catch (_: Exception) {
    null
}
