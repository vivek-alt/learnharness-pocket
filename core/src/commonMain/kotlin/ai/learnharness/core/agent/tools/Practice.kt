package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.ToolResult
import ai.learnharness.core.chains.resolveTargetId
import ai.learnharness.core.msg.activeProblemOf
import ai.learnharness.core.practice.practiceProblemInputSchema
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.obj
import ai.learnharness.core.serial.str
import ai.learnharness.core.util.HealSchema
import ai.learnharness.core.util.PropSchema
import ai.learnharness.core.util.healEncodedArguments
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * THE PRACTICE TOOLS (practice sessions, owner design 2026-10-04): the
 * practice agent's ENTIRE toolset — `problem` (pose: terminates the turn;
 * the commitment rides the call's arguments, hidden from the learner UI)
 * and `conclude` (end the problem: normal result, the turn continues so
 * the same reply can reveal + pose the next). The gating law (owner
 * ruling): an agent cannot pose while a problem is active and cannot
 * conclude with nothing active — activeProblemOf is the single fold both
 * gates read. Port of src/agent/tools/practice.ts.
 *
 * Mechanics-only descriptions (the doctrine ruling, 2026-10-04): the tool
 * descriptions carry WHAT to pass and WHAT happens — the theory, the
 * commit-before-pose law, the hint ladder all live in the system prompt
 * (prompts/practice/10-doctrine.md).
 */

/**
 * TURN-SCOPED GATE STATE (the BKT incident, 2026-10-05): the gates used
 * to read the STORED record — but the record freezes at the turn's
 * write-ahead (persistTurn lands only at turn END), so a mid-turn
 * conclude → pose pair could never see each other: every conclude
 * succeeded against the stale record and every following pose died on
 * "a problem is already active" until the model gave up ("the problem
 * slot is stuck"). The gate seeds ONCE from the record at construction
 * (one practiceTools per turn — chat-handler builds the agent per
 * request, so there is no cross-turn leakage), and the executes flip
 * this closure — the intra-turn truth the record cannot hold yet.
 */
interface PracticeGate {
    var problemActive: Boolean
}

/** Seed the turn's gate from the record (result-aware activeProblemOf —
 *  only a cleanly-posed problem counts). */
fun createPracticeGate(ctx: PracticeToolContext): PracticeGate {
    val record = ctx.chatStore.getChat(ctx.chatId)
    return object : PracticeGate {
        override var problemActive: Boolean =
            if (record != null) activeProblemOf(record.messages) != null else false
    }
}

// ─── problem: the pose ───────────────────────────────────────────────────────

/** The native common practice pose schema (practice-problems.ts). */
val problemInputObject: JsonElement = practiceProblemInputSchema

/** Static<typeof problemInputObject>. */
@Serializable
data class ProblemInput(
    val statement: String,
    val mode: String,
    val target: List<String>? = null,
    val modelSolution: String,
)

/** The schema slice the gate/execute reads (TS: `{ target?: string[] }`). */
private fun targetOf(input: JsonElement?): JsonArray? =
    (input as? JsonObject)?.get("target") as? JsonArray

/**
 * Map the reference's `healEncodedArguments(args, parameters)` onto the
 * Kotlin pure-function signature, which takes the extracted [HealSchema]
 * (mirrors the private reader in Heal.kt).
 */
private fun propSchemaFrom(el: JsonElement?): PropSchema = PropSchema(
    type = el.str("type"),
    const = el.nested("const"),
    anyOf = el.arr("anyOf").orEmpty().map { propSchemaFrom(it) },
)

private fun healSchemaOf(parameters: JsonElement?): HealSchema {
    val props = parameters.nested("properties").obj() ?: return HealSchema(null)
    return HealSchema(props.mapValues { (_, prop) -> propSchemaFrom(prop) })
}

/**
 * TARGET NORMALIZATION (owner round 9): names silently become ids — the
 * RECORD carries canonical ids (the mastery trace groups on them);
 * unresolvable strings pass through for execute to reject.
 * UNTAGGED PROBLEMS (owner round 12): an explicit empty list is the model
 * saying "no targets" — healed AWAY, so the record's canonical form is
 * tagged-or-absent, never [].
 */
private fun normalizeProblemTarget(
    healed: JsonElement?,
    graphNodes: (() -> List<GraphNodeSummary>)?,
): JsonElement? {
    if (healed !is JsonObject) return healed
    val target = healed["target"]
    if (graphNodes == null) {
        return if (target is JsonArray && target.isEmpty()) {
            JsonObject(healed.filterKeys { it != "target" })
        } else {
            healed
        }
    }
    if (target !is JsonArray || target.isEmpty()) return JsonObject(healed.filterKeys { it != "target" })
    val list = graphNodes()
    val normalized: List<JsonElement> = target.map { t ->
        val s = (t as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (s == null) {
            t
        } else {
            val resolved = resolveTargetId(s, list)
            if (resolved != null) JsonPrimitive(resolved) else t
        }
    }
    if (normalized.indices.all { normalized[it] == target[it] }) return healed
    val out = healed.toMutableMap()
    out["target"] = JsonArray(normalized)
    return JsonObject(out)
}

fun problemTool(
    gate: PracticeGate,
    graphNodes: (() -> List<GraphNodeSummary>)? = null,
): AgentTool<ProblemInput> {
    return AgentTool<ProblemInput>(
        name = "problem",
        label = "problem",
        description = "Pose one practice problem. Ends the turn — the learner works in the thinking field; their thinking " +
            "traces and answer commits arrive back as labeled messages. The modelSolution rides this call's " +
            "arguments and stays hidden from the learner until you conclude (conclude shows it verbatim — the " +
            "reveal needs no new field). Only one problem may be active — conclude it before posing the next.",
        parameters = problemInputObject,
        executionMode = "sequential",
        prepareArguments = { args ->
            val healed = healEncodedArguments(args, healSchemaOf(problemInputObject))
            normalizeProblemTarget(healed, graphNodes)
        },
        execute = { _, input ->
            admitPracticeProblem(gate, input, graphNodes) ?: problemResult()
        },
    )
}

/** One synchronous admission for native AND plugin poses; no await can split the gate. */
fun admitPracticeProblem(
    gate: PracticeGate,
    input: JsonElement?,
    graphNodes: (() -> List<GraphNodeSummary>)? = null,
    toolName: String = "problem",
): ToolResult? {
    if (gate.problemActive) {
        return invalidInputResult(
            toolName,
            listOf("a problem is already active — call conclude on it before posing the next one"),
        )
    }
    val target = targetOf(input)
    if (graphNodes != null && target != null && target.isNotEmpty()) {
        val list = graphNodes()
        val unknown = target.filter { t ->
            val s = (t as? JsonPrimitive)?.takeIf { it.isString }?.content
            s == null || resolveTargetId(s, list) == null
        }
        if (unknown.isNotEmpty()) {
            return invalidInputResult(
                toolName,
                listOf(
                    "target ${JsonArray(unknown)} is not a known proposition — targets must be proposition ids from the session context; if the material is not in the map, omit target entirely",
                ),
            )
        }
    }
    gate.problemActive = true
    return null
}

// ─── conclude: the end of a problem ──────────────────────────────────────────

/** TypeBox literal union without/with `Type.Null()`. */
private fun literalUnion(values: List<String>, description: String, nullable: Boolean): JsonElement =
    buildJsonObject {
        putJsonArray("anyOf") {
            for (v in values) add(buildJsonObject { put("const", v) })
            if (nullable) add(buildJsonObject { put("type", "null") })
        }
        put("description", description)
    }

val concludeInputObject: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put(
            "outcome",
            literalUnion(
                listOf("solved", "solvedWithHints", "movedOn", "surrendered", "dismissed"),
                "REQUIRED — the outcome: solved, solvedWithHints, movedOn, or surrendered — bare words, no quotes (dismissed is synthesized, never yours).",
                nullable = false,
            ),
        )
        put(
            "verdict",
            buildJsonObject {
                put("type", "string")
                put(
                    "description",
                    "REQUIRED — the plain-language verdict: what was credited, where it broke. On a wrong answer: localize the break, do NOT give the correction.",
                )
            },
        )
        put(
            "rung",
            literalUnion(
                listOf("R0", "R1", "R2", "R3", "R4", "R5"),
                "REQUIRED — the hint-ladder rung the problem needed: R0 through R5, or null = no hint was given (bare, no quotes).",
                nullable = true,
            ),
        )
        put(
            "missClass",
            literalUnion(
                listOf("cue", "discrimination", "execution", "careless", "structural"),
                "REQUIRED — the miss classification: cue, discrimination, execution, careless, or structural — or null = no miss (bare, no quotes).",
                nullable = true,
            ),
        )
        put(
            "retest",
            buildJsonObject {
                put("type", "boolean")
                put("description", "REQUIRED — true marks the problem for a fresh-surface retest before the session ends.")
            },
        )
    }
    putJsonArray("required") {
        add("outcome")
        add("verdict")
        add("rung")
        add("missClass")
        add("retest")
    }
}

/** Static<typeof concludeInputObject>. */
@Serializable
data class ConcludeInput(
    val outcome: String,
    val verdict: String,
    val rung: String?,
    val missClass: String?,
    val retest: Boolean,
)

fun concludeTool(gate: PracticeGate): AgentTool<ConcludeInput> {
    return AgentTool<ConcludeInput>(
        name = "conclude",
        label = "conclude",
        description = "Conclude the active problem: records the outcome + verdict, reveals the committed solution, and frees " +
            "the learner's composer. After the result, say your closing words about the learner's work if useful, then " +
            "END YOUR TURN — no further tool calls. The next problem is NEVER posed here: it waits for the learner's " +
            "explicit go-ahead (a *Next problem* message, or their own words asking for the next one). Between problems, " +
            "answer their questions about the concluded one. Nothing may conclude unless a problem is active.",
        parameters = concludeInputObject,
        prepareArguments = { args -> healEncodedArguments(args, healSchemaOf(concludeInputObject)) },
        executionMode = "sequential",
        execute = { _, _ ->
            if (!gate.problemActive) {
                invalidInputResult("conclude", listOf("no active problem to conclude — pose one first"))
            } else {
                gate.problemActive = false
                concludeResult()
            }
        },
    )
}

/** The practice toolset (the practice agent's whole registry). */
fun practiceTools(
    ctx: PracticeToolContext,
    gate: PracticeGate = createPracticeGate(ctx),
): Map<String, AgentTool<*>> {
    // ONE gate per turn, shared by native/plugin poses and conclude.
    // THE RARELY-NEEDED SET (owner round 10): read/ls/find/grep over the
    // learner's files (always — the same read-only set the teacher and
    // prober carry), the research + pdf jobs (available without search
    // keys; demo/visual stay teach-only), and
    // the prober's map readers when the settings gate opened. None are
    // toggle-filtered: problem/conclude are the session; these are
    // exceptions the doctrine says to reach for rarely.
    val jobs = ctx.jobs?.let { jobTools(it) }
    val tools = LinkedHashMap<String, AgentTool<*>>()
    tools["problem"] = problemTool(gate, ctx.graphNodes)
    tools["conclude"] = concludeTool(gate)
    tools["read"] = readTool
    tools["ls"] = lsTool
    tools["find"] = findTool
    tools["grep"] = grepTool
    jobs?.get("research")?.let { tools["research"] = it }
    jobs?.let { tools["pdf"] = it["pdf"]!! }
    ctx.graph?.let { tools.putAll(proberGraphTools(it)) }
    // healToolRecord (owner, 2026-10-09 — the whitehead generalization):
    // the standard argument heal over the WHOLE registry. problem/conclude
    // keep their own (target-normalizing) prepareArguments as the composed
    // inner pass; the double heal is idempotent by construction.
    return healToolRecord(tools)
}
