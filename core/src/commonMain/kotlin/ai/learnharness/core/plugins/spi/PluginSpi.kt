package ai.learnharness.core.plugins.spi

import ai.learnharness.core.ports.PluginStateStore
import kotlinx.serialization.json.JsonElement

/**
 * THE NATIVE PLUGIN SPI (decision, this slice).
 *
 * The desktop reference loads trusted **JavaScript** plugin packages through a
 * Node backend plus a browser frontend (`docs/plugin-architecture.md`, API v1).
 * Android cannot host that runtime honestly: QuickJS + WASM + a DOM would buy
 * parity at a size, battery and Play-review cost the phone app cannot pay, and
 * the three capabilities that matter to a learner — flashcards, coding
 * questions, drawing answers — are cheap as native features.
 *
 * So the port keeps the host's *contract shape* and replaces the runtime:
 *
 *  - a plugin is a compiled Kotlin object, discovered at build time, never
 *    downloaded or evaluated at runtime;
 *  - the host still owns identity, enable state, admission and prompt
 *    contribution (the reference's "host owns package identity/compatibility,
 *    enable state, lifetimes" rule);
 *  - a capability is a typed contribution (`PluginProblemType`,
 *    `PluginQuestionType`, `PluginGuidance`), validated once at admission;
 *  - admission is PACKAGE-ATOMIC: a plugin with a bad manifest or a colliding
 *    id contributes nothing and reports why, exactly like the reference's
 *    "a bad package contributes nothing for that turn".
 *
 * What is deliberately absent from this SPI, and why:
 *  - **No filesystem or network handle.** A compiled plugin links whatever it
 *    wants; handing it a capability object would only pretend to sandbox it.
 *  - **No DOM/UI mount.** Renderers are Compose composables the plugin's own
 *    screen registers with the host (`PluginSurface`), not a generic mount API
 *    — there is no second widget toolkit to defend.
 *  - **No external packages.** Loading a `.jar` would be an arbitrary-code
 *    surface with none of the reference's provenance story.
 */

/** The API generation this SPI speaks. Bumped only for breaking changes. */
const val PLUGIN_API_VERSION = 1

/**
 * Package identity. [id] is a lowercase slug; the four core ids are reserved
 * so a third-party plugin can never shadow a built-in capability.
 */
data class PluginManifest(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val author: String = "LearnHarness",
    val apiVersion: Int = PLUGIN_API_VERSION,
)

/** Every capability a plugin can contribute, as data the host can validate. */
sealed interface PluginCapability {
    /** Identity of the contribution, unique across the whole host. */
    val id: String
}

/**
 * A practice problem type (the reference's `registerProblemType`).
 *
 * The lifecycle is the NATIVE one: the agent poses with the type's tool, the
 * learner answers in the practice dock, `conclude` closes it. A plugin adds
 * validation and observations, never a second grading system — so these hooks
 * return error strings and finite JSON, never a verdict.
 */
data class PluginProblemType(
    override val id: String,
    val label: String,
    val contractVersion: Int = 1,
    val toolName: String,
    val toolDescription: String,
    /** What the learner's editor should collect. */
    val submissionKind: SubmissionKind = SubmissionKind.TEXT,
    /** Side-effect-free checks on the posed input; empty means valid. */
    val validateProblem: (ProblemInput) -> List<String> = { emptyList() },
    /** Side-effect-free checks on the submission; empty means valid. */
    val validateSubmission: (ProblemSubmission) -> List<String> = { emptyList() },
    /** Observations handed to the model next to the submission; must be finite JSON. */
    val processSubmission: ((ProblemSubmission) -> JsonElement?)? = null,
) : PluginCapability

/** A teaching question type (the reference's `registerQuestionType`). */
data class PluginQuestionType(
    override val id: String,
    val label: String,
    val toolName: String,
    val toolDescription: String,
) : PluginCapability

/**
 * Prose the host appends to the composed prompt of one agent. This is the
 * cheapest honest contribution: a plugin can shape how the tutor works without
 * owning a tool, and the text is visible in the Prompts preview.
 */
data class PluginGuidance(
    val agent: GuidanceAgent,
    val text: String,
) : PluginCapability {
    override val id: String get() = "guidance:${agent.name.lowercase()}"
}

enum class GuidanceAgent { PROBER, TEACHER, PRACTICE }

/** How the learner answers a plugin problem. */
enum class SubmissionKind {
    /** Free text in the practice dock. */
    TEXT,

    /** One or more images (a drawing pad, a photo of work) plus optional text. */
    DRAWING,
}

/** What a plugin sees of a posed problem. */
data class ProblemInput(
    val chatId: String,
    val statement: String,
    val mode: String?,
    val modelSolution: String,
    val payload: JsonElement?,
)

/** What a plugin sees of one learner submission. */
data class ProblemSubmission(
    val chatId: String,
    val problemCallId: String,
    val contractVersion: Int,
    val input: ProblemInput,
    val text: String,
    val imageCount: Int,
)

/**
 * A compiled plugin. `capabilities()` runs ONCE at admission; anything it
 * throws makes the whole package contribute nothing (the atomicity rule).
 */
interface NativePlugin {
    val manifest: PluginManifest

    /**
     * False for a package the app declares (so its id stays reserved and the
     * learner can see it) but has not implemented yet. Declared-but-unavailable
     * packages contribute nothing and cannot be enabled.
     */
    val available: Boolean get() = true

    /**
     * True only for the packages the app itself ships. Reserved ids exist to
     * stop a third-party package shadowing a core capability — the core package
     * IS that capability, so it is allowed to claim its own id.
     */
    val coreOwned: Boolean get() = false

    fun capabilities(): List<PluginCapability>
}

/** One admitted plugin, with its contributions and any admission failure. */
data class PluginEntry(
    val manifest: PluginManifest,
    val capabilities: List<PluginCapability>,
    val enabled: Boolean,
    /** Non-null when the package was refused; it then contributes nothing. */
    val error: String? = null,
    /** False for a declared-but-not-implemented package. */
    val available: Boolean = true,
) {
    val problemTypes: List<PluginProblemType>
        get() = if (error != null) emptyList() else capabilities.filterIsInstance<PluginProblemType>()

    val questionTypes: List<PluginQuestionType>
        get() = if (error != null) emptyList() else capabilities.filterIsInstance<PluginQuestionType>()

    val guidance: List<PluginGuidance>
        get() = if (error != null) emptyList() else capabilities.filterIsInstance<PluginGuidance>()

    /** One line for the settings row: "1 problem type · prompt guidance". */
    fun contributionSummary(): String {
        if (error != null) return "refused: $error"
        if (!available) return "not implemented in this build"
        val parts = buildList {
            if (problemTypes.isNotEmpty()) add("${problemTypes.size} problem " + if (problemTypes.size == 1) "type" else "types")
            if (questionTypes.isNotEmpty()) add("${questionTypes.size} question " + if (questionTypes.size == 1) "type" else "types")
            if (guidance.isNotEmpty()) add("prompt guidance")
        }
        return if (parts.isEmpty()) "no capabilities" else parts.joinToString(" · ")
    }
}

/**
 * The host. Pure and synchronous: it reads the enable map, admits packages,
 * and answers questions about what is live. Persistence is the injected port's
 * job; prompt contribution is read by the agent through [PluginRuntime].
 */
class PluginHost(
    plugins: List<NativePlugin>,
    private val state: PluginStateStore,
    /** Ids the app owns; a package may not claim them. */
    private val reservedIds: Set<String> = CORE_PLUGIN_IDS,
) {
    private val admitted: List<PluginEntry> = admit(plugins)

    /** Every discovered package in id order, refused ones included. */
    fun entries(): List<PluginEntry> = admitted.map { it.copy(enabled = isEnabled(it)) }

    fun entry(id: String): PluginEntry? = entries().firstOrNull { it.manifest.id == id }

    fun isEnabled(entry: PluginEntry): Boolean = state.read()[entry.manifest.id] ?: false

    /** Persist one choice; refused packages cannot be enabled. */
    fun setEnabled(id: String, enabled: Boolean): Boolean {
        val entry = admitted.firstOrNull { it.manifest.id == id } ?: return false
        if (enabled && (entry.error != null || !entry.available)) return false
        val next = state.read().toMutableMap()
        next[id] = enabled
        state.write(next)
        return true
    }

    /** Problem types from enabled packages, in stable id order. */
    fun problemTypes(): List<Pair<PluginEntry, PluginProblemType>> =
        entries().filter { it.enabled && it.error == null && it.available }
            .flatMap { entry -> entry.problemTypes.map { entry to it } }
            .sortedBy { it.second.id }

    fun problemTypeById(id: String): Pair<PluginEntry, PluginProblemType>? =
        problemTypes().firstOrNull { it.second.id == id }

    fun problemTypeForTool(toolName: String): Pair<PluginEntry, PluginProblemType>? =
        problemTypes().firstOrNull { it.second.toolName == toolName }

    /** Guidance from enabled packages for one agent, in plugin id order. */
    fun guidanceFor(agent: GuidanceAgent): String =
        entries().filter { it.enabled && it.error == null && it.available }
            .sortedBy { it.manifest.id }
            .flatMap { entry -> entry.guidance.filter { it.agent == agent } }
            .joinToString("\n\n") { it.text.trim() }
            .trim()

    /**
     * Admission. Reserved ids, bad manifests, duplicate ids across packages,
     * capability-id collisions inside one package and duplicate tool names all
     * refuse the WHOLE package — the reference's package-atomic rule, chosen
     * because a half-live plugin is harder to explain than a disabled one.
     */
    private fun admit(plugins: List<NativePlugin>): List<PluginEntry> {
        val seen = mutableMapOf<String, String>() // plugin id -> owner
        val claimedToolNames = mutableMapOf<String, String>()
        val out = mutableListOf<PluginEntry>()

        for (plugin in plugins.sortedBy { it.manifest.id }) {
            val manifest = plugin.manifest
            val refusal = manifestProblem(manifest) ?: run {
                if (manifest.id in reservedIds && !plugin.coreOwned) {
                    "the id \"${manifest.id}\" is reserved by the app"
                } else {
                    seen[manifest.id]?.let { "the id is already used by $it" }
                }
            }
            if (refusal != null) {
                out.add(PluginEntry(manifest = manifest, capabilities = emptyList(), enabled = false, error = refusal))
                continue
            }
            seen[manifest.id] = manifest.name

            val available = plugin.available
            val capabilities = try {
                plugin.capabilities()
            } catch (err: Throwable) {
                out.add(
                    PluginEntry(
                        manifest = manifest,
                        capabilities = emptyList(),
                        enabled = false,
                        error = "capability registration failed: ${err.message ?: err::class.simpleName}",
                    ),
                )
                continue
            }

            val problems = mutableListOf<String>()
            val capabilityIds = mutableSetOf<String>()
            for (cap in capabilities) {
                if (!capabilityIds.add(cap.id)) problems.add("duplicate capability id \"${cap.id}\"")
                if (cap is PluginProblemType) {
                    if (!TOOL_NAME_RE.matches(cap.toolName)) {
                        problems.add("tool name \"${cap.toolName}\" is not a lowercase identifier")
                    } else if (claimedToolNames.containsKey(cap.toolName)) {
                        problems.add("tool name \"${cap.toolName}\" is already taken by ${claimedToolNames[cap.toolName]}")
                    }
                    if (cap.contractVersion < 1) problems.add("contractVersion must be at least 1")
                    if (cap.label.isBlank()) problems.add("problem type \"${cap.id}\" has no label")
                }
                if (cap is PluginQuestionType && !TOOL_NAME_RE.matches(cap.toolName)) {
                    problems.add("tool name \"${cap.toolName}\" is not a lowercase identifier")
                }
            }

            if (problems.isNotEmpty()) {
                out.add(
                    PluginEntry(
                        manifest = manifest,
                        capabilities = emptyList(),
                        enabled = false,
                        error = problems.joinToString("; "),
                    ),
                )
                continue
            }
            for (cap in capabilities.filterIsInstance<PluginProblemType>()) {
                claimedToolNames[cap.toolName] = manifest.name
            }
            for (cap in capabilities.filterIsInstance<PluginQuestionType>()) {
                claimedToolNames[cap.toolName] = manifest.name
            }
            out.add(
                PluginEntry(
                    manifest = manifest,
                    capabilities = capabilities,
                    enabled = false,
                    available = available,
                ),
            )
        }
        return out
    }

    private fun manifestProblem(manifest: PluginManifest): String? = when {
        !ID_RE.matches(manifest.id) -> "id \"${manifest.id}\" must be a lowercase slug"
        manifest.name.isBlank() -> "name is empty"
        !VERSION_RE.matches(manifest.version) -> "version \"${manifest.version}\" is not x.y.z"
        manifest.apiVersion != PLUGIN_API_VERSION -> "needs plugin API ${manifest.apiVersion}, this app speaks $PLUGIN_API_VERSION"
        else -> null
    }

    companion object {
        /** The desktop's core package ids, reserved here too. */
        val CORE_PLUGIN_IDS: Set<String> = setOf("flashcards", "coding", "drawing", "rich-code")

        private val ID_RE = Regex("^[a-z][a-z0-9-]{1,31}$")
        private val TOOL_NAME_RE = Regex("^[a-z][a-z0-9_]{1,47}$")
        private val VERSION_RE = Regex("^\\d+\\.\\d+\\.\\d+$")
    }
}

/**
 * The process-wide host, installed once at boot (the [PromptAssets] pattern).
 * Agents read it through [guidanceFor]; absent means "no plugins", which is the
 * honest default for tests and for a build with the feature off.
 */
object PluginRuntime {
    private var host: PluginHost? = null

    fun install(host: PluginHost?) {
        this.host = host
    }

    fun host(): PluginHost? = this.host

    /** Guidance for the agent about to run; empty when none is active. */
    fun guidanceFor(agent: GuidanceAgent): String {
        val active = host ?: return ""
        return runCatching { active.guidanceFor(agent) }.getOrDefault("")
    }
}
