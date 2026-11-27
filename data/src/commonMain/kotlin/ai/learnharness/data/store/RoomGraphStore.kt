package ai.learnharness.data.store

import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.contracts.ExtractionRunUsage
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.NotesSource
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.SessionCheckpoint
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.ports.LedgerRewrite
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.data.db.GraphChainLineEntity
import ai.learnharness.data.db.GraphCheckpointLineEntity
import ai.learnharness.data.db.GraphCoverageLineEntity
import ai.learnharness.data.db.GraphNodeLineEntity
import ai.learnharness.data.db.GraphPositionEntity
import ai.learnharness.data.db.GraphSourceEntity
import ai.learnharness.data.db.LearnHarnessDatabase
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy

/**
 * Room-backed [GraphStore].
 *
 * Chains are the stored truth. Node/chain/checkpoint/coverage tables are
 * append-only LINE tables (`seq` = append order): duplicate node ids are
 * intentional link-appends and duplicate chains are separate assertions;
 * merging is core's read-side job. [rewriteLedgers] is the one destructive
 * seam and replaces each provided ledger atomically in a single transaction.
 *
 * sources/positions are read-modify-write maps, matching the reference's
 * sources.json / positions.json files.
 */
class RoomGraphStore(private val db: LearnHarnessDatabase) : GraphStore {
    private val graph = db.graphDao()

    override fun appendNode(node: GraphNode) {
        blockingIo {
            graph.insertNodes(listOf(nodeLine(node)))
        }
    }

    override fun readNodes(): List<GraphNode> = blockingIo {
        graph.nodes().mapNotNull { decode(GraphNode.serializer(), it.json) }
    }

    override fun appendChain(assertion: GraphChain) {
        blockingIo {
            graph.insertChains(listOf(chainLine(assertion)))
        }
    }

    override fun readChains(): List<GraphChain> = blockingIo {
        graph.chains().mapNotNull { decode(GraphChain.serializer(), it.json) }
    }

    override fun appendCheckpoint(checkpoint: SessionCheckpoint) {
        blockingIo {
            graph.insertCheckpoints(listOf(checkpointLine(checkpoint)))
        }
    }

    override fun readCheckpoints(): List<SessionCheckpoint> = blockingIo {
        graph.checkpoints().mapNotNull { decode(SessionCheckpoint.serializer(), it.json) }
    }

    override fun appendCoverage(entry: CoverageEntry) {
        blockingIo {
            graph.insertCoverage(listOf(coverageLine(entry)))
        }
    }

    override fun readCoverage(): List<CoverageEntry> = blockingIo {
        graph.coverage().mapNotNull { decode(CoverageEntry.serializer(), it.json) }
    }

    override fun upsertSource(source: NotesSource) {
        blockingIo {
            db.inWriteTransaction {
                val previous = graph.source(source.id)?.let { decode(NotesSource.serializer(), it.json) }
                // Re-import keeps the existing usage log (reference upsert).
                val next = if (previous != null) source.copy(extractions = previous.extractions) else source
                graph.upsertSource(GraphSourceEntity(source.id, encode(NotesSource.serializer(), next)))
            }
        }
    }

    override fun readSources(): List<NotesSource> = blockingIo {
        graph.sources().mapNotNull { decode(NotesSource.serializer(), it.json) }
    }

    override fun deleteSources(ids: Set<String>): Int {
        if (ids.isEmpty()) return 0
        return blockingIo { graph.deleteSources(ids.toList()) }
    }

    override fun appendSourceUsage(id: String, entry: ExtractionRunUsage) {
        blockingIo {
            db.inWriteTransaction {
                val entity = graph.source(id) ?: return@inWriteTransaction
                val source = decode(NotesSource.serializer(), entity.json) ?: return@inWriteTransaction
                if (source.extractions.any { it.startedAt == entry.startedAt }) return@inWriteTransaction
                val next = source.copy(extractions = source.extractions + entry)
                graph.upsertSource(GraphSourceEntity(id, encode(NotesSource.serializer(), next)))
            }
        }
    }

    override fun readPositions(): Map<String, Position> = blockingIo {
        graph.positions().associate { it.nodeId to Position(x = it.x, y = it.y) }
    }

    override fun writePositions(positions: Map<String, Position>) {
        blockingIo {
            db.inWriteTransaction {
                graph.clearPositions()
                if (positions.isNotEmpty()) {
                    graph.insertPositions(
                        positions.map { (nodeId, position) ->
                            GraphPositionEntity(nodeId = nodeId, x = position.x, y = position.y)
                        },
                    )
                }
            }
        }
    }

    override fun rewriteLedgers(next: LedgerRewrite) {
        blockingIo {
            db.inWriteTransaction {
                next.nodes?.let {
                    graph.clearNodes()
                    if (it.isNotEmpty()) graph.insertNodes(it.map(::nodeLine))
                }
                next.chains?.let {
                    graph.clearChains()
                    if (it.isNotEmpty()) graph.insertChains(it.map(::chainLine))
                }
                next.checkpoints?.let {
                    graph.clearCheckpoints()
                    if (it.isNotEmpty()) graph.insertCheckpoints(it.map(::checkpointLine))
                }
                next.coverage?.let {
                    graph.clearCoverage()
                    if (it.isNotEmpty()) graph.insertCoverage(it.map(::coverageLine))
                }
            }
        }
    }

    // ─── bulk helpers for the desktop transfer ─────────────────────────────

    fun appendNodes(nodes: List<GraphNode>) {
        if (nodes.isEmpty()) return
        blockingIo { graph.insertNodes(nodes.map(::nodeLine)) }
    }

    fun appendChains(chains: List<GraphChain>) {
        if (chains.isEmpty()) return
        blockingIo { graph.insertChains(chains.map(::chainLine)) }
    }

    fun appendCheckpoints(checkpoints: List<SessionCheckpoint>) {
        if (checkpoints.isEmpty()) return
        blockingIo { graph.insertCheckpoints(checkpoints.map(::checkpointLine)) }
    }

    fun appendCoverage(entries: List<CoverageEntry>) {
        if (entries.isEmpty()) return
        blockingIo { graph.insertCoverage(entries.map(::coverageLine)) }
    }

    /** Wholesale source-map replacement (desktop import REPLACE mode). */
    fun replaceSources(sources: List<NotesSource>) {
        blockingIo {
            db.inWriteTransaction {
                graph.clearSources()
                if (sources.isNotEmpty()) {
                    graph.upsertSources(
                        sources.map { GraphSourceEntity(it.id, encode(NotesSource.serializer(), it)) },
                    )
                }
            }
        }
    }

    private fun nodeLine(node: GraphNode) = GraphNodeLineEntity(
        nodeId = node.id,
        json = encode(GraphNode.serializer(), node),
    )

    private fun chainLine(chain: GraphChain) = GraphChainLineEntity(
        chainId = chain.id,
        json = encode(GraphChain.serializer(), chain),
    )

    private fun checkpointLine(checkpoint: SessionCheckpoint) = GraphCheckpointLineEntity(
        chatId = checkpoint.chatId,
        json = encode(SessionCheckpoint.serializer(), checkpoint),
    )

    private fun coverageLine(entry: CoverageEntry) = GraphCoverageLineEntity(
        chatId = entry.chatId,
        fp = entry.fp,
        json = encode(CoverageEntry.serializer(), entry),
    )

    private fun <T> encode(strategy: SerializationStrategy<T>, value: T): String =
        CoreJson.json.encodeToString(strategy, value)

    private fun <T> decode(strategy: DeserializationStrategy<T>, raw: String): T? =
        runCatching { CoreJson.json.decodeFromString(strategy, raw) }.getOrNull()
}
