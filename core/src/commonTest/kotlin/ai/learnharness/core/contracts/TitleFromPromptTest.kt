package ai.learnharness.core.contracts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Port of `reference/tests/title-from-prompt.test.ts` — smart truncation at
 *  the 72-char cap, snapping to a word boundary; one over-long word splits
 *  at the cap. */
class TitleFromPromptTest {

    @Test
    fun shortPromptsPassThroughUntouchedWithWhitespaceCollapsed() {
        assertEquals("Relational databases", titleFromPrompt("Relational databases"))
        assertEquals("line one line two tabbed", titleFromPrompt("line one\nline two\ttabbed"))
    }

    @Test
    fun exactlyAtTheCapIsUnchangedWithoutEllipsis() {
        val exact = "a".repeat(TITLE_MAX_CHARS)
        assertEquals(exact, titleFromPrompt(exact))
    }

    @Test
    fun overTheCapCutsAtTheLastWordBoundaryUnderIt() {
        val words = listOf(
            "teach", "me", "the", "relational", "model", "and", "its",
            "information", "principle", "underlying", "everything", "please",
        )
        val joined = words.joinToString(" ")
        val out = titleFromPrompt(joined)

        assertTrue(out.endsWith("…"), "marks the truncation")
        val kept = out.dropLast(1)
        assertFalse(kept.endsWith(" "), "the ellipsis attaches directly to the kept word")
        assertTrue(joined.startsWith(kept))
        assertTrue(kept.length <= TITLE_MAX_CHARS)
        assertEquals(' ', joined[kept.length], "the cut dropped a whole word, never half of one")
    }

    @Test
    fun boundaryLandingExactlyAtTheCapIsACleanCut() {
        val first = "b".repeat(TITLE_MAX_CHARS)
        assertEquals("$first…", titleFromPrompt("$first then more words after it"))
    }

    @Test
    fun aSingleWordLongerThanTheCapSplitsAtTheCap() {
        val giant = "x".repeat(TITLE_MAX_CHARS + 30)
        assertEquals("${"x".repeat(TITLE_MAX_CHARS)}…", titleFromPrompt(giant))
    }

    @Test
    fun theKeptTitleNeverCarriesATrailingSpace() {
        val out = titleFromPrompt("${"c".repeat(60)}  ${"d".repeat(60)}")
        assertFalse(out.dropLast(1).endsWith(" "))
        assertTrue(out.endsWith("…"))
    }
}
