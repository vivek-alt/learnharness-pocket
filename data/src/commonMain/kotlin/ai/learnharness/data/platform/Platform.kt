package ai.learnharness.data.platform

/**
 * ISO-8601 UTC wall-clock time, the app's record timestamp format (the
 * reference's `new Date().toISOString()`). Both KMP targets are JVM-based,
 * so the actual lives in jvmSharedMain and uses java.time.
 */
expect fun currentIsoTime(): String

/**
 * Lowercase-hex SHA-256 of the base64-decoded [data], or null when [data] is
 * not valid base64. Used by the image-snapshot identity check.
 */
expect fun base64Sha256(data: String): String?
