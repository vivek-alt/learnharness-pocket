package ai.learnharness.data.store

import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.data.db.LearnHarnessDatabase
import androidx.room.Transactor
import androidx.room.useWriterConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * The ports are synchronous by contract, while Room's DAOs are suspend and
 * must not touch the UI thread. Every store method blocks the caller on the
 * IO dispatcher — the composition root still owns the one-writer-per-store
 * discipline, and callers must not invoke stores from the main thread.
 */
internal inline fun <T> blockingIo(crossinline block: suspend () -> T): T =
    runBlocking(Dispatchers.IO) { block() }

/**
 * Room 2.7 KMP moved transaction control to the driver-level [Transactor]
 * (the old `RoomDatabase.withTransaction` KTX helper is gone in the common
 * artifact). A write connection is acquired once and DAO calls inside the
 * block reuse it through Room's coroutine context, so read-modify-write
 * sections are atomic.
 */
internal suspend fun <T> LearnHarnessDatabase.inWriteTransaction(block: suspend () -> T): T =
    useWriterConnection { transactor ->
        transactor.withTransaction<T>(Transactor.SQLiteTransactionType.IMMEDIATE) { block() }
    }

/** `chat_<base36-ms>_<uuid8>` — the reference's id-minting pattern. */
internal fun mintRecordId(prefix: String): String {
    val time = epochMillis().toString(36)
    val random = randomUuid().replace("-", "").take(8)
    return "${prefix}_${time}_$random"
}
