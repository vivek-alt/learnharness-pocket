package ai.learnharness.core.agent.prompts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Mirrors `tests/prompt-overrides.test.ts` for the source-only composition
 * path (no overrides yet). Synthetic segments use the real filenames so the
 * ordering/allowlist rules are exercised against the shipped fragment set.
 */
class PromptComposerTest {

    private val segments = listOf(
        PromptSegment("system-prompt.md", "BASE"),
        PromptSegment("prober/10-probe-doctrine.md", "PROBE-10"),
        PromptSegment("teacher/05-method.md", "TEACHER-05"),
        PromptSegment("teacher/20-teaching.md", "TEACHER-20"),
        PromptSegment("practice/00-base.md", "PRACTICE-BASE"),
        PromptSegment("practice/10-doctrine.md", "PRACTICE-DOCTRINE"),
        PromptSegment("shared/10-voice.md", "SHARED-10"),
        PromptSegment("shared/15-accuracy.md", "SHARED-15"),
        PromptSegment("shared/16-mental-model.md", "SHARED-16"),
        PromptSegment("shared/20-question-tools.md", "SHARED-20"),
        PromptSegment("shared/25-confidence.md", "SHARED-25"),
        PromptSegment("shared/30-learner-files.md", "SHARED-30"),
        PromptSegment("shared/35-side-conversations.md", "SHARED-35"),
        PromptSegment("shared/40-formatting.md", "SHARED-40"),
        PromptSegment("shared/README.md", "NOT-A-FRAGMENT"),
        PromptSegment("side-chat/00-base.md", "SIDE-BASE"),
        PromptSegment("side-chat/90-style.md", "SIDE-STYLE"),
    )

    private fun parts(out: String): List<String> = out.split("\n\n---\n\n")

    @Test
    fun teacherComposesBaseThenTeacherFragmentsThenShared() {
        val out = PromptComposer.compose(PromptAgent.TEACHER, segments)
        assertEquals(
            listOf(
                "BASE",
                "TEACHER-05", "TEACHER-20",
                "SHARED-10", "SHARED-15", "SHARED-16", "SHARED-20",
                "SHARED-25", "SHARED-30", "SHARED-35", "SHARED-40",
            ),
            parts(out),
        )
    }

    @Test
    fun practiceOmitsTeachingBaseAndUsesCuratedSharedAppendixOnly() {
        val out = PromptComposer.compose(PromptAgent.PRACTICE, segments)
        assertEquals(
            listOf(
                "PRACTICE-BASE", "PRACTICE-DOCTRINE",
                "SHARED-10", "SHARED-15", "SHARED-16", "SHARED-35", "SHARED-40",
            ),
            parts(out),
        )
    }

    @Test
    fun proberComposesBaseThenProberFragmentsThenShared() {
        val out = PromptComposer.compose(PromptAgent.PROBER, segments)
        assertEquals(
            listOf(
                "BASE",
                "PROBE-10",
                "SHARED-10", "SHARED-15", "SHARED-16", "SHARED-20",
                "SHARED-25", "SHARED-30", "SHARED-35", "SHARED-40",
            ),
            parts(out),
        )
    }

    @Test
    fun emptySegmentsAreDropped() {
        val withEmpty = segments + PromptSegment("teacher/99-empty.md", "   ")
        val out = PromptComposer.compose(PromptAgent.TEACHER, withEmpty)
        assertFalse(out.contains("99-empty"))
        assertFalse(out.contains("---\n\n---"))
    }

    @Test
    fun nonFragmentFilesAreIgnored() {
        val out = PromptComposer.compose(PromptAgent.PROBER, segments)
        assertFalse(out.contains("NOT-A-FRAGMENT"))
        assertFalse(out.contains("README"))
    }

    @Test
    fun sideChatUsesItsOwnOrder() {
        val out = PromptComposer.composeSideChat(segments)
        assertEquals(
            listOf("SIDE-BASE", "SHARED-10", "SHARED-15", "SHARED-40", "SIDE-STYLE"),
            parts(out),
        )
    }
}
