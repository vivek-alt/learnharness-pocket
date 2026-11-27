package ai.learnharness.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ChatDao {
    @Query("SELECT * FROM chats WHERE id = :id")
    suspend fun get(id: String): ChatEntity?

    @Query("SELECT * FROM chats ORDER BY updatedAt DESC")
    suspend fun all(): List<ChatEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(chat: ChatEntity)

    @Query("DELETE FROM chats WHERE id = :id")
    suspend fun delete(id: String): Int
}

@Dao
interface ChatImageDao {
    @Query("SELECT * FROM chat_images WHERE chatId = :chatId")
    suspend fun forChat(chatId: String): List<ChatImageEntity>

    @Query("SELECT * FROM chat_images WHERE chatId = :chatId AND snapshotId = :snapshotId")
    suspend fun get(chatId: String, snapshotId: String): ChatImageEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(image: ChatImageEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(images: List<ChatImageEntity>)

    @Query("DELETE FROM chat_images WHERE chatId = :chatId")
    suspend fun deleteForChat(chatId: String)
}

@Dao
interface ChatSideChatDao {
    @Query("SELECT * FROM chat_side_chats WHERE chatId = :chatId ORDER BY position")
    suspend fun forChat(chatId: String): List<ChatSideChatEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(threads: List<ChatSideChatEntity>)

    @Query("DELETE FROM chat_side_chats WHERE chatId = :chatId")
    suspend fun deleteForChat(chatId: String)
}

@Dao
interface ChatUsageDao {
    @Query("SELECT * FROM chat_turn_usage WHERE chatId = :chatId ORDER BY rowId")
    suspend fun turns(chatId: String): List<ChatTurnUsageEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTurn(turn: ChatTurnUsageEntity)

    @Query("SELECT * FROM chat_extraction_usage WHERE chatId = :chatId ORDER BY rowId")
    suspend fun extractions(chatId: String): List<ChatExtractionUsageEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertExtraction(extraction: ChatExtractionUsageEntity)

    @Query("DELETE FROM chat_turn_usage WHERE chatId = :chatId")
    suspend fun deleteTurnsForChat(chatId: String)

    @Query("DELETE FROM chat_extraction_usage WHERE chatId = :chatId")
    suspend fun deleteExtractionsForChat(chatId: String)
}

@Dao
interface JobDao {
    @Query("SELECT * FROM jobs WHERE id = :id")
    suspend fun get(id: String): JobEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(job: JobEntity)

    @Query("SELECT * FROM jobs WHERE chatId = :chatId ORDER BY updatedAt DESC")
    suspend fun forChat(chatId: String): List<JobEntity>

    @Query(
        "SELECT * FROM jobs WHERE chatId = :chatId AND toolCallId = :toolCallId " +
            "ORDER BY updatedAt DESC LIMIT 1",
    )
    suspend fun byToolCall(chatId: String, toolCallId: String): JobEntity?

    @Query("DELETE FROM jobs WHERE chatId = :chatId")
    suspend fun deleteForChat(chatId: String): Int
}

@Dao
interface GraphDao {
    @Query("SELECT * FROM graph_nodes ORDER BY seq")
    suspend fun nodes(): List<GraphNodeLineEntity>

    @Insert
    suspend fun insertNodes(nodes: List<GraphNodeLineEntity>)

    @Query("DELETE FROM graph_nodes")
    suspend fun clearNodes()

    @Query("SELECT * FROM graph_chains ORDER BY seq")
    suspend fun chains(): List<GraphChainLineEntity>

    @Insert
    suspend fun insertChains(chains: List<GraphChainLineEntity>)

    @Query("DELETE FROM graph_chains")
    suspend fun clearChains()

    @Query("SELECT * FROM graph_checkpoints ORDER BY seq")
    suspend fun checkpoints(): List<GraphCheckpointLineEntity>

    @Insert
    suspend fun insertCheckpoints(checkpoints: List<GraphCheckpointLineEntity>)

    @Query("DELETE FROM graph_checkpoints")
    suspend fun clearCheckpoints()

    @Query("SELECT * FROM graph_coverage ORDER BY seq")
    suspend fun coverage(): List<GraphCoverageLineEntity>

    @Insert
    suspend fun insertCoverage(coverage: List<GraphCoverageLineEntity>)

    @Query("DELETE FROM graph_coverage")
    suspend fun clearCoverage()

    @Query("SELECT * FROM graph_sources ORDER BY id")
    suspend fun sources(): List<GraphSourceEntity>

    @Query("SELECT * FROM graph_sources WHERE id = :id")
    suspend fun source(id: String): GraphSourceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSource(source: GraphSourceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSources(sources: List<GraphSourceEntity>)

    @Query("DELETE FROM graph_sources")
    suspend fun clearSources()

    @Query("DELETE FROM graph_sources WHERE id IN (:ids)")
    suspend fun deleteSources(ids: List<String>): Int

    @Query("SELECT * FROM graph_positions")
    suspend fun positions(): List<GraphPositionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPositions(positions: List<GraphPositionEntity>)

    @Query("DELETE FROM graph_positions")
    suspend fun clearPositions()
}

@Dao
interface RenderSettingsDao {
    @Query("SELECT * FROM render_settings WHERE id = :id")
    suspend fun get(id: String): RenderSettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: RenderSettingsEntity)
}

@Dao
interface ReviewDao {
    /** Node-id order matches [ai.learnharness.core.ports.ReviewStore.readCards]. */
    @Query("SELECT * FROM review_cards ORDER BY nodeId")
    suspend fun all(): List<ReviewCardEntity>

    @Query("SELECT * FROM review_cards WHERE nodeId = :nodeId")
    suspend fun get(nodeId: String): ReviewCardEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(card: ReviewCardEntity)

    @Query("DELETE FROM review_cards WHERE nodeId = :nodeId")
    suspend fun delete(nodeId: String): Int
}
