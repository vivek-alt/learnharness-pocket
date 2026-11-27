package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.graph.GraphDeps
import ai.learnharness.core.graph.getGraph
import ai.learnharness.core.graph.graphSessionIndex
import ai.learnharness.core.graph.graphSessionPropositions
import ai.learnharness.core.propositions.CandidateBatch
import ai.learnharness.core.propositions.CandidateProposition
import ai.learnharness.core.propositions.CandidateRequest
import ai.learnharness.core.propositions.createPropositionCandidateSearch
import ai.learnharness.core.propositions.propositionCandidateBatch
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.serial.str
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * THE PROBER'S GRAPH TOOLS (wave 7, owner-locked 2026-09-23): context
 * injection is dead — zero configuration beyond chat models. The prober
 * reads the learner's persistent knowledge map through two tools instead,
 * replacing the old injected block with on-demand eyes.
 *
 * Names + levels + dating ONLY — no statement text, no session contents
 * (owner ruling: the map's ORGANIZATION is the prober's business, its
 * prose is not). The data comes from Platform's pure core seams
 * (graphSessionIndex / graphSessionPropositions) over the same ports the
 * snapshot reads, so the prober and the learner's graph view can never
 * disagree.
 *
 * Registered on the prober ONLY when the settings gate opens
 * (graphToolsEnabled — the graph master switch AND the agent.graphTools
 * toggle); the composition root decides, the factory just receives the
 * store (absent = the gate is closed, no map tools — tests drive this).
 *
 * Port of src/agent/tools/graph.ts. [GraphToolContext] lives in
 * ToolContexts.kt (the shared per-module context shapes).
 */

private val listSessionsInput: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {}
}

private val listPropositionsInput: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put(
            "session",
            buildJsonObject {
                put("type", "string")
                put("minLength", 1)
                put(
                    "description",
                    "The session's id exactly as list_sessions reported it (a chat id or a notes source id)",
                )
            },
        )
    }
    putJsonArray("required") { add("session") }
}

private const val PROBER_LIST_SESSIONS_DESCRIPTION =
    "List the sessions of the learner's persistent knowledge graph — every chat or imported-notes file that ever contributed a proposition, most recent first. The map is organized into birth-session clusters (propositions grouped by the session they were first learned in), and session names are those clusters' labels. " +
        "Each line: the session's name, kind (chat/file), how many propositions were born in it, its dates, and its id — use that id with list_propositions. " +
        "Reading this first shows what he has already covered and when, before you probe anything."

private const val PROBER_LIST_PROPOSITIONS_DESCRIPTION =
    "List the propositions BORN in one knowledge-graph session — what was covered there. " +
        "Names only — no statement text, no session contents (owner ruling 2026-09-23: the map's ORGANIZATION is your business, its prose is not)."

fun proberGraphTools(ctx: GraphToolContext): Map<String, AgentTool<*>> {
    val deps = GraphDeps(chatStore = ctx.chatStore, graphStore = ctx.graphStore)
    return mapOf(
        "list_sessions" to AgentTool<Any?>(
            name = "list_sessions",
            label = "list_sessions",
            description = PROBER_LIST_SESSIONS_DESCRIPTION,
            parameters = listSessionsInput,
            execute = serverExecute("list_sessions") { _, _ ->
                val sessions = graphSessionIndex(deps)
                if (sessions.isEmpty()) {
                    "The knowledge graph is empty — no session has contributed propositions yet."
                } else {
                    val lines = sessions.mapIndexed { i, s ->
                        "${i + 1}. ${s.name} (${s.kind.name.lowercase()}, ${s.propositions} proposition${if (s.propositions == 1) "" else "s"}, " +
                            "born ${s.createdAt ?: "unknown date"}${if (s.updatedAt != null) ", last active ${s.updatedAt}" else ""}) — id: ${s.id}"
                    }
                    "${sessions.size} session(s) in the knowledge graph, most recent first:\n${lines.joinToString("\n")}"
                }
            },
        ),
        "list_propositions" to AgentTool<Any?>(
            name = "list_propositions",
            label = "list_propositions",
            description = PROBER_LIST_PROPOSITIONS_DESCRIPTION,
            parameters = listPropositionsInput,
            execute = serverExecute("list_propositions") { input, _ ->
                val session = input.str("session").orEmpty()
                val propositions = graphSessionPropositions(deps, session)
                if (propositions.isEmpty()) {
                    "No propositions born in session \"$session\". Call list_sessions for the current ids."
                } else {
                    val lines = propositions.map { "- ${it.name}" }
                    "${propositions.size} proposition(s) covered in this session:\n${lines.joinToString("\n")}"
                }
            },
        ),
    )
}

// ─── the auditor's graph tools (2026-09-27 relink) ───────────────────────────

/**
 * THE AUDITOR'S TOOLSET — the extraction auditor explores the graph to
 * place new propositions instead of receiving it injected (owner ruling
 * 2026-09-27: a full-graph dump bloats context as the graph grows; the
 * auditor looks up identity candidates itself). Auditor-specific
 * versions, deliberately different from the prober's:
 *
 *   find_candidates   batched, ranked lexical lookup using the proposed
 *                     findings themselves; five candidates per finding,
 *                     explicit pagination, full statements and matched
 *                     aliases, deduplicated within the returned batch.
 *   list_sessions     the birth-session index, no timestamps.
 *   list_propositions full proposition text (optional exploration fallback).
 *
 * No timestamps anywhere: identity work needs content, not chronology.
 * Read-only, pure core seams, same ports the snapshot reads.
 */

/** One candidate record — the `CandidateBatch["candidates"]` element's exact
 *  shape (id / name / statement / matched aliases / provenance sessions).
 *  RECONCILE: the reference types this as `CandidateBatch["candidates"]`; the
 *  shared element type in `ai.learnharness.core.propositions` has no agreed
 *  name yet, so this module mirrors it (identical JSON field names) until the
 *  propositions port lands. */
@Serializable
data class AuditorCandidateRecord(
    val id: String,
    val name: String,
    val statement: String,
    val matchedAliases: List<String>,
    val sessions: List<String>,
)

/** One finding's page pointer — `nextCursor` continues that exact query. */
@Serializable
data class AuditorCandidateMatch(
    val propositionId: String,
    val candidateIds: List<String>,
    val nextCursor: String? = null,
)

@Serializable
data class AuditorCandidateBatch(
    val matches: List<AuditorCandidateMatch>,
    val candidates: List<AuditorCandidateRecord>,
)

/** The first page plus the tools that continue it. */
data class AuditorReview(
    val initialCandidates: AuditorCandidateBatch,
    val tools: Map<String, AgentTool<*>>,
)

/** One lookup request (graph.ts `CandidateLookup`). */
@Serializable
private data class CandidateLookup(
    val id: String,
    val hints: List<String>? = null,
    val cursor: String? = null,
)

/** Static<typeof findInput> — one batch of lookups. */
@Serializable
private data class FindCandidatesInput(
    val propositions: List<CandidateLookup> = emptyList(),
)

private fun <T> decodeGraphInput(input: JsonElement?, serializer: KSerializer<T>): T =
    CoreJson.json.decodeFromJsonElement(serializer, input ?: JsonObject(emptyMap()))

private const val AUDITOR_FIND_CANDIDATES_DESCRIPTION =
    "Find existing proposition candidates for a batch of proposed ids, using their full text and optional hints. " +
        "Ranks word overlap across names, statements and aliases, not exact phrases or glob patterns. " +
        "The first page is already in your input. A new search returns five ranked candidates; nextCursor continues that exact query. " +
        "Each candidate's full statement and relevant matched aliases appear once in candidates; matches lists its ids per finding. " +
        "An unmatched finding can remain new; a continuation is an option, not a requirement to keep searching. " +
        "There is no cross-call suppression: repeating a request returns its full page again."

private const val AUDITOR_LIST_SESSIONS_DESCRIPTION =
    "List the knowledge graph's birth sessions — every chat or imported-notes file that ever contributed a proposition. " +
        "Each line: name, kind, proposition count, id. Use the id with list_propositions to see what a session covered."

private const val AUDITOR_LIST_PROPOSITIONS_DESCRIPTION =
    "List the propositions BORN in one session, with FULL statement text — the content-level view for identity work " +
        "(deciding whether a new proposition is really one of these)."

/** Prepare the first page in code, and keep all continuations bound to this
 *  audit's immutable queries. A new search cannot accidentally inherit an old
 *  offset. Tokens are opaque, per-audit and stable when a request is repeated;
 *  none of this suppresses previously returned records. */
fun prepareAuditorReview(
    ctx: GraphToolContext,
    propositions: List<CandidateProposition> = emptyList(),
): AuditorReview {
    val deps = GraphDeps(chatStore = ctx.chatStore, graphStore = ctx.graphStore)
    val findInput: JsonElement = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            put(
                "propositions",
                buildJsonObject {
                    put("type", "array")
                    put("minItems", 1)
                    put(
                        "description",
                        "Look up only findings needing a specific additional search. Include each id once.",
                    )
                    putJsonObject("items") {
                        put("type", "object")
                        putJsonObject("properties") {
                            put(
                                "id",
                                buildJsonObject {
                                    put("type", "string")
                                    put("minLength", 1)
                                    put(
                                        "description",
                                        "An id from the proposed findings. Its name, statement and aliases are searched automatically.",
                                    )
                                },
                            )
                            put(
                                "hints",
                                buildJsonObject {
                                    put("type", "array")
                                    put(
                                        "description",
                                        "Optional alternative words or phrases to add to the search. Plain text, not glob patterns.",
                                    )
                                    putJsonObject("items") {
                                        put("type", "string")
                                        put("minLength", 1)
                                    }
                                },
                            )
                            put(
                                "cursor",
                                buildJsonObject {
                                    put("type", "string")
                                    put("minLength", 1)
                                    put(
                                        "description",
                                        "Continue a previous query with its nextCursor. Do not supply hints with a cursor; its query is already fixed. Omit cursor to start a new search at its first page.",
                                    )
                                },
                            )
                        }
                        putJsonArray("required") { add("id") }
                        put("additionalProperties", false)
                    }
                },
            )
        }
        put("additionalProperties", false)
    }
    // Lazily indexed on the first lookup (the reference's `search ??=`): the
    // graph is read once per audit, at the first query — never for a batch
    // that never looks anything up.
    val search by lazy { createPropositionCandidateSearch(getGraph(deps.graphStore).nodes) }
    val continuations = mutableMapOf<String, CandidateRequest>()
    val tokens = mutableMapOf<String, String>()

    fun lookup(requests: List<CandidateLookup>): AuditorCandidateBatch {
        val queries = requests.map { request ->
            val cursor = request.cursor
            if (cursor == null) {
                CandidateRequest(id = request.id, hints = request.hints?.toList())
            } else {
                if (request.hints != null) {
                    throw IllegalArgumentException(
                        "A continuation already fixes its query. Omit hints, or omit cursor to start a new search.",
                    )
                }
                val query = continuations[cursor]
                if (query == null || query.id != request.id) {
                    throw IllegalArgumentException(
                        "Unknown cursor for this finding and audit. Start a fresh lookup without cursor.",
                    )
                }
                query
            }
        }
        val batch: CandidateBatch = propositionCandidateBatch(search, propositions, queries)
        return AuditorCandidateBatch(
            matches = batch.matches.mapIndexed { index, match ->
                var nextCursor: String? = null
                if (match.nextOffset != null) {
                    val query = queries[index].copy(offset = match.nextOffset)
                    val key = buildJsonArray {
                        add(query.id)
                        add(buildJsonArray { for (hint in query.hints ?: emptyList()) add(hint) })
                        add(JsonPrimitive(query.offset))
                    }.toString()
                    val cursor: String = tokens[key] ?: randomUuid()
                    tokens[key] = cursor
                    continuations[cursor] = query
                    nextCursor = cursor
                }
                AuditorCandidateMatch(
                    propositionId = match.propositionId,
                    candidateIds = match.candidateIds,
                    nextCursor = nextCursor,
                )
            },
            candidates = batch.candidates.map {
                AuditorCandidateRecord(
                    id = it.id,
                    name = it.name,
                    statement = it.statement,
                    matchedAliases = it.matchedAliases.toList(),
                    sessions = it.sessions.toList(),
                )
            },
        )
    }

    val initialCandidates = lookup(
        propositions.map { it.id }.distinct().map { CandidateLookup(id = it) },
    )
    val tools: Map<String, AgentTool<*>> = mapOf(
        "find_candidates" to AgentTool<Any?>(
            name = "find_candidates",
            label = "find_candidates",
            description = AUDITOR_FIND_CANDIDATES_DESCRIPTION,
            parameters = findInput,
            execute = serverExecute("find_candidates") { input, _ ->
                val typed = decodeGraphInput(input, FindCandidatesInput.serializer())
                auditorCandidateBatchJson(lookup(typed.propositions))
            },
        ),
        "list_sessions" to AgentTool<Any?>(
            name = "list_sessions",
            label = "list_sessions",
            description = AUDITOR_LIST_SESSIONS_DESCRIPTION,
            parameters = listSessionsInput,
            execute = serverExecute("list_sessions") { _, _ ->
                val sessions = graphSessionIndex(deps)
                if (sessions.isEmpty()) {
                    "The knowledge graph is empty — no session has contributed propositions yet."
                } else {
                    val lines = sessions.mapIndexed { i, s ->
                        "${i + 1}. ${s.name} (${s.kind.name.lowercase()}, ${s.propositions} proposition${if (s.propositions == 1) "" else "s"}) — id: ${s.id}"
                    }
                    "${sessions.size} session(s):\n${lines.joinToString("\n")}"
                }
            },
        ),
        "list_propositions" to AgentTool<Any?>(
            name = "list_propositions",
            label = "list_propositions",
            description = AUDITOR_LIST_PROPOSITIONS_DESCRIPTION,
            parameters = listPropositionsInput,
            execute = serverExecute("list_propositions") { input, _ ->
                val session = input.str("session").orEmpty()
                val propositions = graphSessionPropositions(deps, session)
                if (propositions.isEmpty()) {
                    "No propositions born in session \"$session\". Call list_sessions for the current ids."
                } else {
                    val nodes = getGraph(deps.graphStore).nodes.associate { it.id to it }
                    val lines = propositions.map { p ->
                        val node = nodes[p.nodeId]
                        "- ${p.nodeId} :: ${p.name}\n  statement: ${node?.statement ?: "(unknown)"}"
                    }
                    "${propositions.size} proposition(s) born in this session:\n${lines.joinToString("\n")}"
                }
            },
        ),
    )
    return AuditorReview(initialCandidates = initialCandidates, tools = tools)
}

/**
 * The batch's exact reference JSON: `JSON.stringify(batch)` — field order
 * matches the TS object literal, and `nextCursor` stays an explicit null.
 * (CoreJson's `explicitNulls = false` would drop it on a plain serializer
 * round-trip, so the JSON is written out here.)
 */
private fun auditorCandidateBatchJson(batch: AuditorCandidateBatch): JsonObject = buildJsonObject {
    putJsonArray("matches") {
        for (match in batch.matches) {
            addJsonObject {
                put("propositionId", match.propositionId)
                putJsonArray("candidateIds") { for (id in match.candidateIds) add(id) }
                put("nextCursor", match.nextCursor?.let { JsonPrimitive(it) } ?: JsonNull)
            }
        }
    }
    putJsonArray("candidates") {
        for (candidate in batch.candidates) {
            addJsonObject {
                put("id", candidate.id)
                put("name", candidate.name)
                put("statement", candidate.statement)
                putJsonArray("matchedAliases") { for (alias in candidate.matchedAliases) add(alias) }
                putJsonArray("sessions") { for (session in candidate.sessions) add(session) }
            }
        }
    }
}
