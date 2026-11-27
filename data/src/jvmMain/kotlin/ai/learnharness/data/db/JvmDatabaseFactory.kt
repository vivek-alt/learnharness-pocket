package ai.learnharness.data.db

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

/**
 * JVM database factory (desktop/test target). The JVM Room actual takes the
 * file path directly; the bundled driver avoids a platform SQLite dependency.
 */
fun createJvmDatabase(path: String): LearnHarnessDatabase =
    Room.databaseBuilder<LearnHarnessDatabase>(
        name = path,
        factory = LearnHarnessDatabaseConstructor::initialize,
    )
        .setDriver(BundledSQLiteDriver())
        .addMigrations(REVIEW_MIGRATION_1_2)
        .build()
