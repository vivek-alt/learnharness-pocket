package ai.learnharness.core.service

import ai.learnharness.core.contracts.CLAUDE_CODE_PROVIDER
import kotlinx.serialization.Serializable

/**
 * The auth/keys composition (auth-keys wave, 2026-09-19): the server-side
 * key manager behind GET/PUT/DELETE /api/keys.
 *
 * THE ENV SEAM (the architecture keystone): every consumer reads the
 * environment directly, and the agent layer may not import the store layer.
 * Instead of rewiring five consumers, the store REFLECTS itself into the
 * process environment: at boot (idempotent) every file var UNSET in the real
 * env is fill-gapped into the env, and each save/delete updates file + env
 * together. Keys therefore take effect immediately — no restart.
 *
 * PRECEDENCE (owner decision): real environment variables always win over
 * the file. Boot-time real-env vars are snapshotted once per process and
 * never mutated; a PUT to one of them persists to the file (for when the env
 * goes away) and the status honestly reports shadowedByEnv.
 *
 * Unknown vars in the file are preserved verbatim and surfaced as generic
 * status rows.
 *
 * THE FRESH-USER SWITCH (owner, interlude 2026-09-22): LH_IGNORE_ENV_KEYS=1
 * makes every env key invisible APP-WIDE — under the switch real env vars are
 * DELETED from the process. Only the file store (auth.json) counts; the
 * fill-gap still reflects file keys so a fresh user can add keys mid-session.
 *
 * PORT NOTE: `process.env` has no commonMain analogue. [AuthEnvironment]
 * holds the platform-installed live env view; the bootstrap is lazy (the
 * reference runs `initAuthEnv()` at module import) because the auth store is
 * installed by the composition root after class loading.
 */

// ─── curated key catalog (src/core/auth-keys.ts) ───────────────────────────

/** One curated key entry. `id` is the env-var/file key name. */
@Serializable
data class AuthKeyInfo(
    val id: String,
    val label: String,
    val description: String,
    val docsUrl: String,
)

val AUTH_KEYS: List<AuthKeyInfo> = listOf(
    AuthKeyInfo(
        id = "DEEPGRAM_API_KEY",
        label = "Deepgram",
        description = "Speech-to-text key for dictation — needs ≥ Member permission in the Deepgram console to mint tokens.",
        docsUrl = "https://console.deepgram.com/",
    ),
    AuthKeyInfo(
        id = "TAVILY_API_KEY",
        label = "Tavily",
        description = "Web-search engine for the researcher sub-agent (AI-native search API). Setting the key activates it — no engine toggle needed.",
        docsUrl = "https://app.tavily.com/",
    ),
    AuthKeyInfo(
        id = "BRAVE_API_KEY",
        label = "Brave Search",
        description = "Web-search engine for the researcher sub-agent — the alternative to Tavily. Setting the key activates it.",
        docsUrl = "https://brave.com/search/api/",
    ),
    AuthKeyInfo(
        id = "EXA_API_KEY",
        label = "Exa",
        description = "Web-search engine for the researcher. Search requests use your Exa account and its pricing.",
        docsUrl = "https://dashboard.exa.ai/api-keys",
    ),
    AuthKeyInfo(
        id = "FIRECRAWL_API_KEY",
        label = "Firecrawl",
        description = "Web-search engine for the researcher sub-agent — an alternative to Tavily and Brave. Setting the key activates it.",
        docsUrl = "https://www.firecrawl.dev/app/api-keys",
    ),
    AuthKeyInfo(
        id = "OLLAMA_API_KEY",
        label = "Ollama",
        description = "Hosted web search at ollama.com — requires an Ollama API key. Setting it activates search, not local models.",
        docsUrl = "https://ollama.com/settings/keys",
    ),
)

private val AUTH_KEY_IDS: Set<String> = AUTH_KEYS.map { it.id }.toSet()

fun isKnownAuthKey(id: String): Boolean = id in AUTH_KEY_IDS

/** One model-provider key row for the settings page's dropdown. */
@Serializable
data class AuthProviderInfo(
    val id: String,
    val envVar: String,
    val label: String,
)

/**
 * THE MODEL-PROVIDER KEY TABLE (provider-keys interlude, 2026-09-19): every
 * pi-ai provider that takes a PLAIN api-key env var — derived from pi-ai's
 * own provider→env-var table at generation time, so it can never drift from
 * what pi actually reads.
 *
 * EXCLUDED by owner spec — providers whose auth is not a plain key:
 * github-copilot (OAuth), amazon-bedrock (AWS creds), google-vertex (ADC),
 * azure (needs a base URL), the cloudflare account-scoped pair.
 */
val AUTH_PROVIDER_KEYS: List<AuthProviderInfo> = listOf(
    AuthProviderInfo("ant-ling", "ANT_LING_API_KEY", "Ant Ling"),
    AuthProviderInfo("anthropic", "ANTHROPIC_API_KEY", "Anthropic"),
    AuthProviderInfo("baseten", "BASETEN_API_KEY", "Baseten"),
    AuthProviderInfo("cerebras", "CEREBRAS_API_KEY", "Cerebras"),
    AuthProviderInfo("deepseek", "DEEPSEEK_API_KEY", "DeepSeek"),
    AuthProviderInfo("fireworks", "FIREWORKS_API_KEY", "Fireworks"),
    AuthProviderInfo("google", "GEMINI_API_KEY", "Google"),
    AuthProviderInfo("groq", "GROQ_API_KEY", "Groq"),
    AuthProviderInfo("huggingface", "HF_TOKEN", "Hugging Face"),
    AuthProviderInfo("kimi-coding", "KIMI_API_KEY", "Kimi For Coding"),
    AuthProviderInfo("meta", "META_API_KEY", "Meta"),
    AuthProviderInfo("minimax", "MINIMAX_API_KEY", "MiniMax"),
    AuthProviderInfo("minimax-cn", "MINIMAX_CN_API_KEY", "MiniMax CN"),
    AuthProviderInfo("mistral", "MISTRAL_API_KEY", "Mistral"),
    AuthProviderInfo("moonshotai", "MOONSHOT_API_KEY", "Moonshot AI"),
    AuthProviderInfo("moonshotai-cn", "MOONSHOT_API_KEY", "Moonshot AI CN"),
    AuthProviderInfo("nvidia", "NVIDIA_API_KEY", "NVIDIA"),
    AuthProviderInfo("openai", "OPENAI_API_KEY", "OpenAI"),
    AuthProviderInfo("opencode", "OPENCODE_API_KEY", "OpenCode Zen"),
    AuthProviderInfo("opencode-go", "OPENCODE_API_KEY", "OpenCode Go"),
    AuthProviderInfo("openrouter", "OPENROUTER_API_KEY", "OpenRouter"),
    AuthProviderInfo("qwen-token-plan", "QWEN_TOKEN_PLAN_API_KEY", "Qwen Token Plan"),
    AuthProviderInfo("qwen-token-plan-cn", "QWEN_TOKEN_PLAN_CN_API_KEY", "Qwen Token Plan CN"),
    AuthProviderInfo("qwen-token-plan-individual", "QWEN_TOKEN_PLAN_API_KEY", "Qwen Token Plan Individual"),
    AuthProviderInfo("qwen-token-plan-individual-cn", "QWEN_TOKEN_PLAN_CN_API_KEY", "Qwen Token Plan Individual CN"),
    AuthProviderInfo("radius", "RADIUS_API_KEY", "Radius"),
    AuthProviderInfo("together", "TOGETHER_API_KEY", "Together"),
    AuthProviderInfo("typesafe", "TYPESAFE_API_KEY", "TypeSafe"),
    AuthProviderInfo("vercel-ai-gateway", "AI_GATEWAY_API_KEY", "Vercel AI Gateway"),
    AuthProviderInfo("xai", "XAI_API_KEY", "xAI"),
    AuthProviderInfo("xiaomi", "XIAOMI_API_KEY", "Xiaomi"),
    AuthProviderInfo("xiaomi-token-plan-ams", "XIAOMI_TOKEN_PLAN_AMS_API_KEY", "Xiaomi Token Plan AMS"),
    AuthProviderInfo("xiaomi-token-plan-cn", "XIAOMI_TOKEN_PLAN_CN_API_KEY", "Xiaomi Token Plan CN"),
    AuthProviderInfo("xiaomi-token-plan-sgp", "XIAOMI_TOKEN_PLAN_SGP_API_KEY", "Xiaomi Token Plan SGP"),
    AuthProviderInfo("zai", "ZAI_API_KEY", "Z.AI"),
    AuthProviderInfo("zai-coding-cn", "ZAI_CODING_CN_API_KEY", "Z.AI Coding CN"),
)

/**
 * THE single custom endpoint's identity: a user-configured OpenAI-compatible
 * server registered into the model collection at runtime. Its key rides this
 * reserved env var (optional — keyless local servers allowed).
 */
data class CustomProviderIdentity(
    val id: String,
    val envVar: String,
    val label: String,
)

val CUSTOM_PROVIDER: CustomProviderIdentity = CustomProviderIdentity(
    id = "custom",
    envVar = "CUSTOM_OPENAI_API_KEY",
    label = "Custom endpoint",
)

/** The custom endpoint's private credential-binding record key. */
const val CUSTOM_AUTH_BINDING = "__learnharness_custom_provider_binding"

/** Every distinct env var a model-provider key rides in. */
val AUTH_PROVIDER_ENV_VARS: Set<String> = AUTH_PROVIDER_KEYS.map { it.envVar }.toSet()

/** Is this env-var name the key of SOME pi-ai model provider? */
fun isProviderEnvVar(envVar: String): Boolean = envVar in AUTH_PROVIDER_ENV_VARS

/** Shape-check result: ok, or a 400-ready message naming the expectation. */
sealed interface KeyShapeResult {
    data object Ok : KeyShapeResult
    data class Invalid(val error: String) : KeyShapeResult
}

private fun nonEmpty(value: String, id: String, min: Int): KeyShapeResult =
    if (value.length >= min && !value.any { it.isWhitespace() }) {
        KeyShapeResult.Ok
    } else {
        KeyShapeResult.Invalid("$id must be at least $min characters with no whitespace")
    }

/**
 * The write-side shape gate (owner decision: reject bad pastes with 400 — a
 * truncated or wrong-family key can never land in the store). Values are
 * TRIMMED first (paste hygiene); empty-after-trim always fails.
 *
 * CURATED keys carry family rules (Tavily's tvly-… and Firecrawl's fc-…
 * prefixes; Brave, Exa, Ollama and Deepgram use length floors + paste
 * hygiene only). MODEL-PROVIDER keys use [genericProviderKeyGuard] instead.
 */
fun validateKeyShape(id: String, rawValue: String): KeyShapeResult {
    val value = rawValue.trim()
    return when (id) {
        "TAVILY_API_KEY" ->
            if (value.startsWith("tvly-")) nonEmpty(value, id, 20)
            else KeyShapeResult.Invalid("$id must start with \"tvly-\" (Tavily's key format)")

        "BRAVE_API_KEY" -> nonEmpty(value, id, 20)

        "EXA_API_KEY", "OLLAMA_API_KEY" -> nonEmpty(value, id, 12)

        "FIRECRAWL_API_KEY" ->
            if (value.startsWith("fc-")) nonEmpty(value, id, 20)
            else KeyShapeResult.Invalid("$id must start with \"fc-\" (Firecrawl's key format)")

        "DEEPGRAM_API_KEY" -> nonEmpty(value, id, 20)

        else -> KeyShapeResult.Invalid("unknown key \"$id\" (supported: ${AUTH_KEY_IDS.joinToString(", ")})")
    }
}

/** The generic truncation guard for MODEL-PROVIDER keys (trim, no whitespace, min 12). */
fun genericProviderKeyGuard(id: String, rawValue: String): KeyShapeResult {
    val value = rawValue.trim()
    if (value.length >= 12 && !value.any { it.isWhitespace() }) return KeyShapeResult.Ok
    return KeyShapeResult.Invalid("$id must be at least 12 characters with no whitespace")
}

/**
 * A masked key never leaves the server as plaintext (owner decision: last 4
 * chars + length — enough to identify which key is stored after rotating
 * between several, and to spot a mis-pasted family).
 */
fun maskKey(value: String): String {
    val v = value.trim()
    if (v.length <= 4) return "…$v" // degenerate paste — still never the whole value
    return "…${v.takeLast(4)}"
}

/** One key's status row for the GET view (never carries plaintext). */
@Serializable
data class AuthKeyStatus(
    val id: String,
    val info: AuthKeyInfo?,
    val present: Boolean,
    val masked: String?,
    val source: String, // "env" | "file" | "none"
    val shadowedByEnv: Boolean,
)

// ─── connection seams (subscriptions / custom / claude code) ────────────────
// RECONCILE: these reference modules are separate ports (subscription-
// connections.ts, custom-provider.ts, claude-code-config.ts). The keys,
// catalog, and side-chat services consume them through one injectable seam so
// the server band never imports the agent/platform layer.

object ConnectionSeams {
    var isSubscriptionProvider: (String?) -> Boolean = { false }
    var subscriptionConnected: (String) -> Boolean = { false }
    var connectionBackgroundAllowed: (String?) -> Boolean = { true }
    var onSubscriptionChange: (() -> Unit) -> (() -> Unit) = { { } }
    var customProviderAvailable: () -> Boolean = { false }
    var claudeCodeAvailable: () -> Boolean = { false }
}

fun isSubscriptionProvider(provider: String?): Boolean = ConnectionSeams.isSubscriptionProvider(provider)

fun subscriptionConnected(provider: String): Boolean = ConnectionSeams.subscriptionConnected(provider)

/** Ordinary API connections have no subscription background-consent gate. */
fun connectionBackgroundAllowed(provider: String?): Boolean =
    ConnectionSeams.connectionBackgroundAllowed(provider)

/** Subscribe to web subscription state changes; returns the unsubscribe function. */
fun onSubscriptionChange(listener: () -> Unit): () -> Unit =
    ConnectionSeams.onSubscriptionChange(listener)

fun customProviderAvailable(): Boolean = ConnectionSeams.customProviderAvailable()

fun claudeCodeAvailable(): Boolean = ConnectionSeams.claudeCodeAvailable()

// ─── the env seam ───────────────────────────────────────────────────────────

/** Platform env access (reference reads process.env per call). */
interface AuthEnvStore {
    fun get(name: String): String?
    fun set(name: String, value: String)
    fun delete(name: String)
}

/** The default live env view — replaced by the platform at startup. */
object AuthEnvironment : AuthEnvStore {
    private val values = mutableMapOf<String, String>()

    override fun get(name: String): String? = values[name]

    override fun set(name: String, value: String) {
        values[name] = value
    }

    override fun delete(name: String) {
        values.remove(name)
    }

    /** The live process-env view (null = unset). */
    fun snapshot(): Map<String, String?> = values.toMap()

    fun replace(next: Map<String, String>) {
        values.clear()
        values.putAll(next)
    }
}

/** The boot provenance: real env vars are snapshotted once; fill-gap vars are ours. */
class AuthEnvRecord {
    val realEnv: MutableSet<String> = mutableSetOf()
    val fillGap: MutableSet<String> = mutableSetOf()
}

private val bootRecord = AuthEnvRecord()

private var authEnvInitialized = false

/** The shared boot record (src/core/auth-env.ts). */
fun authEnvRecord(): AuthEnvRecord = bootRecord

/** The fresh-user switch: env keys are invisible app-wide, read live per call. */
fun envKeysIgnored(): Boolean = AuthEnvironment.get("LH_IGNORE_ENV_KEYS") == "1"

/**
 * The boot fill-gap — idempotent. First call snapshots which managed names
 * are real env; later calls only fill vars still unset in the env, so a var
 * deleted through the API never resurrects.
 */
fun initAuthEnv() {
    val fileVars = ServiceRuntime.authStore?.authVars().orEmpty()
        .filterKeys { it != CUSTOM_AUTH_BINDING }
    val managed = linkedSetOf<String>().apply {
        addAll(fileVars.keys)
        addAll(AUTH_KEYS.map { it.id })
        // Provider env vars are managed names too: an env-exported
        // OPENAI_API_KEY with a file copy gets honest shadow semantics.
        addAll(AUTH_PROVIDER_KEYS.map { it.envVar })
        add(CUSTOM_PROVIDER.envVar)
    }
    if (envKeysIgnored()) {
        // THE FRESH-USER SWITCH: delete every managed env var (re-run on every
        // call — a reintroduced var never resurrects). realEnv stays EMPTY;
        // the fill-gap below then reflects auth.json keys so engines still
        // see mid-session additions.
        for (name in managed) AuthEnvironment.delete(name)
    } else if (bootRecord.realEnv.isEmpty() && bootRecord.fillGap.isEmpty()) {
        // First init in this process: what's already in the env is REAL env.
        for (name in managed) {
            if (AuthEnvironment.get(name) != null) bootRecord.realEnv.add(name)
        }
    }
    for ((name, value) in fileVars) {
        if (!isManagedName(name)) continue
        if (AuthEnvironment.get(name) == null) {
            AuthEnvironment.set(name, value)
            bootRecord.fillGap.add(name)
        }
    }
}

private fun isManagedName(name: String): Boolean =
    name != CUSTOM_AUTH_BINDING &&
        (isWritableAuthKey(name) || ServiceRuntime.authStore?.authVars()?.containsKey(name) == true)

/** Ordinary writable key names. Custom auth writes use the atomic endpoint-binding seam. */
fun isWritableAuthKey(id: String): Boolean =
    id != CUSTOM_AUTH_BINDING && id != CUSTOM_PROVIDER.envVar &&
        (isKnownAuthKey(id) || isProviderEnvVar(id))

/** The settings page's provider dropdown: every plain-key provider, sorted by id. */
fun providerKeyList(): List<AuthProviderInfo> = AUTH_PROVIDER_KEYS.sortedBy { it.id }

private fun ensureAuthEnvInitialized() {
    if (authEnvInitialized) return
    // Wait for the composition root: a pre-install read must not latch an
    // empty file/env snapshot.
    if (ServiceRuntime.authStore == null) return
    authEnvInitialized = true
    initAuthEnv()
    // RECONCILE: custom-provider.ts's installCustomProviderSource() registers
    // the endpoint into the model collection. The platform owns it here.
}

// ─── status projection ──────────────────────────────────────────────────────

/**
 * The pure status projection — exported for tests. `env` is the live process
 * env view; `realEnv` the boot snapshot (env precedence).
 */
fun resolveKeyStatuses(
    fileVars: Map<String, String>,
    env: Map<String, String?>,
    realEnv: Set<String>,
    providerEnvVars: Set<String> = emptySet(),
): List<AuthKeyStatus> {
    val ids = linkedSetOf<String>().apply {
        addAll(AUTH_KEYS.map { it.id })
        addAll(fileVars.keys)
    }
    for (envVar in providerEnvVars) {
        if (env[envVar] != null || fileVars[envVar] != null) ids.add(envVar)
    }
    val rows = mutableListOf<AuthKeyStatus>()
    for (id in ids) {
        if (id == CUSTOM_AUTH_BINDING) continue
        val envValue = env[id]
        val fileValue = fileVars[id]
        val isRealEnv = id in realEnv
        // Env wins: the live value is the env's when set (real or reflected).
        val live = envValue ?: fileValue
        rows.add(
            AuthKeyStatus(
                id = id,
                info = AUTH_KEYS.find { it.id == id },
                present = live != null,
                // Custom keys may be one character: even a masked suffix can
                // expose the entire credential. Preserve inventory, return no
                // key characters.
                masked = if (live != null) {
                    if (id == CUSTOM_PROVIDER.envVar) "••••"
                    else "${maskKey(live)} (${live.trim().length} chars)"
                } else {
                    null
                },
                source = when {
                    isRealEnv -> "env"
                    live != null -> "file"
                    else -> "none"
                },
                shadowedByEnv = isRealEnv && fileValue != null && envValue != fileValue,
            ),
        )
    }
    return rows
}

/** The GET view: every curated key (present or not) + unknown file vars. */
fun keyStatuses(): List<AuthKeyStatus> {
    ensureAuthEnvInitialized()
    val providerVars = linkedSetOf<String>().apply {
        addAll(AUTH_PROVIDER_ENV_VARS)
        add(CUSTOM_PROVIDER.envVar)
    }
    return resolveKeyStatuses(
        fileVars = ServiceRuntime.requireAuthStore().authVars(),
        env = AuthEnvironment.snapshot(),
        realEnv = bootRecord.realEnv,
        providerEnvVars = providerVars,
    )
}

/**
 * The live value for one var, env-first (the env-wins rule) — the canonical
 * read for consumers that don't live behind the server barrel.
 */
fun keyValue(id: String): String? {
    if (id == CUSTOM_AUTH_BINDING) return null
    ensureAuthEnvInitialized()
    // The fresh-user switch: ONLY the file store counts (the boot deletion
    // already emptied the env; this guards any env key reintroduced after boot).
    if (envKeysIgnored()) return ServiceRuntime.requireAuthStore().authVars()[id]
    return AuthEnvironment.get(id) ?: ServiceRuntime.requireAuthStore().authVars()[id]
}

/**
 * The key-presence truth for one model provider: would this provider's key be
 * present at request time? Reads through [keyValue] — the SAME env-first
 * lookup pi-ai performs natively at every request. Providers absent from
 * AUTH_PROVIDER_KEYS take no key at all: nothing to gate, present by
 * definition.
 */
fun providerKeyPresent(provider: String): Boolean {
    if (provider == CUSTOM_PROVIDER.id) return customProviderAvailable()
    // Explicit opt-in + installation only, never authentication readiness.
    if (provider == CLAUDE_CODE_PROVIDER) return claudeCodeAvailable()
    if (isSubscriptionProvider(provider)) return subscriptionConnected(provider)
    val info = AUTH_PROVIDER_KEYS.find { it.id == provider }
    return info?.let { keyValue(it.envVar) != null } ?: true
}

// ─── writes ─────────────────────────────────────────────────────────────────

/**
 * Save one key (PUT). Shape gate first (owner decision: bad pastes are 400s,
 * never stored), then the file write, then the env reflection. A var that the
 * REAL env owns is not reflected (env wins — the status row reports
 * shadowedByEnv so the page can explain it).
 */
sealed interface SaveKeyResult {
    data class Ok(val status: AuthKeyStatus) : SaveKeyResult
    data class Invalid(val error: String) : SaveKeyResult
}

fun saveKey(id: String, value: String): SaveKeyResult {
    if (id == CUSTOM_PROVIDER.envVar || id == CUSTOM_AUTH_BINDING) {
        return SaveKeyResult.Invalid("Use the custom endpoint editor")
    }
    val shape = if (isProviderEnvVar(id)) genericProviderKeyGuard(id, value) else validateKeyShape(id, value)
    if (shape is KeyShapeResult.Invalid) return SaveKeyResult.Invalid(shape.error)
    val trimmed = value.trim()
    ServiceRuntime.requireAuthStore().setAuthVar(id, trimmed)
    ensureAuthEnvInitialized()
    if (id !in bootRecord.realEnv) {
        AuthEnvironment.set(id, trimmed)
        bootRecord.fillGap.add(id)
    }
    // validateKeyShape guarantees catalog membership, so the row exists.
    return SaveKeyResult.Ok(keyStatuses().first { it.id == id })
}

/**
 * Remove one key (DELETE): gone from the file always; gone from the env only
 * when the env copy was OURS (fill-gap) — a real env var stays (env wins) and
 * the status shows the key still present from env.
 */
fun deleteKey(id: String): AuthKeyStatus? {
    if (id == CUSTOM_PROVIDER.envVar || id == CUSTOM_AUTH_BINDING) {
        error("Use the custom endpoint editor")
    }
    ServiceRuntime.requireAuthStore().deleteAuthVar(id)
    ensureAuthEnvInitialized()
    if (id in bootRecord.fillGap && id !in bootRecord.realEnv) {
        AuthEnvironment.delete(id)
        bootRecord.fillGap.remove(id)
    }
    // Absent provider vars never get status rows (the dropdown is discovery),
    // so deleting the last copy returns null — the reference's `find(...)!`
    // is `undefined` at runtime for exactly this case.
    return keyStatuses().find { it.id == id }
}
