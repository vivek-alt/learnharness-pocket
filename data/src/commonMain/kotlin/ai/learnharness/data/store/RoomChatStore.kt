package ai.learnharness.data.store

import ai.learnharness.core.contracts.CURRENT_CHAT_VERSION
import ai.learnharness.core.contracts.ChatKind
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ChatSummary
import ai.learnharness.core.contracts.ExtractionRunUsage
import ai.learnharness.core.contracts.ImageSnapshot
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.contracts.SideChatThread
import ai.learnharness.core.contracts.TurnUsage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.activeProblemOf
import ai.learnharness.core.msg.danglingQuestionOf
import ai.learnharness.core.phase.phaseAt3Lh
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.data.db.ChatEntity
import ai.learnharness.data.db.ChatExtractionUsageEntity
import ai.learnharness.data.db.ChatImageEntity
import ai.learnharness.data.db.ChatSideChatEntity
import ai.learnharness.data.db.ChatTurnUsageEntity
import ai.learnharness.data.db.LearnHarnessDatabase
import ai.learnharness.data.platform.base64Sha256
import ai.learnharness.data.platform.currentIsoTime
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.builtins.ListSerializer

private val CHAT_ID_RE = Regex("^[A-Za-z0-9_-]+$")
private val SNAPSHOT_ID_RE = Regex("^[a-f0-9]{64}$")
private val messagesSerializer = ListSerializer(LhMessage.serializer())

/** The id-guarded filename discipline (no path characters in a record id). */
internal fun isValidChatId(id: String): Boolean = CHAT_ID_RE.matches(id)

/**
 * Room-backed [ChatStore]. One row per session; the native message list and
 * the smaller contract blobs are JSON columns, child entities carry images,
 * side threads, and the two append-only usage logs.
 *
 * Faithful behaviours kept from the reference adapter:
 *  - saveMessages bumps updatedAt; saveTree/saveSettings/rename/side threads
 *    do NOT (sidebar order must not churn).
 *  - turn/extraction appends are idempotent by their own keys.
 *  - image snapshots are validated by SHA-256 and never overwrite an existing
 *    snapshot.
 *  - a record stamped newer than CURRENT_CHAT_VERSION reads as absent.
 */
class RoomChatStore(private val db: LearnHarnessDatabase) : ChatStore {
    private val chats = db.chatDao()
    private val images = db.chatImageDao()
    private val sides = db.chatSideChatDao()
    private val usage = db.chatUsageDao()

    override fun createChat(title: String, kind: String?): ChatRecord {
        val now = currentIsoTime()
        val record = ChatRecord(
            id = mintRecordId("chat"),
            title = title.trim().ifEmpty { "Untitled session" },
            createdAt = now,
            updatedAt = now,
            kind = if (kind == "practice") ChatKind.PRACTICE else ChatKind.TEACH,
            version = CURRENT_CHAT_VERSION,
        )
        blockingIo {
            db.inWriteTransaction { writeHeader(record) }
        }
        return record
    }

    override fun getChat(id: String): ChatRecord? = blockingIo { loadRecord(id) }

    override fun listChats(): List<ChatSummary> = blockingIo {
        chats.all().mapNotNull { summarize(it) }
    }

    override fun saveMessages(id: String, messages: List<LhMessage>) {
        blockingIo {
            val record = loadRecord(id) ?: error("Chat not found: $id")
            writeHeader(record.copy(messages = messages, updatedAt = currentIsoTime()))
        }
    }

    override fun saveImageSnapshot(id: String, snapshotId: String, image: ImageSnapshot) {
        if (!SNAPSHOT_ID_RE.matches(snapshotId) || base64Sha256(image.data) != snapshotId) {
            throw IllegalArgumentException("Invalid image snapshot identity")
        }
        blockingIo {
            db.inWriteTransaction {
                chats.get(id) ?: error("Chat not found: $id")
                if (images.get(id, snapshotId) != null) return@inWriteTransaction
                images.insert(
                    ChatImageEntity(
                        chatId = id,
                        snapshotId = snapshotId,
                        mimeType = image.mimeType,
                        data = image.data,
                        width = image.width,
                        height = image.height,
                    ),
                )
            }
        }
    }

    override fun saveTree(id: String, tree: PlanTree) {
        blockingIo {
            val record = loadRecord(id) ?: error("Chat not found: $id")
            // NOT conversation activity: updatedAt stays put.
            writeHeader(record.copy(tree = tree))
        }
    }

    override fun appendTurnUsage(id: String, entry: TurnUsage) {
        blockingIo {
            chats.get(id) ?: error("Chat not found: $id")
            usage.insertTurn(
                ChatTurnUsageEntity(chatId = id, turnId = entry.id, json = encode(TurnUsage.serializer(), entry)),
            )
        }
    }

    override fun appendExtractionUsage(id: String, entry: ExtractionRunUsage) {
        blockingIo {
            chats.get(id) ?: error("Chat not found: $id")
            usage.insertExtraction(
                ChatExtractionUsageEntity(
                    chatId = id,
                    startedAt = entry.startedAt,
                    json = encode(ExtractionRunUsage.serializer(), entry),
                ),
            )
        }
    }

    override fun saveSettings(id: String, settings: ChatSettings) {
        blockingIo {
            val record = loadRecord(id) ?: error("Chat not found: $id")
            writeHeader(record.copy(settings = settings))
        }
    }

    override fun renameChat(id: String, title: String): ChatRecord {
        return blockingIo {
            val record = loadRecord(id) ?: error("Chat not found: $id")
            val next = record.copy(title = title.trim().ifEmpty { "Untitled session" })
            writeHeader(next)
            next
        }
    }

    override fun deleteChat(id: String): Boolean = blockingIo {
        db.inWriteTransaction {
            if (chats.get(id) == null) return@inWriteTransaction false
            // Explicit child cleanup (the FKs also cascade; this keeps the
            // count semantics independent of pragma state).
            images.deleteForChat(id)
            sides.deleteForChat(id)
            usage.deleteTurnsForChat(id)
            usage.deleteExtractionsForChat(id)
            chats.delete(id) > 0
        }
    }

    override fun updateSideChats(id: String, update: (List<SideChatThread>) -> List<SideChatThread>): List<SideChatThread>? =
        blockingIo {
            db.inWriteTransaction {
                chats.get(id) ?: return@inWriteTransaction null
                val current = loadSideChats(id) ?: return@inWriteTransaction null
                val next = update(current)
                sides.deleteForChat(id)
                if (next.isNotEmpty()) {
                    sides.insertAll(
                        next.mapIndexed { index, thread ->
                            ChatSideChatEntity(
                                chatId = id,
                                threadId = thread.id,
                                position = index,
                                json = encode(SideChatThread.serializer(), thread),
                            )
                        },
                    )
                }
                next
            }
        }

    /**
     * Whole-record upsert used by the desktop import helper (not part of the
     * port: imports write records the app never authored). Returns false for
     * an invalid id or a record stamped newer than this build understands.
     */
    fun importRecord(record: ChatRecord): Boolean {
        if (!CHAT_ID_RE.matches(record.id)) return false
        val version = record.version ?: CURRENT_CHAT_VERSION
        if (version > CURRENT_CHAT_VERSION) return false
        blockingIo {
            db.inWriteTransaction { writeFullRecord(record.copy(version = CURRENT_CHAT_VERSION)) }
        }
        return true
    }

    // ─── internals ─────────────────────────────────────────────────────────

    private suspend fun writeHeader(record: ChatRecord) {
        chats.upsert(
            ChatEntity(
                id = record.id,
                title = record.title,
                createdAt = record.createdAt,
                updatedAt = record.updatedAt,
                kind = if (record.kind == ChatKind.PRACTICE) "practice" else "teach",
                version = CURRENT_CHAT_VERSION,
                messagesJson = encode(messagesSerializer, record.messages),
                treeJson = record.tree?.let { encode(PlanTree.serializer(), it) },
                settingsJson = record.settings?.let { encode(ChatSettings.serializer(), it) },
            ),
        )
    }

    private suspend fun writeFullRecord(record: ChatRecord) {
        writeHeader(record)
        images.deleteForChat(record.id)
        sides.deleteForChat(record.id)
        usage.deleteTurnsForChat(record.id)
        usage.deleteExtractionsForChat(record.id)

        if (record.imageSnapshots.isNotEmpty()) {
            images.insertAll(
                record.imageSnapshots.map { (snapshotId, image) ->
                    ChatImageEntity(
                        chatId = record.id,
                        snapshotId = snapshotId,
                        mimeType = image.mimeType,
                        data = image.data,
                        width = image.width,
                        height = image.height,
                    )
                },
            )
        }
        if (record.sideChats.isNotEmpty()) {
            sides.insertAll(
                record.sideChats.mapIndexed { index, thread ->
                    ChatSideChatEntity(
                        chatId = record.id,
                        threadId = thread.id,
                        position = index,
                        json = encode(SideChatThread.serializer(), thread),
                    )
                },
            )
        }
        for (turn in record.turns) {
            usage.insertTurn(
                ChatTurnUsageEntity(
                    chatId = record.id,
                    turnId = turn.id,
                    json = encode(TurnUsage.serializer(), turn),
                ),
            )
        }
        for (extraction in record.extractions) {
            usage.insertExtraction(
                ChatExtractionUsageEntity(
                    chatId = record.id,
                    startedAt = extraction.startedAt,
                    json = encode(ExtractionRunUsage.serializer(), extraction),
                ),
            )
        }
    }

    /** Null when the record is unknown, newer than this build, or corrupt. */
    private suspend fun loadRecord(id: String): ChatRecord? {
        val entity = chats.get(id) ?: return null
        if (entity.version > CURRENT_CHAT_VERSION) return null

        val messages = decode(messagesSerializer, entity.messagesJson) ?: return null
        val tree = entity.treeJson?.let { decode(PlanTree.serializer(), it) ?: return null }
        val settings = entity.settingsJson?.let { decode(ChatSettings.serializer(), it) ?: return null }
        val sideChats = loadSideChats(id) ?: return null

        val imageSnapshots = images.forChat(id).associate { image ->
            image.snapshotId to ImageSnapshot(
                mimeType = image.mimeType,
                data = image.data,
                width = image.width,
                height = image.height,
            )
        }
        val turns = usage.turns(id).map { row ->
            decode(TurnUsage.serializer(), row.json) ?: return null
        }
        val extractions = usage.extractions(id).map { row ->
            decode(ExtractionRunUsage.serializer(), row.json) ?: return null
        }

        return ChatRecord(
            id = entity.id,
            title = entity.title,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
            messages = messages,
            imageSnapshots = imageSnapshots,
            kind = if (entity.kind == "practice") ChatKind.PRACTICE else ChatKind.TEACH,
            tree = tree,
            turns = turns,
            extractions = extractions,
            settings = settings,
            sideChats = sideChats,
            version = entity.version,
        )
    }

    private suspend fun loadSideChats(id: String): List<SideChatThread>? =
        sides.forChat(id).map { row ->
            decode(SideChatThread.serializer(), row.json) ?: return null
        }

    private fun summarize(entity: ChatEntity): ChatSummary? {
        if (entity.version > CURRENT_CHAT_VERSION) return null
        val messages = decode(messagesSerializer, entity.messagesJson) ?: return null
        val settings = entity.settingsJson?.let { decode(ChatSettings.serializer(), it) ?: return null }
        return try {
            ChatSummary(
                id = entity.id,
                title = entity.title,
                createdAt = entity.createdAt,
                updatedAt = entity.updatedAt,
                kind = if (entity.kind == "practice") ChatKind.PRACTICE else ChatKind.TEACH,
                messageCount = messages.size,
                phase = phaseAt3Lh(messages),
                pendingQuestion = danglingQuestionOf(messages) != null,
                pendingProblem = activeProblemOf(messages) != null,
                settings = settings,
            )
        } catch (_: Exception) {
            // Per-record isolation: one bad projection must not blank the list.
            null
        }
    }

    private fun <T> encode(strategy: SerializationStrategy<T>, value: T): String =
        CoreJson.json.encodeToString(strategy, value)

    private fun <T> decode(strategy: DeserializationStrategy<T>, raw: String): T? =
        runCatching { CoreJson.json.decodeFromString(strategy, raw) }.getOrNull()
}
