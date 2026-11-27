package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.tools.SearchProvider
import ai.learnharness.core.agent.tools.loadLearnerImage
import ai.learnharness.core.contracts.DemoResult
import ai.learnharness.core.contracts.JobDelivery
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.JobRef
import ai.learnharness.core.contracts.JobUsage
import ai.learnharness.core.contracts.PdfResult
import ai.learnharness.core.contracts.PdfToolInput
import ai.learnharness.core.contracts.ResearchResult
import ai.learnharness.core.contracts.ResearchSource
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.contracts.UsageStepLike
import ai.learnharness.core.contracts.VisualResult
import ai.learnharness.core.contracts.accumulateJobUsage
import ai.learnharness.core.contracts.buildSubagentSteer
import ai.learnharness.core.contracts.isBuiltinJobKind
import ai.learnharness.core.contracts.isSubagentFailure
import ai.learnharness.core.contracts.isWebSourceUrl
import ai.learnharness.core.contracts.piUsageToStep
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.JobPatch
import ai.learnharness.core.ports.JobStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.settings.ModelRole
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.ModelsNotConfigured
import ai.learnharness.core.settings.ProviderKeyMissing
import ai.learnharness.core.settings.ROLE_SLOT
import ai.learnharness.core.settings.modelsNotConfigured
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The background job runner (contracts/Jobs.kt "THE ASYNC PROTOCOL" §2–3),
 * created via [createJobRunner] with the storage ports and the WAKE SEAM (the
 * platform's steer delivery); this module never imports an adapter.
 * Port of src/agent/subagents/runner.ts.
 *
 *   runJob(jobId) — runs the kind's sub-agent loop in the background (the job
 *     tools' execute fires this via the spawn seam, fire-and-forget), updating
 *     the job's activity line on every iteration. On completion the runner
 *     builds the STEER MESSAGE (buildSubagentSteer) and hands it to `deliver`
 *     without waiting. The worker's final outcome and pending delivery are
 *     saved together; the session owns delivery from then on.
 *
 *   On failure the result is the failure shape (empty html/svg + "FAILED: …"
 *     notes; research: failure brief) — and it STILL steers, because the
 *     teacher must learn the outcome. Failed delivery starts stay quietly
 *     pending and never rewrite the worker's computation outcome.
 *
 * PARALLEL PORT CONTRACT (not yet present in this package — reconciled when
 * those modules land; the imports are intentionally same-package):
 *
 *   researcher.ts   → suspend runResearcherAgent(prompt: String,
 *                       opts: ResearcherRunOptions): String
 *                     ResearcherRunOptions(engine, search, pdfDir, abortSignal,
 *                       onUsage: (PiUsage) -> Unit,
 *                       onToolStart: (String, JsonElement?) -> Unit, chatId)
 *
 *   demo-builder.ts → suspend runDemoBuilder(input: DemoBuilderInput,
 *                       opts: DemoBuilderOptions): DemoResult
 *                     DemoBuilderInput(title, brief)
 *                     DemoBuilderOptions(engine, headless, maxSteps, onActivity,
 *                       abortSignal, onUsage, chatId)
 *
 *   visual-maker.ts → suspend runVisualMaker(input: VisualMakerInput,
 *                       opts: VisualMakerOptions): VisualResult
 *                     VisualMakerInput(brief, image: LoadedLearnerImage?)
 *                     VisualMakerOptions(engine, headless, maxIterations,
 *                       onActivity, abortSignal, onUsage, chatId)
 *
 *   pdf-reader.ts   → suspend runPdfReaderAgent(input: PdfToolInput,
 *                       opts: PdfReaderOptions): PdfResult
 *                     PdfReaderOptions(engine, abortSignal, onUsage, onActivity,
 *                       headless, maxIterations, chatId)
 */

/**
 * Test seam: the spawn wiring has no injection point at the tool layer, so
 * tests swap in a scripted pi engine here to keep job tests off the network.
 * Null in production. (The jobs spawn through the module-level KIND runners,
 * which read these at call time.)
 */
object researchModelOverride {
    var current: PiEngine? = null
}

object demoModelOverride {
    var current: PiEngine? = null
}

object visualModelOverride {
    var current: PiEngine? = null
}

object pdfModelOverride {
    var current: PiEngine? = null
}

data class JobRunnerDeps(
    val chatStore: ChatStore,
    val jobStore: JobStore,
    /**
     * Hand a finished job's steer to the session delivery registry. The
     * suspending call tracks durable marker acceptance, but the worker never
     * waits on it. Its persisted pending obligation survives process restart.
     */
    val deliver: suspend (SteerMessage) -> Unit,
    /**
     * Settings-resolved engine per role (model slots wave): the
     * role-override → slot chain, read FRESH per job. Test overrides (above)
     * still win. BYOK: the chain may end EMPTY → null; runJob then refuses the
     * spawn honestly instead of guessing a model.
     */
    val engineFor: ((ModelRole) -> PiEngine?)? = null,
    /**
     * The search seam: resolves the LIVE provider fresh per job; null =
     * honestly unavailable (the researcher's web_search reports it as
     * recoverable text). Absent seam (tests) reads the same; research dispatch
     * and web_fetch do not require search credentials.
     */
    val searchProvider: (() -> SearchProvider?)? = null,
    /**
     * Key-presence gate: given the resolved engine's provider + the kind's slot
     * tier, return the refusal envelope when the provider's key is missing
     * (null = run). Injected because the agent layer may not read the key
     * store; absent in tests that inject engines directly (test engines never
     * owe a key).
     */
    val providerKeyMissing: ((provider: String, tier: ModelSlotName) -> ProviderKeyMissing?)? = null,
    /**
     * The reference's `void deliver(...)` fire-and-forget seam. A caller-owned
     * scope keeps delivery independent of worker liveness; the composition
     * root may inject its application scope.
     */
    val deliveryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
)

interface JobRunner {
    /**
     * Run one job's sub-agent loop to completion (background; never throws).
     * The tool input rides along from dispatch (the spawn fires mid-stream,
     * before the tool part is persisted). Recovery reads saved job input, with
     * transcript fallback for legacy jobs. Delivery is not awaited.
     */
    suspend fun runJob(jobId: String, input: JsonElement? = null)

    /**
     * The exact `JobToolContext.spawn: (JobRecord, JsonElement) -> Unit` seam:
     * fire-and-forget launch of [runJob].
     *
     * The VEHICLE is platform-owned ([JobDispatch]): when the composition root
     * installs a durable scheduler (Android WorkManager) every dispatch is
     * handed to it; otherwise this stays the reference's in-process coroutine.
     * The runner itself — the loop, the record writes, the steer — is shared.
     */
    fun spawn(scope: CoroutineScope): (JobRecord, JsonElement) -> Unit =
        { job, input ->
            val scheduler = JobDispatch.schedule
            if (scheduler != null) scheduler(job.id) else scope.launch { runJob(job.id, input) }
        }
}

/**
 * One job loop's injected machinery: the kill switch (real abort, 2026-09
 * semantics) and the usage tap (money channel — every model call folds into
 * JobRecord.usage as it completes).
 */
data class LoopContext(
    /**
     * Fires when fireJobAbort kills the run; the signal rides into every model
     * call so the spend stops mid-call, not at the next loop check.
     */
    val abortSignal: AbortSignal,
    /** The job's chat (debug: raw provider-event recording, and capture source). */
    val chatId: String?,
    /** Fold one model call's usage into the job record (progress write). */
    val onUsage: (UsageStepLike) -> Unit,
)

/** The kind→role table: which ModelRole's engine each sub-agent kind runs. */
private val KIND_ROLE: Map<String, ModelRole> = mapOf(
    "research" to ModelRole.RESEARCHER,
    "demo" to ModelRole.DEMO_BUILDER,
    "visual" to ModelRole.VISUAL_MAKER,
    "pdf" to ModelRole.PDF_READER,
)

private val MARKDOWN_LINK = Regex("""\[([^\]]+)\]\((https?://[^)\s]+)\)""")
private val PDF_FAILURE_PREFIX = Regex("^PDF failed:", RegexOption.IGNORE_CASE)
private val PDF_FAILURE_STRIP = Regex("^PDF failed:\\s*", RegexOption.IGNORE_CASE)

fun createJobRunner(deps: JobRunnerDeps): JobRunner {
    val chatStore = deps.chatStore
    val jobStore = deps.jobStore

    /**
     * Running usage totals per live job (the loop's onUsage folds here, then
     * writes through the job store so the poll sees progress).
     *
     * PORT NOTE: concurrent jobs may fold on different dispatcher threads; a
     * StateFlow keeps the map update atomic without a JVM-only lock.
     */
    val usageTotals = MutableStateFlow<Map<String, JobUsage>>(emptyMap())

    fun makeLoopContext(jobId: String, engine: PiEngine): LoopContext {
        val chatId = jobStore.getJob(jobId)?.chatId
        // Provider-qualified stamp: the engine's actual model — the only thing
        // that ran (BYOK: no config-pin fallback stamps exist).
        val model = "${engine.model.provider}:${engine.model.id}"
        // Real-kill wiring (2026-09 abort semantics): the controller is what
        // the abort endpoint fires; the signal rides into every model call.
        val controller = AbortController()
        registerJobAbort(jobId, controller)
        return LoopContext(
            abortSignal = controller.signal,
            chatId = chatId,
            onUsage = { step ->
                val next = accumulateJobUsage(usageTotals.value[jobId], model, step)
                usageTotals.update { it + (jobId to next) }
                jobStore.updateJob(jobId, JobPatch(usage = next)) // merge patch — status untouched
            },
        )
    }

    /**
     * True while the job may still write terminal state (result, error, steer).
     * False once fireJobAbort has flipped it to error ("Aborted by learner") —
     * the runner then unwinds silently; the abort path owns the record and the
     * abort steer.
     */
    fun stillRunning(jobId: String): Boolean = jobStore.getJob(jobId)?.status == "running"

    /**
     * The engine one job runs on: test override first (the old seam), then the
     * injected settings-resolved engineFor. null = the BYOK chain came up empty
     * — runJob refuses below, honestly.
     */
    fun pickEngine(kind: String): PiEngine? {
        val role = KIND_ROLE[kind] ?: return null
        val testOverride: Map<ModelRole, PiEngine?> = mapOf(
            ModelRole.RESEARCHER to researchModelOverride.current,
            ModelRole.DEMO_BUILDER to demoModelOverride.current,
            ModelRole.VISUAL_MAKER to visualModelOverride.current,
            ModelRole.PDF_READER to pdfModelOverride.current,
        )
        return testOverride[role] ?: deps.engineFor?.invoke(role)
    }

    /**
     * Dispatch input wins, then the job's saved arguments. Legacy jobs without
     * saved input fall back to the durable transcript, which may lack a call if
     * the dispatching turn died before settlement.
     */
    fun resolveInput(job: JobRecord, input: JsonElement?): JsonElement? {
        if (input != null) return input
        job.input?.let { return it }
        val chat = chatStore.getChat(job.chatId) ?: return null
        // Wave D: the record is native history — the scan reads the native
        // assistant blocks directly (a toolCall's arguments are the input).
        for (message in chat.messages) {
            if (message.role != "assistant") continue
            val assistant = message as? LhAssistantMessage ?: continue
            for (block in assistant.content) {
                if (block !is LhToolCallBlock || block.id != job.toolCallId) continue
                return block.arguments
            }
        }
        return null
    }

    /**
     * Save the computation outcome and session delivery obligation together.
     * Worker liveness ends after cleanup, not after a lesson consumes the
     * result.
     */
    suspend fun finishJob(jobId: String, result: JsonElement) {
        val job = jobStore.getJob(jobId) ?: return
        // Aborted mid-run (the abort path flips the record before the loop
        // unwinds): no result write, no steer — the abort path owns the record
        // and queues the abort steer itself.
        if (job.status != "running") return
        val failed = isSubagentFailure(job.kind, result)
        jobStore.updateJob(
            jobId,
            JobPatch(
                result = result,
                status = if (failed) "error" else "done",
                activity = if (failed) "failed" else "finished",
                delivery = JobDelivery(kind = "result", status = "pending"),
            ),
        )
        // The saved result now belongs to the session. Do not keep the worker,
        // abort registration, or temporary resources alive behind a question.
        val steer = buildSubagentSteer(JobRef(id = job.id, kind = job.kind, toolCallId = job.toolCallId), result)
        deps.deliveryScope.launch {
            try {
                deps.deliver(steer)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                println("[job $jobId] pending delivery: ${error.message}")
            }
        }
    }

    /** Chat-record + input resolution shared by all four runners. */
    fun jobContext(jobId: String): Pair<JobRecord, String>? {
        val job = jobStore.getJob(jobId) ?: return null
        if (job.status != "running") return null
        chatStore.getChat(job.chatId) ?: run {
            jobStore.updateJob(
                jobId,
                JobPatch(status = "error", error = "Chat not found: ${job.chatId}", activity = "failed"),
            )
            return null
        }
        return job to job.chatId
    }

    // ─── research ───────────────────────────────────────────────────────────

    suspend fun runResearchJob(
        jobId: String,
        model: PiEngine,
        passedInput: JsonElement?,
        loop: LoopContext,
    ) {
        val (job, _) = jobContext(jobId) ?: return
        val input = passedInput ?: resolveInput(job, passedInput)
        val questionText = stringField(input, "question")
        if (questionText == null || questionText.trim().isEmpty()) {
            jobStore.updateJob(jobId, JobPatch(error = "research question unavailable"))
            finishJob(jobId, researchFailure("the research question is unavailable."))
            return
        }
        val question = questionText
        val contextText = stringField(input, "context")?.takeIf { it.trim().isNotEmpty() }
        val prompt = listOfNotNull(
            "Research question: $question",
            contextText?.let { "Context (what this is needed for): $it" },
            "Produce your final brief in the required format.",
        ).joinToString("\n\n")

        val fetchedUrls = mutableListOf<String>()
        // Per-job PDF dir (researcher PDF wave): web_fetch_pdf downloads land
        // here; every pdf tool is scoped to it; it dies with the job (never
        // enters the record). RECONCILE: the Kotlin PDF tools keep a
        // memory-scoped registry (PdfRead.kt) instead of a real mkdtemp dir.
        val pdfDir = "/tmp/lh-research-${randomUuid()}"

        try {
            jobStore.updateJob(jobId, JobPatch(activity = "researching"))
            val brief = runResearcherAgent(
                prompt,
                ResearcherRunOptions(
                    engine = model,
                    search = deps.searchProvider ?: { null },
                    pdfDir = pdfDir,
                    cancelled = { loop.abortSignal.aborted },
                    chatId = loop.chatId,
                    // Money channel: each agent step is one model call — fold
                    // its usage into the record as it completes.
                    onUsage = { usage -> loop.onUsage(piUsageToStep(usage)) },
                    onToolStart = { toolName, args ->
                        val url = stringField(args, "url")
                        if (url != null && (toolName == "web_fetch" || toolName == "web_fetch_pdf")) {
                            fetchedUrls.add(url)
                        }
                        jobStore.updateJob(jobId, JobPatch(activity = activityLine(toolName, args)))
                    },
                ),
            )
            if (brief.trim().isEmpty()) throw IllegalStateException("the researcher produced no text")
            val research = ResearchResult(
                brief = brief.trim(),
                sources = parseSources(brief.trim(), fetchedUrls),
            )
            finishJob(jobId, CoreJson.json.encodeToJsonElement(ResearchResult.serializer(), research))
        } catch (error: Exception) {
            if (error is CancellationException && !loop.abortSignal.aborted) throw error
            // Real-kill abort: the abort path flipped the record and queued the
            // abort steer — unwind silently, keep the usage folded so far
            // (flushed by runJob's finally).
            if (loop.abortSignal.aborted) return
            val reason = error.message ?: error.toString()
            if (stillRunning(jobId)) jobStore.updateJob(jobId, JobPatch(error = reason))
            finishJob(jobId, researchFailure(reason))
        } finally {
            // Reference: fs.rm(pdfDir, recursive). RECONCILE: the Kotlin pdf
            // tools are memory-scoped, so there is no directory to remove.
        }
    }

    // ─── demo + visual ──────────────────────────────────────────────────────

    suspend fun runDemoJob(
        jobId: String,
        model: PiEngine,
        passedInput: JsonElement?,
        loop: LoopContext,
    ) {
        val (job, _) = jobContext(jobId) ?: return
        val input = passedInput ?: resolveInput(job, passedInput)
        val rawTitle = stringField(input, "title")
        val title = if (rawTitle != null && rawTitle.trim().isNotEmpty()) rawTitle else "Interactive demo"
        val brief = stringField(input, "brief") ?: ""

        try {
            jobStore.updateJob(jobId, JobPatch(activity = "building demo"))
            val result = runDemoBuilder(
                DemoBuilderInput(title = title, brief = brief),
                DemoBuilderOptions(
                    engine = model,
                    cancelled = { loop.abortSignal.aborted },
                    chatId = loop.chatId,
                    onUsage = { usage -> loop.onUsage(piUsageToStep(usage)) },
                    onActivity = { line -> jobStore.updateJob(jobId, JobPatch(activity = line)) },
                ),
            )
            if (isDemoFailure(result) && stillRunning(jobId)) {
                jobStore.updateJob(jobId, JobPatch(error = result.notes ?: "demo build failed"))
            }
            finishJob(jobId, CoreJson.json.encodeToJsonElement(DemoResult.serializer(), result))
        } catch (error: Exception) {
            if (error is CancellationException && !loop.abortSignal.aborted) throw error
            if (loop.abortSignal.aborted) return
            val reason = error.message ?: error.toString()
            if (stillRunning(jobId)) jobStore.updateJob(jobId, JobPatch(error = reason))
            finishJob(jobId, demoFailure(title, reason))
        }
    }

    suspend fun runVisualJob(
        jobId: String,
        model: PiEngine,
        passedInput: JsonElement?,
        loop: LoopContext,
    ) {
        val (job, _) = jobContext(jobId) ?: return
        val input = passedInput ?: resolveInput(job, passedInput)
        val brief = stringField(input, "brief") ?: ""
        val imagePath = stringField(input, "image")

        try {
            // Annotation (issue #363): the learner image is read once, here,
            // and rides into the maker bounded for storage.
            var image: ai.learnharness.core.agent.tools.LoadedLearnerImage? = null
            if (imagePath != null) {
                jobStore.updateJob(jobId, JobPatch(activity = "loading image"))
                image = loadLearnerImage(imagePath) { loop.abortSignal.aborted }
            }
            jobStore.updateJob(
                jobId,
                JobPatch(activity = if (image != null) "annotating image" else "drawing figure"),
            )
            val result = runVisualMaker(
                VisualMakerInput(brief = brief, image = image),
                VisualMakerOptions(
                    engine = model,
                    cancelled = { loop.abortSignal.aborted },
                    chatId = loop.chatId,
                    onUsage = { usage -> loop.onUsage(piUsageToStep(usage)) },
                    onActivity = { line -> jobStore.updateJob(jobId, JobPatch(activity = line)) },
                ),
            )
            val loaded = image
            if (loaded != null && result.svg.isNotEmpty() && stillRunning(jobId)) {
                chatStore.saveImageSnapshot(job.chatId, loaded.snapshotId, loaded.toImageSnapshot())
            }
            if (isVisualFailure(result) && stillRunning(jobId)) {
                jobStore.updateJob(jobId, JobPatch(error = result.notes ?: "visual build failed"))
            }
            finishJob(jobId, CoreJson.json.encodeToJsonElement(VisualResult.serializer(), result))
        } catch (error: Exception) {
            if (error is CancellationException && !loop.abortSignal.aborted) throw error
            if (loop.abortSignal.aborted) return
            val reason = error.message ?: error.toString()
            if (stillRunning(jobId)) jobStore.updateJob(jobId, JobPatch(error = reason))
            finishJob(jobId, visualFailure(reason))
        }
    }

    // ─── pdf reading (sources v0) ────────────────────────────────────────────

    suspend fun runPdfJob(
        jobId: String,
        model: PiEngine,
        passedInput: JsonElement?,
        loop: LoopContext,
    ) {
        val (job, _) = jobContext(jobId) ?: return
        val input = passedInput ?: resolveInput(job, passedInput)
        val path = stringField(input, "path")?.trim()?.takeIf { it.isNotEmpty() } ?: ""
        val question = stringField(input, "question") ?: ""

        try {
            jobStore.updateJob(jobId, JobPatch(activity = "reading pdf"))
            val result = runPdfReaderAgent(
                PdfToolInput(path = path, question = question),
                PdfReaderOptions(
                    engine = model,
                    cancelled = { loop.abortSignal.aborted },
                    chatId = loop.chatId,
                    onUsage = { usage -> loop.onUsage(piUsageToStep(usage)) },
                    onActivity = { line -> jobStore.updateJob(jobId, JobPatch(activity = line)) },
                ),
            )
            if (isPdfFailure(result) && stillRunning(jobId)) {
                jobStore.updateJob(jobId, JobPatch(error = PDF_FAILURE_STRIP.replaceFirst(result.brief, "")))
            }
            finishJob(jobId, CoreJson.json.encodeToJsonElement(PdfResult.serializer(), result))
        } catch (error: Exception) {
            if (error is CancellationException && !loop.abortSignal.aborted) throw error
            if (loop.abortSignal.aborted) return
            val reason = error.message ?: error.toString()
            if (stillRunning(jobId)) jobStore.updateJob(jobId, JobPatch(error = reason))
            finishJob(jobId, pdfFailure(path, question, reason))
        }
    }

    // ─── the dispatch table ─────────────────────────────────────────────────

    /** The kind→runner map: one sub-agent loop per kind. Each kind's runner
     *  narrows the union input itself (dispatch-time inputs are kind-correct by
     *  construction; transcript fallbacks are read structurally). */
    val kindRunners: Map<String, suspend (String, PiEngine, JsonElement?, LoopContext) -> Unit> = mapOf(
        "research" to { jobId, engine, input, loop -> runResearchJob(jobId, engine, input, loop) },
        "demo" to { jobId, engine, input, loop -> runDemoJob(jobId, engine, input, loop) },
        "visual" to { jobId, engine, input, loop -> runVisualJob(jobId, engine, input, loop) },
        "pdf" to { jobId, engine, input, loop -> runPdfJob(jobId, engine, input, loop) },
    )

    return object : JobRunner {
        override suspend fun runJob(jobId: String, input: JsonElement?) {
            val job = jobStore.getJob(jobId)
            if (job == null) {
                println("[job $jobId] not found — nothing to run")
                return
            }
            // Plugin tasks never enter the core runner.
            if (job.status != "running" || !isBuiltinJobKind(job.kind)) return
            val run = kindRunners[job.kind]
            if (run == null) {
                println("[job $jobId] unknown kind: ${job.kind}")
                jobStore.updateJob(
                    jobId,
                    JobPatch(status = "error", error = "unknown kind ${job.kind}", activity = "failed"),
                )
                return
            }
            val engine = pickEngine(job.kind)

            // The per-need refusal guards (BYOK / provider-key): no engine for
            // the kind's tier, or the resolved engine's provider key gone — both
            // refuse through the SAME convention as every other failed job:
            // record the honest error (no status flip: finishJob owns the
            // terminal flip after delivery), then steer the kind's failure shape
            // so the wake pipeline resumes the lesson and the teacher reads the
            // refusal instead of waiting forever on a job it already dispatched.
            val refuse: suspend (String) -> Unit = { reason ->
                if (stillRunning(jobId)) jobStore.updateJob(jobId, JobPatch(error = reason))
                val resolved = resolveInput(job, input)
                val failure = when (job.kind) {
                    "research" -> researchFailure(reason)
                    "demo" -> {
                        val rawTitle = stringField(resolved, "title")
                        val title = if (rawTitle != null && rawTitle.trim().isNotEmpty()) {
                            rawTitle
                        } else {
                            "Interactive demo"
                        }
                        demoFailure(title, reason)
                    }

                    "visual" -> visualFailure(reason)
                    else -> pdfFailure(
                        path = stringField(resolved, "path") ?: "",
                        question = stringField(resolved, "question") ?: "",
                        reason = reason,
                    )
                }
                finishJob(jobId, failure)
            }
            if (engine == null) {
                val tier = ROLE_SLOT[KIND_ROLE[job.kind]!!]!!
                val envelope = modelsNotConfigured(listOf(tier))
                println(
                    "[job $jobId] refused — " +
                        CoreJson.json.encodeToJsonElement(ModelsNotConfigured.serializer(), envelope),
                )
                refuse("${envelope.error} (missing: ${tier.name.lowercase()})")
                return
            }
            // Key presence: the engine exists, but its provider's key may be
            // gone — refuse the spawn BEFORE the loop, same convention (the
            // injected check reads the key store; absent in engine-injecting
            // tests).
            val keyRefusal = deps.providerKeyMissing?.invoke(
                engine.model.provider,
                ROLE_SLOT[KIND_ROLE[job.kind]!!]!!,
            )
            if (keyRefusal != null) {
                println(
                    "[job $jobId] refused — " +
                        CoreJson.json.encodeToJsonElement(ProviderKeyMissing.serializer(), keyRefusal),
                )
                refuse(keyRefusal.error)
                return
            }
            try {
                run(jobId, engine, input, makeLoopContext(jobId, engine))
            } finally {
                unregisterJobAbort(jobId)
                // The last usage write may have been mid-flight when the loop
                // died; persist what was folded (the abort path patches only
                // status, so this never resurrects an aborted job — merge patch).
                usageTotals.value[jobId]?.let { jobStore.updateJob(jobId, JobPatch(usage = it)) }
                usageTotals.update { it - jobId }
            }
        }
    }
}

// ─── module-level pure helpers ──────────────────────────────────────────────

/** The reference's `typeof x === "string"` field read (numbers/objects are not strings). */
private fun stringField(element: JsonElement?, name: String): String? {
    val obj = element as? JsonObject ?: return null
    val value = obj[name] as? JsonPrimitive ?: return null
    return if (value.isString) value.contentOrNull else null
}

private fun researchFailure(reason: String): JsonElement = buildJsonObject {
    put("brief", "Research failed: $reason")
    putJsonArray("sources") { }
}

/** Failure shape (W6 brief): html === "" with "FAILED: …" notes. */
private fun demoFailure(title: String, reason: String): JsonElement = buildJsonObject {
    put("title", title)
    put("html", "")
    put("tested", true)
    put("notes", "FAILED: $reason")
}

private fun visualFailure(reason: String): JsonElement = buildJsonObject {
    put("svg", "")
    put("notes", "FAILED: $reason")
}

/** The pdf-reader's failure brief (mirrors the research failure shape). */
private fun pdfFailure(path: String, question: String, reason: String): JsonElement = buildJsonObject {
    put("path", path)
    put("question", question)
    put("brief", "PDF failed: $reason")
    putJsonArray("pagesRead") { }
    putJsonArray("pagesConsulted") { }
}

/** Failure shape (W6 brief): html === "" with "FAILED: …" notes. */
private fun isDemoFailure(result: DemoResult): Boolean = result.html.isEmpty()

private fun isVisualFailure(result: VisualResult): Boolean = result.svg.isEmpty()

/** The pdf-reader's failure brief (mirrors the research failure shape). */
private fun isPdfFailure(result: PdfResult): Boolean = PDF_FAILURE_PREFIX.containsMatchIn(result.brief)

/** The activity line shown in the UI: `web_search: "query"` / `web_fetch: host`. */
private fun activityLine(toolName: String, input: JsonElement?): String {
    if (toolName == "web_search") return "web_search: \"${stringField(input, "query") ?: ""}\""
    if (toolName == "web_fetch") return "web_fetch: ${hostOf(stringField(input, "url"))}"
    return toolName
}

private fun hostOf(url: String?): String {
    if (url.isNullOrEmpty()) return "(no url)"
    val parsed = ai.learnharness.core.agent.tools.parseWebUrl(url) ?: return url.take(40)
    return parsed.hostname
}

/**
 * Sources for the result: markdown links cited in the brief, else fetched URLs.
 * Fetched URLs are recorded before the fetch tool validates their scheme; only
 * http(s) sources may become links, including in previously saved jobs.
 */
fun parseSources(brief: String, fetchedUrls: List<String>): List<ResearchSource> {
    val sources = mutableListOf<ResearchSource>()
    val seen = mutableSetOf<String>()
    for (match in MARKDOWN_LINK.findAll(brief)) {
        val title = match.groupValues[1].trim()
        val url = match.groupValues[2]
        if (title.isEmpty() || url in seen) continue
        seen.add(url)
        sources.add(ResearchSource(title = title, url = url))
    }
    if (sources.isEmpty()) {
        for (url in fetchedUrls) {
            if (url in seen || !isWebSourceUrl(url)) continue
            seen.add(url)
            sources.add(ResearchSource(title = hostOf(url), url = url))
        }
    }
    return sources.take(10)
}
