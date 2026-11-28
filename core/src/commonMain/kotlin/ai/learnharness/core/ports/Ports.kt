package ai.learnharness.core.ports

import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ChatSummary
import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.contracts.ExtractionRunUsage
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.ImageSnapshot
import ai.learnharness.core.contracts.JobKindName
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.NotesSource
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.SessionCheckpoint
import ai.learnharness.core.contracts.SideChatThread
import ai.learnharness.core.contracts.TurnUsage
import ai.learnharness.core.contracts.PluginJobMetadata
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.review.ReviewCard
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.theme.Theme
import ai.learnharness.core.theme.ThemeFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Storage ports (the hexagonal seams). One port per ENTITY, with domain
 * operations — never one generic key/value interface. Core and the service
 * layer code against these types only; concrete adapters live in the
 * platform layer (Room/SQLite) and are wired exactly once, in the composition
 * root. Dependencies point one way: adapters may import core; core NEVER
 * imports an adapter.
 */

// ─── Plugin sessions — plugin-owned data, separate from core chats ──────────

// PLUGIN DEFERRED (plan P3): the concrete PluginAgentRecord/PluginTaskRecord
// shapes come from plugin-agents.ts / plugin-workers.ts. These minimal
// interfaces carry the store seam; the plugin phase replaces them.

interface PluginAgentRecord {
    val id: String
}

interface PluginTaskRecord {
    val id: String
}

/** One writer per plugin directory. Failed atomic replacements must throw. */
interface PluginAgentRecordStore {
    fun list(): List<PluginAgentRecord>
    fun get(id: String): PluginAgentRecord?
    fun save(record: PluginAgentRecord)
}

/** One writer per plugin task directory; accepted results require an atomic save. */
interface PluginTaskRecordStore {
    fun list(): List<PluginTaskRecord>
    fun get(id: String): PluginTaskRecord?
    fun save(record: PluginTaskRecord)
}

// ─── ChatStore — the session record's home ──────────────────────────────────

interface ChatStore {
    /** Create a session record; kind "practice" marks a practice session
     * (absent = teach, the default). */
    fun createChat(title: String, kind: String? = null): ChatRecord

    /** The full record, or null if unknown id / corrupt file. */
    fun getChat(id: String): ChatRecord?

    /** All sessions, newest activity first (the sidebar's list view). */
    fun listChats(): List<ChatSummary>

    /** Persist the full native message list (the record IS the agent state). */
    fun saveMessages(id: String, messages: List<LhMessage>)

    /** Save a processed picture once, without changing conversation activity/order. */
    fun saveImageSnapshot(id: String, snapshotId: String, image: ImageSnapshot)

    /** Persist the session plan tree (plan tools call this in execute). */
    fun saveTree(id: String, tree: PlanTree)

    /** Append one usage entry to the record's turn log — idempotent per turn id. */
    fun appendTurnUsage(id: String, entry: TurnUsage)

    /** Append one extraction-run usage entry — idempotent per startedAt. */
    fun appendExtractionUsage(id: String, entry: ExtractionRunUsage)

    /** Persist the per-chat model/thinking settings (replace-whole). */
    fun saveSettings(id: String, settings: ChatSettings)

    /** Rename a session. NOT conversation activity — updatedAt stays put. */
    fun renameChat(id: String, title: String): ChatRecord

    /** Delete the session record entirely. False when the id is unknown.
     * The graph-ledger purge and job cleanup are the caller's choreography. */
    fun deleteChat(id: String): Boolean

    /** Read-modify-write the record's side-question threads in one synchronous
     * section. Returns the stored threads, or null when the chat is unknown. */
    fun updateSideChats(id: String, update: (List<SideChatThread>) -> List<SideChatThread>): List<SideChatThread>?
}

// ─── GraphStore — the append-only evidence ledgers ──────────────────────────
// Chains are the stored truth: nodes + reasoning chains; edges are a DERIVED
// view and never touch this seam. Reads return raw append-order lines; merging
// chain assertions by (premises, conclusion) is DERIVED in core/graph.ts.

interface GraphStore {
    /** Append one GraphNode (ids are unique — no merging needed). */
    fun appendNode(node: GraphNode)

    /** Raw node lines in append order. */
    fun readNodes(): List<GraphNode>

    /** Append one chain ASSERTION (a second session asserting the same
     * (premises, conclusion) appends another line; readers merge). */
    fun appendChain(assertion: GraphChain)
    fun readChains(): List<GraphChain>

    /** Append one emission checkpoint. */
    fun appendCheckpoint(checkpoint: SessionCheckpoint)
    fun readCheckpoints(): List<SessionCheckpoint>

    /** Message-granular extraction coverage: append-only; one line per covered message. */
    fun appendCoverage(entry: CoverageEntry)
    fun readCoverage(): List<CoverageEntry>

    /** Upsert one imported-notes source record (a JSON map, not a ledger). */
    fun upsertSource(source: NotesSource)

    /** Every notes source record. */
    fun readSources(): List<NotesSource>

    /** Remove imported-source bookkeeping only; the service removes graph traces first. */
    fun deleteSources(ids: Set<String>): Int

    /** Append one run's usage to a source record — idempotent per startedAt. */
    fun appendSourceUsage(id: String, entry: ExtractionRunUsage)

    /** The layout ledger (nodeId → resting {x,y}). Written only by the
     * incremental settle after a merge; read-only for everything else. */
    fun readPositions(): Map<String, Position>

    /** Replace the whole ledger (the settle is a full-graph computation). */
    fun writePositions(positions: Map<String, Position>)

    /**
     * THE DESTRUCTIVE SEAM: atomically replace the full contents of any subset
     * of the rewritable ledgers. Each provided array is written to a temp file
     * and renamed over the ledger (crash-safe); absent keys leave their ledger
     * untouched. The pure computation is core/graph-deletion.ts.
     */
    fun rewriteLedgers(next: LedgerRewrite)
}

@Serializable
data class LedgerRewrite(
    val nodes: List<GraphNode>? = null,
    val chains: List<GraphChain>? = null,
    val coverage: List<CoverageEntry>? = null,
    val checkpoints: List<SessionCheckpoint>? = null,
)

/** Separate from graph ledgers and source identity, for future shared views. */
interface SourceOrganizationStore {
    fun read(): SourceOrganizationState
    fun write(state: SourceOrganizationState)
}

/** Placeholder for source-organization state (core/source-organization.ts, not yet ported). */
typealias SourceOrganizationState = JsonElement

// ─── JobStore — background sub-agent jobs ───────────────────────────────────

@Serializable
data class CreateJobInit(
    val kind: JobKindName,
    val chatId: String,
    val toolCallId: String,
    /** First activity line (defaults to "starting"). */
    val activity: String? = null,
    /** Host-owned plugin worker linkage, not model-selected routing. */
    val plugin: PluginJobMetadata? = null,
    /** Saved on the job before its worker is spawned. */
    val input: JsonElement? = null,
)

/** Mergeable fields — identity (id, kind, chatId, toolCallId, createdAt) is immutable. */
@Serializable
data class JobPatch(
    val delivery: ai.learnharness.core.contracts.JobDelivery? = null,
    val status: String? = null,
    val activity: String? = null,
    val updatedAt: String? = null,
    val result: JsonElement? = null,
    val error: String? = null,
    val usage: ai.learnharness.core.contracts.JobUsage? = null,
    val plugin: PluginJobMetadata? = null,
    val input: JsonElement? = null,
)

interface JobStore {
    /** Create a running job (keyed by toolCallId for spawn dedup). */
    fun createJob(init: CreateJobInit): JobRecord
    fun getJob(id: String): JobRecord?

    /** Merge a patch into the record; null if unknown id. */
    fun updateJob(id: String, patch: JobPatch): JobRecord?

    /** All jobs for a chat, newest activity first. */
    fun listJobs(chatId: String): List<JobRecord>

    /** The job fulfilling a given tool part, if any (spawn-hook dedup). */
    fun findJobByToolCallId(chatId: String, toolCallId: String): JobRecord?

    /** Delete every job record for a chat — running or finished. */
    fun deleteJobsForChat(chatId: String): Int
}

// ─── SettingsStore — THE user settings record ───────────────────────────────

/**
 * The one record for every non-secret product preference. Replace-whole on
 * the RECORD; schema-version lazy migration happens inside readSettings.
 */
interface SettingsStore {
    /** The sanitized record, or null when none exists yet (first boot). */
    fun readSettings(): UserSettings?

    /** Persist the record (replace-whole). Callers pass a SANITIZED record. */
    fun writeSettings(settings: UserSettings)
}

// ─── ThemeStore — imported custom themes ────────────────────────────────────

/**
 * Custom themes as `<id>.json` files, one per imported theme. The store
 * persists what it is given; validation and id choice are the route's concern.
 * Unreadable or invalid files are skipped on list, never thrown.
 */
interface ThemeStore {
    /** Every valid custom theme on disk, sorted by id. */
    fun listThemes(): List<Theme>

    /** One custom theme, or null when the file is absent or invalid. */
    fun readTheme(id: String): Theme?

    /** Persist a theme file at `<id>.json` (creates the dir). */
    fun writeTheme(id: String, theme: ThemeFile)

    /** Remove `<id>.json`, if present. */
    fun deleteTheme(id: String)
}

// ─── PromptOverrideStore — per-segment system-prompt overrides ──────────────

/**
 * User text overriding ONE source prompt segment. File presence is NOT the
 * override: the settings record's agent.prompts switch is the explicit on/off.
 * The segment LIST is always derived from source at runtime.
 */
interface PromptOverrideStore {
    /** Every override path currently on disk ("system-prompt.md",
     * "teacher/20-teaching.md", ...), POSIX-relative, sorted. */
    fun listOverrides(): List<String>

    /** The override text, or null when the path has no file. */
    fun readOverride(segmentPath: String): String?

    /** Persist override text for a segment path (creates parents). */
    fun writeOverride(segmentPath: String, text: String)

    /** Remove the override file, if present (switches are untouched). */
    fun deleteOverride(segmentPath: String)
}

// ─── AuthStore — BYOK provider keys ─────────────────────────────────────────

/**
 * The flat {VAR: value} auth map — the same file the desktop app has always
 * hand-edited. Values are opaque strings: shape validation is a server-band
 * concern; env precedence is a server-band concern. Unknown vars ride along.
 */
interface AuthStore {
    /** The whole map — absent or corrupt file = {} ("no keys yet"). Never throws. */
    fun authVars(): Map<String, String>

    /** Set one VAR (atomic write, mode 0600 always, other vars preserved). */
    fun setAuthVar(name: String, value: String)

    /** Remove one VAR if present (absent = no-op, still a silent success). */
    fun deleteAuthVar(name: String)
}

// ─── ReviewStore — FSRS review state keyed by graph node ────────────────────

/**
 * Persisted spaced-repetition state: one [ReviewCard] per graph node.
 *
 * The scheduler math lives in `review/Fsrs.kt` and is pure; this port is the
 * only place review state is stored. [ReviewCard.nodeId] is the key, so an
 * upsert replaces the whole card for that node. Platforms back this with a
 * Room table or a small JSON ledger.
 */
interface ReviewStore {
    /** Every stored card, sorted by node id (deterministic read order). */
    fun readCards(): List<ReviewCard>

    /** Insert or replace one card; returns the stored value. */
    fun upsertCard(card: ReviewCard): ReviewCard

    /** Remove a node's review state; false when the node has no card. */
    fun deleteCard(nodeId: String): Boolean
}

// ─── ModelCatalogStore — the cached remote model catalog ────────────────────

/**
 * The projected remote catalog plus when it was fetched. One file, one writer;
 * a missing file means "never fetched" (the boot path then fetches), and a
 * corrupt one reads as empty rather than throwing.
 */
interface ModelCatalogStore {
    fun read(): String?

    fun write(projected: String, fetchedAt: Long)

    /** Epoch millis of the last successful write; 0 when absent. */
    fun fetchedAt(): Long
}

/** In-memory catalog store for tests. */
class InMemoryModelCatalogStore(
    private var body: String? = null,
    private var at: Long = 0L,
) : ModelCatalogStore {
    override fun read(): String? = body

    override fun write(projected: String, fetchedAt: Long) {
        body = projected
        at = fetchedAt
    }

    override fun fetchedAt(): Long = at
}

// ─── PluginStateStore — plugin enable choices ───────────────────────────────

/**
 * `plugins-state.json` in the reference: one map of plugin id → enabled.
 * Absent means the package's default, which for every package (core included)
 * is DISABLED — the reference's rule, and the only behaviour that cannot
 * surprise a learner who never opened the plugins screen.
 */
interface PluginStateStore {
    fun read(): Map<String, Boolean>

    fun write(state: Map<String, Boolean>)
}

/** In-memory state for tests and previews. */
class InMemoryPluginStateStore(initial: Map<String, Boolean> = emptyMap()) : PluginStateStore {
    private var state: Map<String, Boolean> = initial.toMap()

    override fun read(): Map<String, Boolean> = state

    override fun write(state: Map<String, Boolean>) {
        this.state = state.toMap()
    }
}

/**
 * Process-local default [ReviewStore] — no persistence. Useful for tests,
 * previews, and the composition root before a Room adapter is wired.
 */
class InMemoryReviewStore(initial: List<ReviewCard> = emptyList()) : ReviewStore {
    private val cards = LinkedHashMap<String, ReviewCard>()

    init {
        for (card in initial) cards[card.nodeId] = card
    }

    override fun readCards(): List<ReviewCard> =
        cards.values.sortedBy { it.nodeId }

    override fun upsertCard(card: ReviewCard): ReviewCard {
        cards[card.nodeId] = card
        return card
    }

    override fun deleteCard(nodeId: String): Boolean =
        cards.remove(nodeId) != null
}
