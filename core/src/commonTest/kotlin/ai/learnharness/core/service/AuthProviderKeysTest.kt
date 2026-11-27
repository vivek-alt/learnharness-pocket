package ai.learnharness.core.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * THE NO-DRIFT PIN (provider-keys interlude, 2026-09-19): core/auth-keys.ts
 * AUTH_PROVIDER_KEYS claims to be exactly pi-ai's provider→env-var table
 * (minus the owner-spec exclusions). The reference re-derives the TRUTH from
 * pi-ai itself and asserts exact equality — so a pi-ai upgrade that adds,
 * renames, or re-labels a provider key FAILS the gate loudly instead of
 * the table drifting silently from what pi actually reads.
 *
 * PORT ADAPTATION: the reference deep-imports pi-ai's `env-api-keys.js` and
 * runs `findEnvKeys` with a truthy-for-every-var Proxy env, which commonMain
 * cannot do (no node_modules, no Proxy, no pi-ai dependency). The derived
 * truth is therefore FROZEN below as [PI_AI_DERIVED_TABLE] — the exact output
 * of that derivation at port time (the same values that generated the
 * production table). The gate keeps its teeth: any edit to the production
 * table that is not matched here still fails. A pi-ai upgrade requires
 * re-deriving the frozen list with the reference's procedure, then copying
 * it here exactly as before.
 *
 * Owner-spec exclusions (asserted ABSENT): github-copilot (OAuth),
 * amazon-bedrock (AWS creds), google-vertex (ADC), azure
 * (needs base URL), the cloudflare account-scoped pair; anthropic keeps
 * ANTHROPIC_API_KEY only (AUTH_TOKEN/OAUTH_TOKEN stay env-only).
 */
class AuthProviderKeysTest {

    /** pi-ai reads anthropic via AUTH_TOKEN/OAUTH_TOKEN alternates too — those
     *  stay env-only by owner spec; asserted absent below. */
    private val anthropicAlternates = listOf("ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_OAUTH_TOKEN")

    private val excludedProviders = setOf(
        "github-copilot",
        "amazon-bedrock",
        "google-vertex",
        "azure",
        "cloudflare-workers-ai",
        "cloudflare-ai-gateway",
    )

    /** The truth, frozen from the reference's pi-ai derivation (see class doc). */
    private val piAiDerivedTable = listOf(
        Triple("ant-ling", "ANT_LING_API_KEY", "Ant Ling"),
        Triple("anthropic", "ANTHROPIC_API_KEY", "Anthropic"),
        Triple("baseten", "BASETEN_API_KEY", "Baseten"),
        Triple("cerebras", "CEREBRAS_API_KEY", "Cerebras"),
        Triple("deepseek", "DEEPSEEK_API_KEY", "DeepSeek"),
        Triple("fireworks", "FIREWORKS_API_KEY", "Fireworks"),
        Triple("google", "GEMINI_API_KEY", "Google"),
        Triple("groq", "GROQ_API_KEY", "Groq"),
        Triple("huggingface", "HF_TOKEN", "Hugging Face"),
        Triple("kimi-coding", "KIMI_API_KEY", "Kimi For Coding"),
        Triple("meta", "META_API_KEY", "Meta"),
        Triple("minimax", "MINIMAX_API_KEY", "MiniMax"),
        Triple("minimax-cn", "MINIMAX_CN_API_KEY", "MiniMax CN"),
        Triple("mistral", "MISTRAL_API_KEY", "Mistral"),
        Triple("moonshotai", "MOONSHOT_API_KEY", "Moonshot AI"),
        Triple("moonshotai-cn", "MOONSHOT_API_KEY", "Moonshot AI CN"),
        Triple("nvidia", "NVIDIA_API_KEY", "NVIDIA"),
        Triple("openai", "OPENAI_API_KEY", "OpenAI"),
        Triple("opencode", "OPENCODE_API_KEY", "OpenCode Zen"),
        Triple("opencode-go", "OPENCODE_API_KEY", "OpenCode Go"),
        Triple("openrouter", "OPENROUTER_API_KEY", "OpenRouter"),
        Triple("qwen-token-plan", "QWEN_TOKEN_PLAN_API_KEY", "Qwen Token Plan"),
        Triple("qwen-token-plan-cn", "QWEN_TOKEN_PLAN_CN_API_KEY", "Qwen Token Plan CN"),
        Triple("qwen-token-plan-individual", "QWEN_TOKEN_PLAN_API_KEY", "Qwen Token Plan Individual"),
        Triple("qwen-token-plan-individual-cn", "QWEN_TOKEN_PLAN_CN_API_KEY", "Qwen Token Plan Individual CN"),
        Triple("radius", "RADIUS_API_KEY", "Radius"),
        Triple("together", "TOGETHER_API_KEY", "Together"),
        Triple("typesafe", "TYPESAFE_API_KEY", "TypeSafe"),
        Triple("vercel-ai-gateway", "AI_GATEWAY_API_KEY", "Vercel AI Gateway"),
        Triple("xai", "XAI_API_KEY", "xAI"),
        Triple("xiaomi", "XIAOMI_API_KEY", "Xiaomi"),
        Triple("xiaomi-token-plan-ams", "XIAOMI_TOKEN_PLAN_AMS_API_KEY", "Xiaomi Token Plan AMS"),
        Triple("xiaomi-token-plan-cn", "XIAOMI_TOKEN_PLAN_CN_API_KEY", "Xiaomi Token Plan CN"),
        Triple("xiaomi-token-plan-sgp", "XIAOMI_TOKEN_PLAN_SGP_API_KEY", "Xiaomi Token Plan SGP"),
        Triple("zai", "ZAI_API_KEY", "Z.AI"),
        Triple("zai-coding-cn", "ZAI_CODING_CN_API_KEY", "Z.AI Coding CN"),
    )

    @Test
    fun isExactlyPiAisPlainKeyProviderTableExclusionsApplied() {
        val truth = piAiDerivedTable.sortedBy { it.first }
        val mine = AUTH_PROVIDER_KEYS.sortedBy { it.id }.map { Triple(it.id, it.envVar, it.label) }
        assertEquals(
            truth,
            mine,
            "pi-ai's provider env-key table changed — regenerate AUTH_PROVIDER_KEYS (src/core/auth-keys.ts) from the derivation in this test",
        )
    }

    @Test
    fun theOwnerSpecExclusionsAreAbsent() {
        val ids = AUTH_PROVIDER_KEYS.map { it.id }.toSet()
        for (excluded in excludedProviders) {
            assertFalse(excluded in ids, "$excluded must not be listed")
        }
        for (p in AUTH_PROVIDER_KEYS) {
            assertFalse(p.envVar in anthropicAlternates, "${p.envVar} must not appear")
        }
    }

    @Test
    fun openrouterIsInTheTableItGraduatedFromTheCuratedCatalog() {
        val row = assertNotNull(AUTH_PROVIDER_KEYS.find { it.id == "openrouter" })
        assertEquals("OPENROUTER_API_KEY", row.envVar)
    }

    @Test
    fun isProviderEnvVarExactlyTheTablesDistinctEnvVars() {
        for (p in AUTH_PROVIDER_KEYS) {
            assertTrue(isProviderEnvVar(p.envVar), "${p.envVar} is a provider var")
        }
        assertFalse(isProviderEnvVar("OPENROUTER_API_KEYS"), "typo'd name is not one")
        assertFalse(isProviderEnvVar("DEEPGRAM_API_KEY"), "curated ≠ provider — separate surfaces")
    }
}
