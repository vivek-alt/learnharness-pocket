package ai.learnharness.data.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

/**
 * Android database factory. The Android Room actual requires a Context, so
 * construction lives here rather than in commonMain. The bundled driver keeps
 * Android on the same SQLite build as the JVM target.
 */
fun createAndroidDatabase(context: Context, name: String): LearnHarnessDatabase =
    Room.databaseBuilder<LearnHarnessDatabase>(
        context.applicationContext,
        name,
        factory = LearnHarnessDatabaseConstructor::initialize,
    )
        .setDriver(BundledSQLiteDriver())
        .addMigrations(REVIEW_MIGRATION_1_2)
        .build()
