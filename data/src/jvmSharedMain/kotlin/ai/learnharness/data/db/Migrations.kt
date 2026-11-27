package ai.learnharness.data.db

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * v1 -> v2: add the FSRS review ledger (`review_cards`).
 *
 * A manual, additive migration rather than a destructive fallback: opening an
 * existing install must preserve chats, graph ledgers, jobs, and settings.
 * The column list/order matches [ReviewCardEntity]'s generated schema.
 *
 * Lives in `jvmSharedMain` (not `commonMain`) because the synchronous
 * [androidx.sqlite.execSQL] extension is only published for the JVM/Android
 * (non-web) targets; both platform database factories depend on this source
 * set.
 */
val REVIEW_MIGRATION_1_2: Migration = object : Migration(1, 2) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `review_cards` (" +
                "`nodeId` TEXT NOT NULL, " +
                "`due` INTEGER NOT NULL, " +
                "`stability` REAL, " +
                "`difficulty` REAL, " +
                "`reps` INTEGER NOT NULL, " +
                "`lapses` INTEGER NOT NULL, " +
                "`lastReview` INTEGER, " +
                "`state` TEXT NOT NULL, " +
                "`step` INTEGER, " +
                "PRIMARY KEY(`nodeId`))",
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_review_cards_due` " +
                "ON `review_cards` (`due`)",
        )
    }
}
