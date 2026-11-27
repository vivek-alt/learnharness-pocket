package ai.learnharness.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room schema for the LearnHarness persistence layer.
 *
 * JSON-COLUMN POLICY: contract-shaped payloads whose core readers/writers are
 * already JSON (LhMessage lists, plan trees, chat settings, usage entries,
 * graph lines, job records, render settings) are stored as TEXT containing
 * the exact `CoreJson` encoding of the core contract. This keeps the Kotlin
 * store wire-compatible with the reference's desktop JSON files and avoids a
 * second, lossy relational normalization of model-owned shapes. Small
 * identity/ordering fields that queries actually need (ids, timestamps,
 * status, kind) stay real columns and are indexed.
 *
 * See android/data/README.md for the schema rationale and migration notes.
 */

// ─── Chats ──────────────────────────────────────────────────────────────────

/** One session record; the message list is a JSON column on the record row. */
@Entity(tableName = "chats", indices = [Index("updatedAt")])
data class ChatEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: String,
    val updatedAt: String,
    /** "teach" | "practice" (absence in the desktop file reads as teach). */
    val kind: String,
    /** Always CURRENT_CHAT_VERSION when written by this build. */
    val version: Int,
    /** JSON array of [ai.learnharness.core.msg.LhMessage]. */
    val messagesJson: String,
    /** JSON [ai.learnharness.core.contracts.PlanTree], null when never authored. */
    val treeJson: String?,
    /** JSON [ai.learnharness.core.contracts.ChatSettings], null = defaults. */
    val settingsJson: String?,
)

/**
 * Session-local processed pictures, stored once per content hash. Kept out of
 * the chat row so a large base64 image never rewrites the record header.
 */
@Entity(
    tableName = "chat_images",
    primaryKeys = ["chatId", "snapshotId"],
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chatId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("chatId")],
)
data class ChatImageEntity(
    val chatId: String,
    /** SHA-256 of the decoded image bytes (the desktop record's map key). */
    val snapshotId: String,
    val mimeType: String,
    /** Base64 payload, exactly as the ImageSnapshot contract carries it. */
    val data: String,
    val width: Int,
    val height: Int,
)

/** One side-question thread; `position` preserves the record's list order. */
@Entity(
    tableName = "chat_side_chats",
    primaryKeys = ["chatId", "threadId"],
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chatId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("chatId")],
)
data class ChatSideChatEntity(
    val chatId: String,
    val threadId: String,
    val position: Int,
    /** JSON [ai.learnharness.core.contracts.SideChatThread]. */
    val json: String,
)

/** Append-only turn usage; unique per (chat, turn id) = idempotent append. */
@Entity(
    tableName = "chat_turn_usage",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chatId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["chatId", "turnId"], unique = true)],
)
data class ChatTurnUsageEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val chatId: String,
    val turnId: String,
    /** JSON [ai.learnharness.core.contracts.TurnUsage]. */
    val json: String,
)

/** Append-only extraction usage; unique per (chat, startedAt) = idempotent. */
@Entity(
    tableName = "chat_extraction_usage",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chatId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["chatId", "startedAt"], unique = true)],
)
data class ChatExtractionUsageEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val chatId: String,
    /** The run's registry startedAt (ms) — the idempotency key. */
    val startedAt: Long,
    /** JSON [ai.learnharness.core.contracts.ExtractionRunUsage]. */
    val json: String,
)

// ─── Jobs ───────────────────────────────────────────────────────────────────

@Entity(
    tableName = "jobs",
    indices = [Index("chatId"), Index(value = ["chatId", "toolCallId"])],
)
data class JobEntity(
    @PrimaryKey val id: String,
    val chatId: String,
    val toolCallId: String,
    val status: String,
    val createdAt: String,
    val updatedAt: String,
    /** JSON [ai.learnharness.core.contracts.JobRecord] — the full record. */
    val json: String,
)

// ─── Graph ledgers (append-only lines) ──────────────────────────────────────

/**
 * One node line. Duplicate `nodeId`s are intentional: a later session's
 * LINK-append (aliases + provenance) is another line, merged by core's read
 * derivation. `seq` is the append order.
 */
@Entity(tableName = "graph_nodes", indices = [Index("nodeId")])
data class GraphNodeLineEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val nodeId: String,
    /** JSON [ai.learnharness.core.contracts.GraphNode]. */
    val json: String,
)

/** One chain ASSERTION line; readers merge by (premises, conclusion). */
@Entity(tableName = "graph_chains", indices = [Index("chainId")])
data class GraphChainLineEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val chainId: String,
    /** JSON [ai.learnharness.core.contracts.GraphChain]. */
    val json: String,
)

/** sessions.jsonl — one emission checkpoint line per chat fold. */
@Entity(tableName = "graph_checkpoints", indices = [Index("chatId")])
data class GraphCheckpointLineEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val chatId: String,
    /** JSON [ai.learnharness.core.contracts.SessionCheckpoint]. */
    val json: String,
)

/** coverage.jsonl — one message-granular coverage line. */
@Entity(tableName = "graph_coverage", indices = [Index("chatId")])
data class GraphCoverageLineEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val chatId: String,
    val fp: String,
    /** JSON [ai.learnharness.core.contracts.CoverageEntry]. */
    val json: String,
)

/** sources.json — imported-notes bookkeeping, keyed by source id (upsert). */
@Entity(tableName = "graph_sources")
data class GraphSourceEntity(
    @PrimaryKey val id: String,
    /** JSON [ai.learnharness.core.contracts.NotesSource]. */
    val json: String,
)

/** positions.json — the layout ledger, nodeId → resting {x,y}. */
@Entity(tableName = "graph_positions")
data class GraphPositionEntity(
    @PrimaryKey val nodeId: String,
    val x: Double,
    val y: Double,
)

// ─── Render settings (graph-family JSON blob) ───────────────────────────────

@Entity(tableName = "render_settings")
data class RenderSettingsEntity(
    @PrimaryKey val id: String,
    /** JSON [ai.learnharness.core.render.GraphRenderSettings]. */
    val json: String,
)

// ─── Review (FSRS) ──────────────────────────────────────────────────────────

/**
 * Persisted FSRS state, one row per graph node — the scheduler's card identity
 * is `nodeId`, so an upsert replaces the whole card for that node. Columns
 * mirror [ai.learnharness.core.review.ReviewCard] field-for-field; `due` /
 * `lastReview` are UTC epoch milliseconds and `state` is the
 * [ai.learnharness.core.review.ReviewState] enum's Kotlin name. The `due` index
 * serves the due-queue scan.
 */
@Entity(tableName = "review_cards", indices = [Index("due")])
data class ReviewCardEntity(
    @PrimaryKey val nodeId: String,
    val due: Long,
    val stability: Double?,
    val difficulty: Double?,
    val reps: Int,
    val lapses: Int,
    val lastReview: Long?,
    val state: String,
    val step: Int?,
)
