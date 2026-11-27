package ai.learnharness.core.service

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Port of the `parseAgentSettingsBody: tool keys validate at write time` group
 * of `reference/tests/tool-toggles-bridge.test.ts` — the P2 tool-toggle bridge's
 * write-side contract. The agent-registry construction half lives in the
 * agent/provider band.
 */
class AgentSettingsToolsTest {
    private fun parse(body: JsonElement): SettingsBodyResult<ai.learnharness.core.settings.AgentSettings> =
        parseAgentSettingsBody(body)

    private fun tools(vararg pairs: Pair<String, Boolean>): JsonElement = buildJsonObject {
        put("tools", buildJsonObject { for ((key, value) in pairs) put(key, value) })
    }

    @Test
    fun aValidJobToolDeltaParses() {
        val result = parse(tools("research" to false, "pdf" to false))
        assertTrue(result is SettingsBodyResult.Ok)
        assertEquals(mapOf("research" to false, "pdf" to false), (result as SettingsBodyResult.Ok).settings.tools)
    }

    @Test
    fun theQuizzingMechanicsKeyExplainIsWritable() {
        val result = parse(tools("explain" to true))
        assertTrue(result is SettingsBodyResult.Ok)
        assertEquals(mapOf("explain" to true), (result as SettingsBodyResult.Ok).settings.tools)
    }

    @Test
    fun unknownKeysAreRejectedWithTheSupportedList() {
        val quiz = parse(tools("quiz" to false))
        assertTrue(quiz is SettingsBodyResult.Invalid)
        assertTrue(
            (quiz as SettingsBodyResult.Invalid).error
                .contains("unknown tool \"quiz\" (supported: research, demo, visual, pdf, explain)"),
        )

        val typo = parse(tools("reasearch" to false))
        assertTrue(typo is SettingsBodyResult.Invalid)
        assertTrue((typo as SettingsBodyResult.Invalid).error.contains("unknown tool \"reasearch\""))
    }

    @Test
    fun anAbsentToolsFieldIsFine() {
        val result = parseAgentSettingsBody(JsonObject(emptyMap()))
        assertTrue(result is SettingsBodyResult.Ok, "absent = enabled everywhere")
    }
}
