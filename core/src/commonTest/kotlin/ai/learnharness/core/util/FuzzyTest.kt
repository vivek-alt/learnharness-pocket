package ai.learnharness.core.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/fuzzy.test.ts` (the picker's search ranking):
 * tokens must each match some field; exact beats prefix beats buried
 * substring; whole-query contiguity in one field is a bonus.
 */
class FuzzyTest {
    private fun fields(id: String, name: String) = arrayOf("openrouter", id, name)

    @Test
    fun matchesAcrossFieldsCaseInsensitively() {
        assertNotNull(fuzzyScore("GLM", *fields("z-ai/glm-5.3-flash", "ZAI: GLM 5.3 Flash")))
        assertNotNull(fuzzyScore("flash", *fields("z-ai/glm-5.3-flash", "ZAI: GLM 5.3 Flash")))
    }

    @Test
    fun multiTokenQueriesNeedEveryTokenToMatchSomewhere() {
        assertNotNull(fuzzyScore("glm flash", *fields("z-ai/glm-5.3-flash", "ZAI: GLM 5.3 Flash")))
        assertEquals(null, fuzzyScore("glm qwen", *fields("z-ai/glm-5.3-flash", "ZAI: GLM 5.3 Flash")))
    }

    @Test
    fun ranksExactFieldEqualityAbovePrefixAboveBuriedSubstring() {
        val exact = fuzzyScore("flash", "openrouter", "flash", "other") // field === token
        val prefix = fuzzyScore("flash", "openrouter", "flash-2", "other") // field startsWith
        val buried = fuzzyScore("flash", "openrouter", "z-ai/glm-5.3-flash", "other")
        assertNotNull(exact)
        assertNotNull(prefix)
        assertNotNull(buried)
        assertTrue(exact > prefix && prefix > buried, "$exact > $prefix > $buried")
    }

    @Test
    fun rewardsWholeQueryContiguityInASingleField() {
        val split = fuzzyScore("glm flash", *fields("z-ai/glm-5.3-flash", "x")) // two fields, no contiguity
        val joined = fuzzyScore("glm 5.3", *fields("z-ai/glm-5.3-flash", "x")) // contiguous in the id
        assertNotNull(split)
        assertNotNull(joined)
        // same per-token points; joined earns the +50 contiguity bonus
        assertTrue(joined > split, "$joined > $split")
    }

    @Test
    fun emptyQueryMatchesEverythingAtScoreZero() {
        assertEquals(0, fuzzyScore("", "anything"))
        assertEquals(0, fuzzyScore("   ", "anything"))
    }
}
