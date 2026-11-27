package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.ToolResult
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.PlanEdge
import ai.learnharness.core.contracts.PlanNode
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.pending.TOGGLEABLE_TOOLS
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.ports.JobStore
import ai.learnharness.core.question.QuizInputBase
import ai.learnharness.core.question.quizInputProblems
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeJobStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/question-tools.test.ts`.
 *
 * The agent-split question tools (docs/archive/probe-teach-split.md §1):
 *
 *  - teachQuizToolFor — the TEACHER's quiz: the shared authoring contract +
 *    the per-session plan-nodeId validation (position signal; a mismatched id
 *    is rejected at the call boundary and returns to the agent to fix).
 *  - createProberTools — the PROBER's quiz has NO nodeId field at all (the
 *    schema is built from quizInputBase; the key is stripped if the model
 *    tries anyway), plus ask + probe_done.
 *
 * The grading contract (question-core) is shared and untouched by both.
 *
 * PORT ADAPTATIONS: the reference's `boundaryParse` ran
 * `Value.Check(tool.parameters, input)` before `execute`. The question tools
 * now carry the TypeBox-equivalent JSON schemas on `AgentTool.parameters`
 * (ToolSchemas.kt); [boundaryAccepts] below is the small structural checker
 * these cases use in place of TypeBox's Value.Check. The provider's real
 * validator remains outside commonMain, so its error TEXT is not asserted.
 * The shared-prompt read in the last group is also skipped (common code has no
 * classpath/resource IO; PromptComposerTest owns bundled-prompt composition).
 */
class QuestionToolsTest {
    // ─── fixtures ──────────────────────────────────────────────────────────

    private fun validQuiz(nodeId: String? = "arith"): JsonObject = buildJsonObject {
        put("question", "What is 2 + 2?")
        put(
            "options",
            buildJsonArray {
                add(buildJsonObject { put("label", "3"); put("value", "3") })
                add(buildJsonObject { put("label", "4"); put("value", "4") })
            },
        )
        put("correctAnswer", "4")
        put("explanation", "Arithmetic.")
        put("type", "check")
        if (nodeId != null) put("nodeId", nodeId)
    }

    private fun planCtx(chatId: String, store: ChatStore): PlanToolContext = object : PlanToolContext {
        override val chatId: String = chatId
        override val chatStore: ChatStore = store
    }

    private fun proberCtx(chatId: String, store: ChatStore): ProberToolContext = object : ProberToolContext {
        override val chatId: String = chatId
        override val chatStore: ChatStore = store
        override val deliver: (SteerMessage) -> Unit = {}
        override val jobStore: JobStore = FakeJobStore()
        override val spawn: (JobRecord, JsonElement) -> Unit = { _, _ -> }
        override val searchAvailable: (() -> Boolean)? = null
        override val graphStore: GraphStore? = null
    }

    private fun teacherCtx(chatId: String, store: ChatStore): TeacherToolContext = object : TeacherToolContext {
        override val chatId: String = chatId
        override val chatStore: ChatStore = store
        override val jobStore: JobStore = FakeJobStore()
        override val spawn: (JobRecord, JsonElement) -> Unit = { _, _ -> }
        override val searchAvailable: (() -> Boolean)? = null
    }

    private fun newChat(store: FakeChatStore, title: String): String = store.createChat(title).id

    private fun saveTree(store: FakeChatStore, chatId: String, nodes: List<PlanNode>, edges: List<PlanEdge> = emptyList()) {
        store.saveTree(chatId, PlanTree(nodes = nodes, edges = edges, version = 1))
    }

    /** The execute half of the reference's boundaryParse (schema half skipped). */
    private fun execute(tool: AgentTool<*>, input: JsonElement): ToolResult =
        runBlocking { tool.execute("tc", input) }

    private fun problemLines(result: ToolResult?): List<String> {
        val details = result?.details as? JsonObject ?: return emptyList()
        return (details["problems"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }
    }

    /** JSON.stringify(body, null, 2) — the reference's pretty-print shape. */
    private fun pretty(body: JsonElement): String =
        Json { prettyPrint = true; prettyPrintIndent = "  " }
            .encodeToString(JsonElement.serializer(), body)

    // ─── the TypeBox-equivalent structural checker ─────────────────────────

    /** The subset of draft-07 TypeBox emits for these tool schemas:
     *  type/object/array/string/boolean, required, properties, items,
     *  minItems, anyOf and const. Unknown keys are allowed (TypeBox's
     *  default), exactly as the reference relied on. */
    private fun schemaAccepts(schema: JsonElement, value: JsonElement): Boolean {
        val obj = schema as? JsonObject ?: return true
        (obj["const"] as? JsonPrimitive)?.let { return value == it }
        val anyOf = obj["anyOf"] as? JsonArray
        if (anyOf != null) return anyOf.any { schemaAccepts(it, value) }
        val type = (obj["type"] as? JsonPrimitive)?.content ?: return true
        return when (type) {
            "object" -> {
                if (value !is JsonObject) return false
                val required = (obj["required"] as? JsonArray).orEmpty()
                    .map { (it as JsonPrimitive).content }
                if (required.any { it !in value }) return false
                val properties = obj["properties"] as? JsonObject ?: JsonObject(emptyMap())
                properties.all { (name, prop) ->
                    !value.containsKey(name) || schemaAccepts(prop, value.getValue(name))
                }
            }
            "array" -> {
                if (value !is JsonArray) return false
                val minItems = (obj["minItems"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
                val items = obj["items"]
                value.size >= minItems && (items == null || value.all { schemaAccepts(items, it) })
            }
            "string" -> value is JsonPrimitive && value.isString
            "boolean" -> value is JsonPrimitive && !value.isString &&
                (value.content == "true" || value.content == "false")
            else -> true
        }
    }

    /** The structural half of the reference's boundaryParse. */
    private fun boundaryAccepts(tool: AgentTool<*>, input: JsonElement): Boolean =
        tool.parameters?.let { schemaAccepts(it, input) } ?: true

    private fun schemaProperties(schema: JsonElement): JsonObject =
        (schema as? JsonObject)?.get("properties") as? JsonObject ?: JsonObject(emptyMap())

    private fun schemaRequired(schema: JsonElement): List<String> =
        ((schema as? JsonObject)?.get("required") as? JsonArray).orEmpty()
            .map { (it as JsonPrimitive).content }

    // ─── teachQuizToolFor: the dynamic plan-nodeId validation ──────────────

    @Test
    fun acceptsANodeIdThatMatchesANodeOfTheSessionsTree() {
        val store = FakeChatStore()
        val chatId = newChat(store, "NodeId: valid")
        saveTree(
            store, chatId,
            nodes = listOf(PlanNode("arith", "Arithmetic"), PlanNode("expressions", "Expressions")),
            edges = listOf(PlanEdge("arith", "expressions")),
        )
        val res = execute(teachQuizToolFor(planCtx(chatId, store)), validQuiz("expressions"))
        assertEquals(false, res.isError)
    }

    @Test
    fun rejectsANodeIdThatMatchesNoNodeWithAMessageListingTheSlugs() {
        val store = FakeChatStore()
        val chatId = newChat(store, "NodeId: typo")
        saveTree(store, chatId, nodes = listOf(PlanNode("arith", "Arithmetic")))
        val res = execute(teachQuizToolFor(planCtx(chatId, store)), validQuiz("arithmetic"))
        assertEquals(true, res.isError)
        val msg = problemLines(res).joinToString("\n")
        assertTrue(Regex("matches no node").containsMatchIn(msg), msg)
        assertTrue(Regex("arith").containsMatchIn(msg), msg)
    }

    @Test
    fun noTreeYetAnyNodeIdIsRejectedQuizzesWaitForPlanInit() {
        val store = FakeChatStore()
        val chatId = newChat(store, "NodeId: no tree")
        val tool = teachQuizToolFor(planCtx(chatId, store))
        val res = execute(tool, validQuiz("anything"))
        assertEquals(true, res.isError)
        assertTrue(
            Regex("No plan map exists yet — call plan_init").containsMatchIn(problemLines(res).last()),
            problemLines(res).last(),
        )
    }

    /**
     * Owner ruling 2026-09-26: no untagged quizzes.
     *
     * The reference's structural pin (`Value.Errors(quizInputObject, untagged)`
     * names nodeId) now runs against the ported schema: the schema declares
     * nodeId required and rejects the untagged call. The execute-side
     * refinement still rejects it too, because nodeIdProblem sees the empty id.
     */
    @Test
    fun missingNodeIdIsRejectedAtTheBoundary() {
        val store = FakeChatStore()
        val chatId = newChat(store, "NodeId: required")
        saveTree(store, chatId, nodes = listOf(PlanNode("arith", "Arithmetic")))
        val tool = teachQuizToolFor(planCtx(chatId, store))
        val untagged = validQuiz(nodeId = null)
        assertFalse(boundaryAccepts(tool, untagged), "the schema rejects the untagged call")
        assertTrue("nodeId" in schemaRequired(tool.parameters!!), "the schema rejection names nodeId so the model can retry tagged")
        val res = execute(tool, untagged)
        assertEquals(true, res.isError, "an untagged quiz must be rejected back to the model")
        assertTrue(
            problemLines(res).joinToString("\n").contains("nodeId"),
            "the rejection names nodeId so the model can retry tagged",
        )
    }

    @Test
    fun readsTheLiveRecordAPlanInitMutationMidTurnIsHonoredImmediately() {
        val store = FakeChatStore()
        val chatId = newChat(store, "NodeId: live record")
        val tool = teachQuizToolFor(planCtx(chatId, store))

        val before = execute(tool, validQuiz("fresh-node"))
        assertEquals(true, before.isError, "no tree yet → rejected")

        saveTree(store, chatId, nodes = listOf(PlanNode("fresh-node", "Just initialized")))
        val after = execute(tool, validQuiz("fresh-node"))
        assertEquals(false, after.isError, "the same id validates once the tree exists — same turn")
    }

    @Test
    fun theSharedGradingRulesStillChainFirst() {
        val store = FakeChatStore()
        val chatId = newChat(store, "NodeId: grading rules intact")
        val input = buildJsonObject {
            for ((k, v) in validQuiz("ghost")) put(k, v)
            put("correctAnswer", "42") // matches no option — question-core's rule
        }
        val res = execute(teachQuizToolFor(planCtx(chatId, store)), input)
        assertEquals(true, res.isError)
        val msgs = problemLines(res).joinToString("\n")
        assertTrue(Regex("correctAnswer").containsMatchIn(msgs), msgs)
        assertTrue(Regex("matches no node").containsMatchIn(msgs), msgs)
    }

    // ─── the prober's quiz: no nodeId field at all ─────────────────────────

    /**
     * The wire-schema assertions now run: the probe schema accepts a plain
     * quiz, tolerates unknown keys (TypeBox's default), and carries no nodeId
     * property. The display parse seam (parseQuizInput) still proves the
     * smuggled key is stripped before the dock.
     */
    @Test
    fun theProbeSchemaAcceptsAPlainQuizAndTheDockParseStripsSmuggledNodeId() {
        assertTrue(boundaryAccepts(probeQuizTool, validQuiz(nodeId = null)))
        val smuggled = validQuiz("anything")
        assertTrue(boundaryAccepts(probeQuizTool, smuggled), "unknown keys pass Check — no session check to fail")
        assertFalse(
            "nodeId" in schemaProperties(probeQuizTool.parameters!!),
            "the field isn't the prober's to set",
        )

        val plain = execute(probeQuizTool, validQuiz(nodeId = null))
        assertEquals(false, plain.isError)
        val smuggledRun = execute(probeQuizTool, smuggled)
        assertEquals(false, smuggledRun.isError, "no session check to fail — the field isn't the prober's to set")

        val cleaned = ai.learnharness.core.toolparts.parseQuizInput(smuggled)
        assertNotNull(cleaned)
        assertFalse(
            (cleaned as JsonObject).containsKey("nodeId"),
            "the dock parse strips it",
        )
    }

    @Test
    fun theProbersToolRegistryCarriesTheNodeIdLessQuizProbeDoneAndTheLearnerFilesystemSet() {
        val store = FakeChatStore()
        val chatId = newChat(store, "Prober: registry")
        val ctx = proberCtx(chatId, store)
        val tools = createProberTools(ctx)
        // Fix wave (2026-09-20): the owner ruling adds research + pdf dispatch
        // to the probe phase's registry (demo/visual stay teach-only).
        assertEquals(
            listOf("ask_user_question", "find", "grep", "ls", "pdf", "probe", "probe_done", "read", "research"),
            tools.keys.sorted(),
        )
        // The probe tool carries its wire schema; unknown keys are tolerated,
        // and nodeId is not one of its properties.
        val probe = tools.getValue("probe")
        assertTrue(boundaryAccepts(probe, validQuiz("anything")))
        assertFalse("nodeId" in schemaProperties(probe.parameters!!))
    }

    // ─── the description example (owner, 2026-10-12) ───────────────────────

    /**
     * Argument-order ruling (owner 2026-10-09): the required pair leads the
     * teach schemas — fields generated first get dropped least. The shared
     * quiz base order is explanation BEFORE correctAnswer (reason, then
     * commit).
     */
    @Test
    fun theQuestionSchemasCarryTheReferencePropertyOrderAndRequiredSets() {
        val store = FakeChatStore()
        val teachQuiz = teachQuizToolFor(planCtx("chat_x", store)).parameters!!
        assertEquals(
            listOf("type", "nodeId", "question", "options", "multiSelect", "explanation", "correctAnswer", "details"),
            schemaProperties(teachQuiz).keys.toList(),
        )
        assertEquals(
            listOf("type", "nodeId", "question", "options", "explanation", "correctAnswer"),
            schemaRequired(teachQuiz),
        )

        assertEquals(
            listOf("question", "options", "multiSelect", "explanation", "correctAnswer", "details"),
            schemaProperties(probeQuizTool.parameters!!).keys.toList(),
            "the probe quiz carries no type/nodeId",
        )
        assertEquals(
            listOf("question", "options", "explanation", "correctAnswer"),
            schemaRequired(probeQuizTool.parameters!!),
        )

        val teachExplain = teachExplainToolFor(planCtx("chat_x", store)).parameters!!
        assertEquals(
            listOf("type", "nodeId", "question", "correctAnswer", "details"),
            schemaProperties(teachExplain).keys.toList(),
        )
        assertEquals(listOf("type", "nodeId", "question", "correctAnswer"), schemaRequired(teachExplain))
        assertEquals(
            listOf("question", "correctAnswer", "details"),
            schemaProperties(probeExplainTool.parameters!!).keys.toList(),
        )
    }

    @Test
    fun theCanonicalBodyIsSchemaValidAndAuthoringClean() {
        val authoring = CoreJson.json.decodeFromJsonElement(QuizInputBase.serializer(), quizExampleBody)
        assertEquals(emptyList(), quizInputProblems(authoring))
        assertTrue(boundaryAccepts(probeQuizTool, quizExampleBody), "the probe schema accepts the canonical body")
        val teachExample = buildJsonObject {
            put("type", "check")
            put("nodeId", "chain-rule")
            for ((k, v) in (quizExampleBody as JsonObject)) put(k, v)
        }
        assertTrue(boundaryAccepts(teachQuizToolFor(planCtx("chat_x", FakeChatStore())), teachExample))
    }

    @Test
    fun probeTheSerializedBodyRidesTheDescriptionWithCorrectJsonEscapingNoPhaseMetadata() {
        val desc = probeQuizTool.description
        assertTrue(
            desc.contains("```json\n" + pretty(quizExampleBody) + "\n```"),
            "the example is the exact JSON.stringify of the canonical body",
        )
        // The escaping exemplar must be VISIBLE as wire text — the runtime
        // string carries literal double backslashes, exactly what the model
        // must type inside JSON.
        assertTrue(desc.contains("A signal is \$y=\\\\sin(2x)\$"), "LaTeX command backslash shows doubled")
        assertTrue(desc.contains("a LaTeX backslash is \\\\ and a newline is \\n"), "the one-line escaping hint")
        assertFalse(desc.contains("nodeId"), "probe example carries no phase metadata")
    }

    @Test
    fun quizTheRequiredPairLeadsTheExampleWithThePlanIdCaveat() {
        val store = FakeChatStore()
        val chatId = newChat(store, "Teacher: description example")
        val desc = teachQuizToolFor(planCtx(chatId, store)).description
        val teachExample = buildJsonObject {
            put("type", "check")
            put("nodeId", "chain-rule")
            for ((k, v) in (quizExampleBody as JsonObject)) put(k, v)
        }
        assertTrue(desc.contains("```json\n" + pretty(teachExample) + "\n```"))
        // The 2026-10-09 drop-order ruling: type+nodeId LEAD the object —
        // fields generated first get dropped least.
        assertTrue(
            Regex("```json\n\\{\n  \"type\": \"check\",\n  \"nodeId\": \"chain-rule\",").containsMatchIn(desc),
            "type and nodeId lead the serialized example",
        )
        assertTrue(
            desc.contains("illustrative — copy an exact id from this session's plan_init"),
            "the illustrative-nodeId caveat",
        )
    }

    // ─── tool availability (2026-09 settings seam) ─────────────────────────

    @Test
    fun toggleableToolsAreTheSubAgentDispatchTools() {
        // THE DEFINITIVE vocabulary (adjudicated with the user 2026-09-19, P2
        // reconciliation): the job tools only. quiz/ask_user_question are
        // permanently always-on (the prober's assessment + teaching doctrine
        // are built on graded questions — the wedge danger), as are the
        // learner-fs set, plan tools, and probe_done. The settings WRITE side
        // validates against this list (settings-body).
        assertEquals(listOf("research", "demo", "visual", "pdf"), TOGGLEABLE_TOOLS)
    }

    @Test
    fun createProberToolsAbsentRecordIsFullSetExplicitFalseDropsExactlyThatToolProbeDoneSurvives() {
        val store = FakeChatStore()
        val chatId = newChat(store, "Prober: toggles")
        val ctx = proberCtx(chatId, store)
        val full = listOf(
            "ask_user_question", "find", "grep", "ls", "pdf", "probe", "probe_done", "read", "research",
        )
        assertEquals(full, createProberTools(ctx).keys.sorted())

        val noAsk = createProberTools(ctx, mapOf("ask_user_question" to false))
        assertEquals(
            listOf("find", "grep", "ls", "pdf", "probe", "probe_done", "read", "research"),
            noAsk.keys.sorted(),
        )

        // Quizzing is mechanics-managed now (owner 2026-09-27): quiz/explain
        // NEVER pass through the generic filter — hand-written quiz:false is a
        // no-op (the wedge danger stands: a quiz-less prober collapses its
        // assessment flow). probe_done is never droppable — it ends the phase.
        val noQuiz = createProberTools(ctx, mapOf("quiz" to false))
        assertEquals(full, noQuiz.keys.sorted())
        // The mechanic switch (owner 2026-09-27): tools.explain === true arms
        // free-recall — explain in, quiz out, exactly one quizzing tool.
        val free = createProberTools(ctx, mapOf("explain" to true))
        assertEquals(
            listOf("ask_user_question", "find", "grep", "ls", "pdf", "probe_done", "read", "recall", "research"),
            free.keys.sorted(),
        )
        assertNotNull(
            createProberTools(ctx, mapOf("probe_done" to false))["probe_done"],
            "probe_done always-on",
        )
    }

    @Test
    fun createTeacherToolsResearchFalseRemovesExactlyResearchUnknownKeysAreNoOps() {
        val store = FakeChatStore()
        val chatId = newChat(store, "Teacher: toggles")
        val ctx = teacherCtx(chatId, store)
        val full = createTeacherTools(ctx).keys.sorted()
        assertEquals(
            listOf(
                "ask_user_question", "demo", "find", "grep", "ls", "pdf", "plan_init", "quiz", "read",
                "research", "show_image", "visual",
            ),
            full,
        )

        assertEquals(
            listOf(
                "ask_user_question", "demo", "find", "grep", "ls", "pdf", "plan_init", "quiz", "read",
                "show_image", "visual",
            ),
            createTeacherTools(ctx, mapOf("research" to false)).keys.sorted(),
        )

        // absent = enabled: an empty record and undefined behave identically
        assertEquals(
            createTeacherTools(ctx, emptyMap()).keys.sorted(),
            full,
            "absent keys mean enabled — old records behave exactly as today",
        )

        // The mechanic switch (owner 2026-09-27): free-recall swaps the teach
        // quiz for the teach explain — one quizzing tool, whichever is armed.
        val freeFull = listOf(
            "ask_user_question", "demo", "explain", "find", "grep", "ls", "pdf", "plan_init", "read",
            "research", "show_image", "visual",
        )
        assertEquals(freeFull, createTeacherTools(ctx, mapOf("explain" to true)).keys.sorted())
        assertEquals(
            freeFull.filter { it != "research" },
            createTeacherTools(ctx, mapOf("explain" to true, "research" to false)).keys.sorted(),
            "mechanics and plain toggles compose",
        )
    }

    // ─── prepareArguments: the GLM string-encoded options guard ────────────

    private val goodOptions: JsonArray = buildJsonArray {
        add(buildJsonObject { put("label", "The slope of the tangent line"); put("value", "slope") })
        add(buildJsonObject { put("label", "The value of the curve"); put("value", "value") })
    }
    private val asString: String = goodOptions.toString()

    @Test
    fun coercesStringEncodedOptionsOnAllThreeQuestionTools() {
        // The gradient-descent session (chat_muhskq6p): 6 of 7 quiz validation
        // failures were `options` arriving as a JSON-encoded STRING. pi runs
        // prepareArguments BEFORE schema validation — the coerced call lands
        // instead of bouncing back as a wasted retry turn.
        runBlocking {
            val store = FakeChatStore()
            for (tool in listOf(
                askUserQuestionTool,
                probeQuizTool,
                teachQuizToolFor(planCtx("chat_x", store)),
            )) {
                val prepare = tool.prepareArguments
                assertNotNull(prepare, "${tool.name} has the hook")
                val out = prepare(
                    buildJsonObject {
                        put("question", "q")
                        put("options", asString)
                        put("correctAnswer", "slope")
                        put("explanation", "e")
                    },
                )
                assertEquals(goodOptions, (out as JsonObject)["options"], "${tool.name} coerces the string to an array")
            }
        }
    }

    @Test
    fun passesEverythingElseThroughUntouched() {
        runBlocking {
            val prepare = probeQuizTool.prepareArguments!!
            val arrayArgs = buildJsonObject {
                put("question", "q")
                put("options", goodOptions)
                put("correctAnswer", "slope")
                put("explanation", "e")
            }
            assertSame(arrayArgs, prepare(arrayArgs), "array args return the SAME object (no defensive copies)")
            val unparseable = buildJsonObject {
                put("question", "q")
                put("options", "not json")
                put("correctAnswer", "slope")
                put("explanation", "e")
            }
            assertSame(
                unparseable,
                prepare(unparseable),
                "unparseable strings pass through — validation reports honestly",
            )
        }
    }

    // ─── the explain tool boundary (free-recall, owner 2026-09-27) ─────────

    private fun validExplain(nodeId: String? = "arith"): JsonObject = buildJsonObject {
        put("question", "Explain why the null result matters.")
        put(
            "correctAnswer",
            "It ruled out the aether — a stationary aether predicts a fringe shift, and none was seen.",
        )
        if (nodeId != null) put("nodeId", nodeId)
        put("type", "check")
    }

    @Test
    fun explainAcceptsANodeIdMatchingATreeNode() {
        val store = FakeChatStore()
        val chatId = newChat(store, "Explain nodeId: valid")
        saveTree(
            store, chatId,
            nodes = listOf(PlanNode("arith", "Arithmetic"), PlanNode("expressions", "Expressions")),
            edges = listOf(PlanEdge("arith", "expressions")),
        )
        val res = execute(teachExplainToolFor(planCtx(chatId, store)), validExplain("expressions"))
        assertEquals(false, res.isError)
    }

    @Test
    fun explainRejectsAnOffMapNodeIdWithTheSlugsListed() {
        val store = FakeChatStore()
        val chatId = newChat(store, "Explain nodeId: typo")
        saveTree(store, chatId, nodes = listOf(PlanNode("arith", "A")))
        val res = execute(teachExplainToolFor(planCtx(chatId, store)), validExplain("arithmetic"))
        assertEquals(true, res.isError)
        assertTrue(
            Regex("matches no node").containsMatchIn(problemLines(res).joinToString("\n")),
            problemLines(res).joinToString("\n"),
        )
    }

    @Test
    fun explainNoTreeYetIsRejectedChecksWaitForPlanInit() {
        val store = FakeChatStore()
        val chatId = newChat(store, "Explain nodeId: no tree")
        val res = execute(teachExplainToolFor(planCtx(chatId, store)), validExplain())
        assertEquals(true, res.isError)
        assertTrue(
            Regex("No plan map exists yet — call plan_init").containsMatchIn(problemLines(res).last()),
            problemLines(res).last(),
        )
    }

    @Test
    fun anEmptyExplainCommitmentIsRejectedAtTheBoundary() {
        val store = FakeChatStore()
        val chatId = newChat(store, "Explain: empty commitment")
        saveTree(store, chatId, nodes = listOf(PlanNode("arith", "A")))
        val input = buildJsonObject {
            for ((k, v) in validExplain()) put(k, v)
            put("correctAnswer", "   ")
        }
        val res = execute(teachExplainToolFor(planCtx(chatId, store)), input)
        assertEquals(true, res.isError)
        assertTrue(
            Regex("correctAnswer is required").containsMatchIn(problemLines(res).joinToString("\n")),
            problemLines(res).joinToString("\n"),
        )
    }

    /**
     * The probe explain schema carries no nodeId; the commitment contract
     * still binds through execute.
     */
    @Test
    fun theProberExplainCarriesNoNodeIdAndTheCommitmentContractStillBinds() {
        assertFalse(
            "nodeId" in schemaProperties(probeExplainTool.parameters!!),
            "the field isn't the prober's to set",
        )
        val okInput = buildJsonObject {
            put("question", "Explain what a derivative measures.")
            put(
                "correctAnswer",
                "The instantaneous rate of change at a point — the limit the slopes converge to.",
            )
        }
        assertTrue(boundaryAccepts(probeExplainTool, okInput))
        val ok = execute(probeExplainTool, okInput)
        assertEquals(false, ok.isError)
        val empty = execute(
            probeExplainTool,
            buildJsonObject {
                put("question", "q")
                put("correctAnswer", " ")
            },
        )
        assertEquals(true, empty.isError)
    }

    // ─── descriptions are MECHANICS (owner 2026-10-03) ─────────────────────
    // Question-design doctrine lives in the system prompt (shared craft chunk +
    // teacher fragments), NOT in tool descriptions. A description that teaches
    // the model how to write questions drifts the moment a new variant (prober,
    // future adaptive practice) reuses the tool with a different doctrine.

    @Test
    fun quizDescriptionsCarryNoCraftDoctrineAndMechanicsIntact() {
        val store = FakeChatStore()
        val teachQuiz = teachQuizToolFor(planCtx("chat_x", store))
        for ((name, tool) in listOf("teach quiz" to teachQuiz, "probe quiz" to probeQuizTool)) {
            val d = tool.description
            for (banned in listOf("asymmetry", "distractor", "believable", "misconception")) {
                assertFalse(d.lowercase().contains(banned), "$name description leaks craft: \"$banned\"")
            }
            for (mechanical in listOf("GRADED", "ask_user_question")) {
                assertTrue(d.contains(mechanical), "$name description lost mechanics: \"$mechanical\"")
            }
        }
    }

    @Test
    fun theLetterMappingSentenceIsDescribedForQuizProbeAndAsk() {
        val quiz = teachQuizToolFor(planCtx("chat_x", FakeChatStore()))
        val sentence = "When single-select options are lettered, the result’s `optionOrder` maps each displayed letter to " +
            "its one-based position in your original `options` array, and each selected answer includes its displayed `letter`."
        for ((name, tool) in listOf(
            "teach quiz" to quiz,
            "probe quiz" to probeQuizTool,
            "ask" to askUserQuestionTool,
        )) {
            assertEquals(1, tool.description.split(sentence).size - 1, name)
        }
    }

    @Test
    fun blockingQuestionToolsNeverTellTheModelToWaitOrEndItsTurn() {
        val store = FakeChatStore()
        val legacy = Regex("pause until|wait for the answer|end your turn|one question per turn", RegexOption.IGNORE_CASE)
        val tools = listOf(
            askUserQuestionTool,
            teachQuizToolFor(planCtx("chat_x", store)),
            probeQuizTool,
            teachExplainToolFor(planCtx("chat_x", store)),
            probeExplainTool,
        )
        for (tool in tools) {
            assertFalse(legacy.containsMatchIn(tool.description), "${tool.name} description tells the model to wait")
            assertFalse(
                legacy.containsMatchIn(tool.parameters.toString()),
                "${tool.name} parameters tell the model to wait",
            )
        }
    }

    @Test
    fun theTeachQuizDeclaresTypeAndNodeIdTheProbeQuizDeclaresNeither() {
        val store = FakeChatStore()
        val teachQuiz = teachQuizToolFor(planCtx("chat_x", store))
        assertTrue(teachQuiz.description.contains("`type`"), "teach quiz points at the role field")
        assertTrue(teachQuiz.description.contains("`nodeId`"), "teach quiz points at the plan-map validation")
        assertFalse(probeQuizTool.description.contains("`type`"), "the probe quiz has no roles")
        assertFalse(probeQuizTool.description.contains("`nodeId`"), "the probe quiz has no plan map")
    }

    @Test
    fun theExplainToolsKeepTheCommitmentRuleAndDropTheSofterDoctrine() {
        val store = FakeChatStore()
        for ((name, tool) in listOf(
            "teach explain" to teachExplainToolFor(planCtx("chat_x", store)),
            "probe explain" to probeExplainTool,
        )) {
            assertTrue(tool.description.contains("COMMITTED"), "$name keeps the commitment rule")
            assertFalse(
                tool.description.contains("near-miss"),
                "$name drops the doctrine (now in the shared prompt)",
            )
        }
    }

    // SKIPPED (no common resource IO): "the craft now lives in the shared
    // prompt chunk" — the reference reads
    // src/agent/prompts/shared/20-question-tools.md from disk. The Kotlin
    // prompt is the bundled resource prompts/shared/20-question-tools.md;
    // PromptComposerTest owns bundled-prompt composition.
}
