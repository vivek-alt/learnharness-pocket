package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.pending.EnabledTools
import ai.learnharness.core.pending.filterEnabledTools
import ai.learnharness.core.question.ExplainInputBase
import ai.learnharness.core.question.QuizInputBase
import ai.learnharness.core.question.QuizOption
import ai.learnharness.core.question.askOptionProblems
import ai.learnharness.core.question.explainInputProblems
import ai.learnharness.core.question.parseOptionsIfString
import ai.learnharness.core.question.quizInputProblems
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The agent-split tool composition. Port of src/agent/tools.ts.
 *
 * The PROBER and the TEACHER are different agents with different tool sets.
 * The question tools share a NAME but are genuinely DIFFERENT tools — the
 * prober's quiz has NO nodeId field, the teacher's carries the validated
 * position field. Question tools are CLIENT-ANSWERED: their execute validates
 * the authoring refinements, then returns the "question posed" placeholder
 * (terminate: true). probe_done/planTools/jobTools are SERVER-SIDE.
 */

// ─── question-tool argument prep ────────────────────────────────────────────

/** GLM wobble guard: models sometimes emit `options` as a JSON-encoded string
 * instead of an array; parse it before use. Unparseable passes through. */
fun prepareQuestionArguments(args: JsonElement?): JsonElement? {
    val obj = args as? JsonObject ?: return args
    val options = obj["options"] ?: return obj
    if (options is JsonPrimitive && options.isString) {
        val parsed = parseOptionsIfString(options)
        if (parsed !== options) {
            return JsonObject(obj.toMutableMap().apply { this["options"] = parsed ?: options })
        }
    }
    return obj
}

private fun optionsOf(input: JsonElement?): List<QuizOption> =
    input.arr("options").orEmpty().map { option ->
        QuizOption(
            label = option.str("label") ?: "",
            value = option.str("value"),
            description = option.str("description"),
        )
    }

private fun quizAuthoring(input: JsonElement?): QuizInputBase = QuizInputBase(
    question = input.str("question") ?: "",
    options = optionsOf(input),
    multiSelect = input.bool("multiSelect"),
    explanation = input.str("explanation") ?: "",
    correctAnswer = input.nested("correctAnswer") ?: JsonNull,
    details = input.str("details"),
)

private fun explainAuthoring(input: JsonElement?): ExplainInputBase = ExplainInputBase(
    question = input.str("question") ?: "",
    correctAnswer = input.str("correctAnswer") ?: "",
    details = input.str("details"),
)

const val ASK_USER_QUESTION_TOOL = "ask_user_question"

/** The tool-description sentence explaining the lettered result (`optionOrder`
 *  + per-answer `letter`); shared by every question tool. */
private const val optionLetterDescription =
    "When single-select options are lettered, the result’s `optionOrder` maps each displayed letter to its " +
        "one-based position in your original `options` array, and each selected answer includes its displayed `letter`."

/** The learner-asks question tool (ungraded). */
val askUserQuestionTool: AgentTool<*> = AgentTool<Any?>(
    name = ASK_USER_QUESTION_TOOL,
    label = ASK_USER_QUESTION_TOOL,
    description = "Ask the learner a single question. NOT graded — there is no correct answer. " +
        "Use when requirements are ambiguous, preferences are needed, a decision would materially affect the lesson, " +
        "or you need an open-ended response. $optionLetterDescription",
    executionMode = "sequential",
    prepareArguments = { args -> prepareQuestionArguments(args) },
    parameters = askInputSchema,
    execute = { _, input ->
        val problems = askOptionProblems(optionsOf(input))
        if (problems.isNotEmpty()) invalidInputResult(ASK_USER_QUESTION_TOOL, problems) else questionResult()
    },
)

// ─── question descriptions ──────────────────────────────────────────────────

/** The canonical example body (owner-approved 2026-10-12). The strings carry
 *  ONE backslash per LaTeX command (the reference's JS `\\sin`); the JSON
 *  serializer doubles them on the wire, which is exactly the escaping
 *  exemplar the model must type. */
val quizExampleBody: JsonElement = buildJsonObject {
    put("question", "A signal is \$y=\\sin(2x)\$ and \$\\frac{dx}{dt}=3\$. What is \$\\frac{dy}{dt}\$?")
    put("options", buildJsonArray {
        add(buildJsonObject { put("label", "\$6\\cos(2x)\$"); put("value", "a") })
        add(buildJsonObject { put("label", "\$2\\cos(2x)\$"); put("value", "b") })
        add(buildJsonObject { put("label", "\$3\\cos(2x)\$"); put("value", "c") })
    })
    put(
        "explanation",
        "The phase changes twice as fast as \$x\$; multiply by the sine's slope:\n\$\$\n\\frac{dy}{dt}=\\cos(2x)\\cdot2\\cdot3=6\\cos(2x)\n\$\$",
    )
    put("correctAnswer", "a")
}

private val prettyJson = kotlinx.serialization.json.Json {
    prettyPrint = true
    // The description example mirrors JSON.stringify(body, null, 2).
    prettyPrintIndent = "  "
    encodeDefaults = true
}

private fun quizDescription(name: String, nodeId: Boolean, types: Boolean): String {
    val base = "Ask the learner a GRADED question with a known correct answer, then instantly grade and give feedback. " +
        "Unlike ask_user_question (which collects preferences/decisions with no right answer), $name always has a " +
        "correct answer supplied by you, marks the learner's selection right/wrong, reveals the correct answer, and " +
        "can show an explanation. Options-only: single-select or multi-select, plus an automatic 'I don't know' " +
        "choice so the learner can signal a genuine gap instead of guessing. An always-present optional thinking " +
        "field lets the learner attach his reasoning to ANY answer; it reaches you only when non-empty. " +
        "No free-text answers — for non-graded questions use ask_user_question instead. " +
        "$optionLetterDescription " +
        (if (types) "Every call declares `type` — the question's role in the teaching cycle; the field's own description says when each kind fires. " else "") +
        (if (nodeId) "Set `nodeId` (required) to the plan node this question is about — validated at call time against the session's plan map. For off-map checks use ask_user_question. " else "")
    val example = if (nodeId) {
        buildJsonObject {
            put("type", "check")
            put("nodeId", "chain-rule")
            for ((k, v) in (quizExampleBody as JsonObject)) put(k, v)
        }
    } else quizExampleBody
    return base +
        "\nExample arguments — copy the escaping exactly: inside JSON strings a LaTeX backslash is \\\\ and a newline is \\n.\n```json\n" +
        prettyJson.encodeToString(JsonElement.serializer(), example) +
        "\n```" +
        (if (nodeId) " The example's nodeId is illustrative — copy an exact id from this session's plan_init." else "")
}

private fun explainDescription(name: String, nodeId: Boolean): String {
    return "Ask the learner to EXPLAIN something in his own words — a graded check with NO options: he types a free-text " +
        "answer. Unlike ask_user_question (no right answer), $name always has one. THE COMMITMENT RULE: " +
        "correctAnswer is the FULL correct answer in your own words, reasoning included, COMMITTED before he ever " +
        "sees the question. When his answer returns, grade it strictly against the commitment — never revise it " +
        "after seeing his words. He sees the committed answer on submit. " +
        (if (nodeId) "Set `nodeId` (required) to the plan node this question is about — validated at call time against the session's plan map. " else "")
}

// ─── question tools ─────────────────────────────────────────────────────────

/** The prober's multiple-choice quizzing tool — named `probe`, not `quiz`. */
val probeQuizTool: AgentTool<*> = AgentTool<Any?>(
    name = "probe",
    label = "probe",
    description = quizDescription("probe", nodeId = false, types = false),
    executionMode = "sequential",
    prepareArguments = { args -> prepareQuestionArguments(args) },
    parameters = probeQuizInputSchema,
    execute = { _, input ->
        val problems = quizInputProblems(quizAuthoring(input))
        if (problems.isNotEmpty()) invalidInputResult("probe", problems) else questionResult()
    },
)

/** The prober's free-recall variant — named `recall`, not `explain`. */
val probeExplainTool: AgentTool<*> = AgentTool<Any?>(
    name = "recall",
    label = "recall",
    description = explainDescription("recall", nodeId = false),
    executionMode = "sequential",
    prepareArguments = { args -> prepareQuestionArguments(args) },
    parameters = explainInputBase,
    execute = { _, input ->
        val problems = explainInputProblems(explainAuthoring(input))
        if (problems.isNotEmpty()) invalidInputResult("recall", problems) else questionResult()
    },
)

/** The teacher's quiz: authoring contract + the per-session plan-nodeId validation. */
fun teachQuizToolFor(ctx: PlanToolContext): AgentTool<*> = AgentTool<Any?>(
    name = "quiz",
    label = "quiz",
    description = quizDescription("quiz", nodeId = true, types = true),
    executionMode = "sequential",
    prepareArguments = { args -> prepareQuestionArguments(args) },
    parameters = quizInputObject,
    execute = { _, input ->
        val problems = quizInputProblems(quizAuthoring(input)).toMutableList()
        nodeIdProblem(ctx, input.str("nodeId") ?: "")?.let { problems.add(it) }
        if (problems.isNotEmpty()) invalidInputResult("quiz", problems) else questionResult()
    },
)

/** The teacher's free-recall variant (nodeId-validated). */
fun teachExplainToolFor(ctx: PlanToolContext): AgentTool<*> = AgentTool<Any?>(
    name = "explain",
    label = "explain",
    description = explainDescription("explain", nodeId = true),
    executionMode = "sequential",
    prepareArguments = { args -> prepareQuestionArguments(args) },
    parameters = explainInputObject,
    execute = { _, input ->
        val problems = explainInputProblems(explainAuthoring(input)).toMutableList()
        nodeIdProblem(ctx, input.str("nodeId") ?: "")?.let { problems.add(it) }
        if (problems.isNotEmpty()) invalidInputResult("explain", problems) else questionResult()
    },
)

/** The nodeId-against-live-tree check the teacher's quiz chains after the
 * shared authoring contract (the old superRefine, verbatim). */
fun nodeIdProblem(ctx: PlanToolContext, nodeId: String): String? {
    val record = ctx.chatStore.getChat(ctx.chatId)
    val known = record?.tree?.nodes?.map { it.id } ?: emptyList()
    if (nodeId !in known) {
        val hint = if (known.isNotEmpty()) {
            "Copy one of your plan_init slugs exactly (${known.take(5).joinToString(", ")}${if (known.size > 5) ", …" else ""})."
        } else {
            "No plan map exists yet — call plan_init before posing quizzes."
        }
        return "nodeId \"$nodeId\" matches no node in this session's plan map. $hint"
    }
    return null
}

// ─── quizzing mechanics ─────────────────────────────────────────────────────

/** `tools.explain === true` ⇒ free-recall checks (explain armed, quiz dropped). */
fun quizMechanics(enabled: EnabledTools?): String = if (enabled?.get("explain") == true) "free" else "choice"

/** Strip the mechanics keys so filterEnabledTools can never drop the quizzing tools. */
private fun withoutMechanics(enabled: EnabledTools?): EnabledTools? {
    if (enabled == null) return null
    return enabled.filterKeys { it != "explain" && it != "quiz" }
}

// ─── registries ─────────────────────────────────────────────────────────────

private fun jobContextOf(ctx: ProberToolContext): JobToolContext = object : JobToolContext {
    override val chatId: String = ctx.chatId
    override val jobStore = ctx.jobStore
    override val spawn = ctx.spawn
    override val searchAvailable = ctx.searchAvailable
}

private fun jobContextOf(ctx: TeacherToolContext): JobToolContext = object : JobToolContext {
    override val chatId: String = ctx.chatId
    override val jobStore = ctx.jobStore
    override val spawn = ctx.spawn
    override val searchAvailable = ctx.searchAvailable
}

/** The prober's tool set: probe/recall + ask + learner-fs + probe_done + job
 * dispatch + (gated) the graph-map reader. probe_done stays always-on. */
fun createProberTools(ctx: ProberToolContext, enabled: EnabledTools? = null): Map<String, AgentTool<*>> {
    val done = probeDoneTool(ctx)
    val jobs = jobTools(jobContextOf(ctx))
    val quizzing: Map<String, AgentTool<*>> =
        if (quizMechanics(enabled) == "free") mapOf("recall" to probeExplainTool)
        else mapOf("probe" to probeQuizTool)
    val graphTools = ctx.graphStore?.let { store ->
        proberGraphTools(object : GraphToolContext {
            override val chatStore = ctx.chatStore
            override val graphStore = store
        })
    } ?: emptyMap()

    val registry = LinkedHashMap<String, AgentTool<*>>()
    registry.putAll(quizzing)
    registry[ASK_USER_QUESTION_TOOL] = askUserQuestionTool
    registry["read"] = readTool
    registry["ls"] = lsTool
    registry["find"] = findTool
    registry["grep"] = grepTool
    jobs["research"]?.let { registry["research"] = it }
    jobs["pdf"]?.let { registry["pdf"] = it }
    registry.putAll(graphTools)
    registry.putAll(done)

    val filtered = healToolRecord(filterEnabledTools(registry, withoutMechanics(enabled)) + done)
    return filtered
}

/** The teacher's registry: teach questions (validated nodeId) + plan + job tools. */
fun createTeacherTools(ctx: TeacherToolContext, enabled: EnabledTools? = null): Map<String, AgentTool<*>> {
    val quizzing: Map<String, AgentTool<*>> =
        if (quizMechanics(enabled) == "free") mapOf("explain" to teachExplainToolFor(ctx))
        else mapOf("quiz" to teachQuizToolFor(ctx))
    val jobs = jobTools(jobContextOf(ctx))

    val registry = LinkedHashMap<String, AgentTool<*>>()
    registry.putAll(quizzing)
    registry[ASK_USER_QUESTION_TOOL] = askUserQuestionTool
    registry["read"] = readTool
    registry["ls"] = lsTool
    registry["find"] = findTool
    registry["grep"] = grepTool
    registry["show_image"] = createShowImageTool(object : ShowImageContext {
        override val chatId = ctx.chatId
        override val chatStore = ctx.chatStore
    })
    registry.putAll(planTools(ctx))
    registry.putAll(jobs)

    return healToolRecord(filterEnabledTools(registry, withoutMechanics(enabled)))
}

/** The bare teach question set (tests, bare agents): quiz + ask, no record. */
fun bareQuestionTools(): Map<String, AgentTool<*>> {
    val quiz = AgentTool<Any?>(
        name = "quiz",
        label = "quiz",
        description = "Ask the learner a graded question.",
        executionMode = "sequential",
        parameters = quizInputObject,
        execute = { _, input ->
            val problems = quizInputProblems(quizAuthoring(input))
            if (problems.isNotEmpty()) invalidInputResult("quiz", problems) else questionResult()
        },
    )
    return healToolRecord(
        mapOf(
            "quiz" to quiz,
            ASK_USER_QUESTION_TOOL to askUserQuestionTool,
        ),
    )
}
