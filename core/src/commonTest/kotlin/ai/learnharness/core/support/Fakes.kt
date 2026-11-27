package ai.learnharness.core.support

import ai.learnharness.core.contracts.ChatKind
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ChatSummary
import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.contracts.ExtractionRunUsage
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.ImageSnapshot
import ai.learnharness.core.contracts.NotesSource
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.SessionCheckpoint
import ai.learnharness.core.contracts.SideChatThread
import ai.learnharness.core.contracts.TurnUsage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.ports.LedgerRewrite
import ai.learnharness.core.contracts.PlanTree

/**
 * In-memory store fakes for pure-core tests. They reproduce the append-only
 * ledger semantics of the production adapters (append order is preserved;
 * reads return every raw line) without touching the filesystem.
 */

open class FakeGraphStore : GraphStore {
    val nodeLines: MutableList<GraphNode> = mutableListOf()
    val chainLines: MutableList<GraphChain> = mutableListOf()
    val checkpointLines: MutableList<SessionCheckpoint> = mutableListOf()
    val coverageLines: MutableList<CoverageEntry> = mutableListOf()
    val sources: MutableMap<String, NotesSource> = linkedMapOf()
    var positions: Map<String, Position> = emptyMap()

    /** Every readSources() call — the snapshot's "read once" contract. */
    var sourceReads: Int = 0

    override fun appendNode(node: GraphNode) {
        nodeLines.add(node)
    }

    open override fun readNodes(): List<GraphNode> = nodeLines.toList()

    override fun appendChain(assertion: GraphChain) {
        chainLines.add(assertion)
    }

    open override fun readChains(): List<GraphChain> = chainLines.toList()

    override fun appendCheckpoint(checkpoint: SessionCheckpoint) {
        checkpointLines.add(checkpoint)
    }

    override fun readCheckpoints(): List<SessionCheckpoint> = checkpointLines.toList()

    override fun appendCoverage(entry: CoverageEntry) {
        coverageLines.add(entry)
    }

    override fun readCoverage(): List<CoverageEntry> = coverageLines.toList()

    override fun upsertSource(source: NotesSource) {
        sources[source.id] = source
    }

    open override fun readSources(): List<NotesSource> {
        sourceReads++
        return sources.values.toList()
    }

    override fun deleteSources(ids: Set<String>): Int {
        var removed = 0
        for (id in ids) if (sources.remove(id) != null) removed++
        return removed
    }

    override fun appendSourceUsage(id: String, entry: ExtractionRunUsage) {
        val source = sources[id] ?: return
        if (source.extractions.any { it.startedAt == entry.startedAt }) return
        sources[id] = source.copy(extractions = source.extractions + entry)
    }

    open override fun readPositions(): Map<String, Position> = positions

    override fun writePositions(positions: Map<String, Position>) {
        this.positions = positions
    }

    override fun rewriteLedgers(next: LedgerRewrite) {
        next.nodes?.let { replacement ->
            nodeLines.clear()
            nodeLines.addAll(replacement)
        }
        next.chains?.let { replacement ->
            chainLines.clear()
            chainLines.addAll(replacement)
        }
        next.coverage?.let { replacement ->
            coverageLines.clear()
            coverageLines.addAll(replacement)
        }
        next.checkpoints?.let { replacement ->
            checkpointLines.clear()
            checkpointLines.addAll(replacement)
        }
    }
}

open class FakeChatStore : ChatStore {
    private val chats: LinkedHashMap<String, ChatRecord> = linkedMapOf()
    private var nextId: Int = 1
    var clock: String = "2026-09-30T00:00:00.000Z"

    fun all(): List<ChatRecord> = chats.values.toList()

    override fun createChat(title: String, kind: String?): ChatRecord {
        val id = "chat_${nextId++}"
        val record = ChatRecord(
            id = id,
            title = title,
            createdAt = clock,
            updatedAt = clock,
            kind = if (kind == "practice") ChatKind.PRACTICE else ChatKind.TEACH,
        )
        chats[id] = record
        return record
    }

    override fun getChat(id: String): ChatRecord? = chats[id]

    override fun listChats(): List<ChatSummary> = chats.values.map { record ->
        ChatSummary(
            id = record.id,
            title = record.title,
            createdAt = record.createdAt,
            updatedAt = record.updatedAt,
            kind = record.kind,
            messageCount = record.messages.size,
        )
    }

    override fun saveMessages(id: String, messages: List<LhMessage>) {
        val record = chats[id] ?: return
        chats[id] = record.copy(messages = messages, updatedAt = clock)
    }

    override fun saveImageSnapshot(id: String, snapshotId: String, image: ImageSnapshot) {
        val record = chats[id] ?: return
        chats[id] = record.copy(imageSnapshots = record.imageSnapshots + (snapshotId to image))
    }

    override fun saveTree(id: String, tree: PlanTree) {
        val record = chats[id] ?: return
        chats[id] = record.copy(tree = tree)
    }

    override fun appendTurnUsage(id: String, entry: TurnUsage) {
        val record = chats[id] ?: return
        if (record.turns.any { it.id == entry.id }) return
        chats[id] = record.copy(turns = record.turns + entry)
    }

    override fun appendExtractionUsage(id: String, entry: ExtractionRunUsage) {
        val record = chats[id] ?: return
        if (record.extractions.any { it.startedAt == entry.startedAt }) return
        chats[id] = record.copy(extractions = record.extractions + entry)
    }

    override fun saveSettings(id: String, settings: ChatSettings) {
        val record = chats[id] ?: return
        chats[id] = record.copy(settings = settings)
    }

    override fun renameChat(id: String, title: String): ChatRecord {
        val record = chats[id] ?: error("unknown chat $id")
        val next = record.copy(title = title)
        chats[id] = next
        return next
    }

    override fun deleteChat(id: String): Boolean = chats.remove(id) != null

    override fun updateSideChats(id: String, update: (List<SideChatThread>) -> List<SideChatThread>): List<SideChatThread>? {
        val record = chats[id] ?: return null
        val next = update(record.sideChats)
        chats[id] = record.copy(sideChats = next)
        return next
    }
}
