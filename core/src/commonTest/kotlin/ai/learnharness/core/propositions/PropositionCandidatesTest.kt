package ai.learnharness.core.propositions

import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.ProvenancePoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/proposition-candidates.test.ts` — lexical candidate
 * retrieval only (scores rank, never decide identity).
 *
 * Deviation: `CandidateRequest.offset` is an `Int` in the Kotlin port, so the
 * reference's `Infinity` / `MAX_SAFE_INTEGER + 1` / `0.5` cases have no
 * representable value; the negative-offset rejection is pinned.
 */
class PropositionCandidatesTest {
    private fun node(
        id: String,
        name: String,
        statement: String,
        aliases: List<String> = emptyList(),
    ) = GraphNode(
        id = id,
        name = name,
        statement = statement,
        aliases = aliases,
        createdAt = "2026-01-01T00:00:00Z",
        provenance = listOf(ProvenancePoint(chatId = "source", messageId = "")),
    )

    private fun proposition(id: String, statement: String, name: String = "") =
        CandidateProposition(id = id, name = name, statement = statement, aliases = emptyList())

    @Test
    fun ranksWordOverlapRegardlessOfPhraseOrderWithNoGlobOrRegexSyntax() {
        val search = createPropositionCandidateSearch(
            listOf(
                node("specific", "Metric", "Distances obey the triangle inequality."),
                node("generic", "Triangle", "A triangle has three corners."),
            ),
        )
        assertEquals(
            listOf("specific", "generic"),
            search(proposition("p", "inequality * triangle [metric]")).map { it.node.id },
        )
    }

    @Test
    fun matchesFullWordsRatherThanNoisySubstrings() {
        val search = createPropositionCandidateSearch(
            listOf(
                node("yes", "Form", "A form consumes vectors."),
                node("no", "Information", "Transformation preserves information."),
            ),
        )
        assertEquals(listOf("yes"), search(proposition("p", "form")).map { it.node.id })
    }

    @Test
    fun normalizesUnicodeAndCaseWhileRetainingNonLatinWords() {
        val search = createPropositionCandidateSearch(
            listOf(node("n", "ＡＬＰＨＡ", "Σχήμα αβγ")),
        )
        assertEquals("n", search(proposition("p", "alpha ΑΒΓ"))[0].node.id)
    }

    @Test
    fun showsARelevantAliasWithTheCompleteCanonicalStatement() {
        val nodes = listOf(
            node(
                "n",
                "Legacy label",
                "The original assertion remains canonical.",
                listOf("An amber canoe travels upstream."),
            ),
        )
        val proposed = listOf(proposition("p", "An amber canoe travels upstream."))
        val out = propositionCandidateBatch(createPropositionCandidateSearch(nodes), proposed, listOf(CandidateRequest("p")))
        assertEquals(nodes[0].statement, out.candidates[0].statement)
        assertEquals(nodes[0].aliases, out.candidates[0].matchedAliases)
        assertEquals(listOf("source"), out.candidates[0].sessions)
    }

    @Test
    fun hintsAddVocabularyWithoutReplacingTheProposition() {
        val search = createPropositionCandidateSearch(
            listOf(node("base", "Amber", "Canoe"), node("hint", "Violet", "Kayak")),
        )
        assertEquals(
            setOf("base", "hint"),
            search(proposition("p", "amber"), listOf("violet")).map { it.node.id }.toSet(),
        )
    }

    @Test
    fun searchesTheFindingsAliasesAutomatically() {
        val proposed = proposition("p", "Other words").copy(aliases = listOf("amber canoe"))
        val hits = createPropositionCandidateSearch(listOf(node("n", "Amber", "Canoe")))(proposed)
        assertEquals("n", hits[0].node.id)
    }

    @Test
    fun deduplicatesCandidateBodiesWithinABatchWhilePreservingPerFindingReferences() {
        val nodes = listOf(node("n", "Legacy", "Original wording.", listOf("Amber canoe", "Violet kayak")))
        val out = propositionCandidateBatch(
            createPropositionCandidateSearch(nodes),
            listOf(proposition("p1", "amber canoe"), proposition("p2", "violet kayak")),
            listOf(CandidateRequest("p1"), CandidateRequest("p2")),
        )
        assertEquals(listOf(listOf("n"), listOf("n")), out.matches.map { it.candidateIds })
        assertEquals(1, out.candidates.size)
        assertEquals(listOf("Amber canoe", "Violet kayak"), out.candidates[0].matchedAliases)
    }

    @Test
    fun returnsFiveInitiallyAndExposesDeterministicNonOverlappingPages() {
        val nodes = (0 until 12).map { i ->
            node("n${i.toString().padStart(2, '0')}", "Amber", "Canoe")
        }
        val search = createPropositionCandidateSearch(nodes)
        val proposed = listOf(proposition("p", "amber"))
        val first = propositionCandidateBatch(search, proposed, listOf(CandidateRequest("p")))
        assertEquals(5, CANDIDATE_PAGE_SIZE)
        assertEquals(
            CandidateBatchMatch(
                propositionId = "p",
                candidateIds = listOf("n00", "n01", "n02", "n03", "n04"),
                offset = 0,
                totalCandidates = 12,
                hasMore = true,
                nextOffset = 5,
            ),
            first.matches[0],
        )
        val second = propositionCandidateBatch(
            search, proposed, listOf(CandidateRequest("p", offset = first.matches[0].nextOffset)),
        )
        assertEquals(listOf("n05", "n06", "n07", "n08", "n09"), second.matches[0].candidateIds)
        val third = propositionCandidateBatch(
            search, proposed, listOf(CandidateRequest("p", offset = second.matches[0].nextOffset)),
        )
        assertEquals(listOf("n10", "n11"), third.matches[0].candidateIds)
        assertFalse(third.matches[0].hasMore)
        assertNull(third.matches[0].nextOffset)
    }

    @Test
    fun repeatingARequestNeverSilentlySuppressesPreviouslyShownCandidates() {
        val search = createPropositionCandidateSearch(listOf(node("n", "Amber", "Canoe")))
        val proposed = listOf(proposition("p", "amber"))
        assertEquals(
            propositionCandidateBatch(search, proposed, listOf(CandidateRequest("p"))),
            propositionCandidateBatch(search, proposed, listOf(CandidateRequest("p"))),
        )
    }

    @Test
    fun distinguishesNoLexicalMatchesFromAnExhaustedPage() {
        val search = createPropositionCandidateSearch(listOf(node("n", "Amber", "Canoe")))
        val proposed = listOf(proposition("p", "violet"))
        assertEquals(0, propositionCandidateBatch(search, proposed, listOf(CandidateRequest("p"))).matches[0].totalCandidates)
        val beyond = propositionCandidateBatch(
            search, proposed, listOf(CandidateRequest("p", hints = listOf("amber"), offset = 10)),
        )
        assertEquals(1, beyond.matches[0].totalCandidates)
        assertFalse(beyond.matches[0].hasMore)
        assertEquals(emptyList(), beyond.candidates)
    }

    @Test
    fun handlesAnEmptyGraphAndFunctionWordOnlyQueriesHonestly() {
        assertEquals(emptyList(), createPropositionCandidateSearch(emptyList())(proposition("p", "amber")))
        assertEquals(
            emptyList(),
            createPropositionCandidateSearch(listOf(node("n", "Amber", "Canoe")))(proposition("p", "the and of")),
        )
    }

    @Test
    fun conflictingDuplicateIdsInFindingsSearchTheFirstOccurrence() {
        val search = createPropositionCandidateSearch(
            listOf(node("canoe", "Amber", "Canoe"), node("kayak", "Violet", "Kayak")),
        )
        val proposed = listOf(proposition("p1", "Amber canoe"), proposition("p1", "Violet kayak"))
        val out = propositionCandidateBatch(search, proposed, listOf(CandidateRequest("p1")))
        assertEquals(listOf("canoe"), out.matches[0].candidateIds)
        assertEquals(listOf("canoe"), out.candidates.map { it.id })
    }

    @Test
    fun rejectsUnknownIdsRepeatedIdsAndUnsafeOffsets() {
        val search = createPropositionCandidateSearch(emptyList())
        val proposed = listOf(proposition("p", "amber"))
        assertFailsWith<IllegalArgumentException> {
            propositionCandidateBatch(search, proposed, listOf(CandidateRequest("invented")))
        }
        assertFailsWith<IllegalArgumentException> {
            propositionCandidateBatch(search, proposed, listOf(CandidateRequest("p"), CandidateRequest("p")))
        }
        assertFailsWith<IllegalArgumentException> {
            propositionCandidateBatch(search, proposed, listOf(CandidateRequest("p", offset = -1)))
        }
    }

    @Test
    fun doesNotMutateInputsOrInflateScoresWithDuplicateAliases() {
        val nodes = listOf(node("n", "Legacy", "Canonical", listOf("Amber canoe", "Amber canoe")))
        val proposed = proposition("p", "amber canoe")
        val before = nodes.toString() + proposed.toString()
        val repeated = createPropositionCandidateSearch(nodes)(proposed)
        val single = createPropositionCandidateSearch(
            listOf(node("n", "Legacy", "Canonical", listOf("Amber canoe"))),
        )(proposed)
        assertEquals(single[0].score, repeated[0].score)
        assertEquals(before, nodes.toString() + proposed.toString())
        assertTrue(repeated.isNotEmpty())
    }
}
