package ai.learnharness.core.service

import ai.learnharness.core.agent.prompts.PromptAssets
import ai.learnharness.core.agent.prompts.PromptSegment
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/side-chat.test.ts`'s "side instructions" group:
 * the side base + shared appendix + side-only style, with the shared
 * fragments honoring the learner's enabled per-fragment overrides by the
 * same key the other agents use.
 */
class SideChatInstructionsTest {

    private val segments = listOf(
        PromptSegment("side-chat/00-base.md", "SIDE-BASE"),
        PromptSegment("shared/10-voice.md", "SHARED-10"),
        PromptSegment("shared/15-accuracy.md", "SHARED-15"),
        PromptSegment("shared/40-formatting.md", "SHARED-40"),
        PromptSegment("side-chat/90-style.md", "SIDE-STYLE"),
    )

    private val overrides = mapOf(
        "shared/10-voice.md" to "OVERRIDE VOICE",
        "side-chat/00-base.md" to "OVERRIDE BASE (never applied)",
    )

    private var savedSegments: List<PromptSegment> = emptyList()

    @BeforeTest
    fun installSegments() {
        savedSegments = PromptAssets.segments
        PromptAssets.segments = segments
    }

    @AfterTest
    fun restoreSegments() {
        PromptAssets.segments = savedSegments
    }

    private fun compose(switches: Map<String, Boolean>): String =
        composeSideChatInstructions(switches) { overrides[it] }

    @Test
    fun composesTheSideBaseSharedAppendixAndSideOnlyStyleInOrder() {
        val prompt = composeSideChatInstructions(emptyMap()) { null }
        assertEquals(
            listOf("SIDE-BASE", "SHARED-10", "SHARED-15", "SHARED-40", "SIDE-STYLE"),
            prompt.split("\n\n---\n\n"),
        )
    }

    @Test
    fun anEnabledOverrideReplacesOnlyItsSharedFragmentAndStyleStaysLast() {
        val prompt = compose(mapOf("shared/10-voice.md" to true))
        assertTrue(prompt.contains("OVERRIDE VOICE"))
        assertFalse(prompt.contains("SHARED-10"))
        assertTrue(prompt.contains("SHARED-15"))
        assertTrue(prompt.contains("SHARED-40"))
        assertTrue(
            prompt.indexOf("SIDE-STYLE") > prompt.indexOf("OVERRIDE VOICE"),
            "the side-specific style fragment stays after the shared appendix",
        )
    }

    @Test
    fun aDisabledSwitchOrAbsentOverrideUsesTheSourceFragment() {
        assertFalse(compose(emptyMap()).contains("OVERRIDE VOICE"))
        assertTrue(compose(emptyMap()).contains("SHARED-10"))

        // Switch on, but this fragment has no override file: source wins.
        val missing = composeSideChatInstructions(mapOf("shared/15-accuracy.md" to true)) { null }
        assertTrue(missing.contains("SHARED-15"))

        // Only the three shared keys are override-capable; the side base is not.
        assertFalse(compose(mapOf("side-chat/00-base.md" to true)).contains("OVERRIDE BASE"))
    }
}
