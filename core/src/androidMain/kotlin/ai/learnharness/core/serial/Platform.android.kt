package ai.learnharness.core.serial

import java.util.UUID

actual fun epochMillis(): Long = System.currentTimeMillis()

actual fun randomUuid(): String = UUID.randomUUID().toString()
