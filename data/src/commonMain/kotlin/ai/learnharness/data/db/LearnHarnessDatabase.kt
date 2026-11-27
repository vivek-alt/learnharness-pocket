package ai.learnharness.data.db

import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor

@Database(
    entities = [
        ChatEntity::class,
        ChatImageEntity::class,
        ChatSideChatEntity::class,
        ChatTurnUsageEntity::class,
        ChatExtractionUsageEntity::class,
        JobEntity::class,
        GraphNodeLineEntity::class,
        GraphChainLineEntity::class,
        GraphCheckpointLineEntity::class,
        GraphCoverageLineEntity::class,
        GraphSourceEntity::class,
        GraphPositionEntity::class,
        RenderSettingsEntity::class,
        ReviewCardEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
@ConstructedBy(LearnHarnessDatabaseConstructor::class)
abstract class LearnHarnessDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao
    abstract fun chatImageDao(): ChatImageDao
    abstract fun chatSideChatDao(): ChatSideChatDao
    abstract fun chatUsageDao(): ChatUsageDao
    abstract fun jobDao(): JobDao
    abstract fun graphDao(): GraphDao
    abstract fun renderSettingsDao(): RenderSettingsDao
    abstract fun reviewDao(): ReviewDao
}

/**
 * Room KMP constructor contract. Room's KSP processor generates the actual
 * implementation per target (android, jvm) from this expect declaration.
 */
expect object LearnHarnessDatabaseConstructor : RoomDatabaseConstructor<LearnHarnessDatabase>
