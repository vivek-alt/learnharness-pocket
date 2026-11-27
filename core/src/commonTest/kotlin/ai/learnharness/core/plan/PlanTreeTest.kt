package ai.learnharness.core.plan

import ai.learnharness.core.agent.tools.parseMermaidPlan
import ai.learnharness.core.contracts.PlanEdge
import ai.learnharness.core.contracts.PlanNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Port of the pure groups of `reference/tests/plan-tree.test.ts`:
 * `createTree` (structure-only validation) and `parseMermaidPlan` (the
 * constrained mermaid subset). The `plan_init` execute/store group is the
 * tool+store band, and the status derivation group already lives in
 * `PlanStatusTest`.
 */
class PlanTreeTest {

    private fun n(id: String, title: String = id, summary: String? = null) = PlanNode(id = id, title = title, summary = summary)

    private fun e(from: String, to: String) = PlanEdge(from = from, to = to)

    private fun assertReject(block: () -> Unit, needle: String) {
        val error = assertFailsWith<PlanTreeError> { block() }
        assertTrue(error.message.orEmpty().contains(needle), "expected message containing `$needle`, got `${error.message}`")
    }

    // ─── createTree: pure ops ───────────────────────────────────────────────

    @Test
    fun createTreeBuildsVersionOneAndDeepCopiesItsInputs() {
        val nodes = listOf(n("a", "A"), n("b", "B"))
        val edges = listOf(e("a", "b"))
        val tree = createTree(nodes, edges)

        assertEquals(1L, tree.version)
        assertEquals(listOf("a", "b"), tree.nodes.map { it.id })
        assertEquals(listOf(e("a", "b")), tree.edges)
        // Input lists are untouched (fresh node instances in the tree).
        assertEquals(listOf(n("a", "A"), n("b", "B")), nodes)
        assertEquals(listOf(e("a", "b")), edges)
    }

    @Test
    fun createTreeRejectsDuplicateNodeIds() {
        assertReject({ createTree(listOf(n("a"), n("a")), emptyList()) }, "Duplicate node id \"a\"")
    }

    @Test
    fun createTreeRejectsEdgesWithMissingEndpoints() {
        assertReject({ createTree(listOf(n("a")), listOf(e("a", "ghost"))) }, "unknown node id \"ghost\"")
        assertReject({ createTree(listOf(n("a")), listOf(e("ghost", "a"))) }, "unknown node id \"ghost\"")
    }

    @Test
    fun createTreeRejectsSelfLoopsDuplicatesAndCycles() {
        assertReject({ createTree(listOf(n("a")), listOf(e("a", "a"))) }, "self-loop")
        assertReject({ createTree(listOf(n("a"), n("b")), listOf(e("a", "b"), e("a", "b"))) }, "already exists")
        assertReject(
            { createTree(listOf(n("a"), n("b"), n("c")), listOf(e("a", "b"), e("b", "c"), e("c", "a"))) },
            "cycle",
        )
    }

    @Test
    fun createTreeRejectsInvalidNodeShapes() {
        assertReject({ createTree(listOf(n("")), emptyList()) }, "non-empty `id`")
        assertReject({ createTree(listOf(n("a", "")), emptyList()) }, "non-empty `title`")
    }

    // ─── parseMermaidPlan: the constrained subset ───────────────────────────

    private fun parse(mermaid: String) = parseMermaidPlan(mermaid)

    @Test
    fun acceptsGraphAndFlowchartHeadersCaseInsensitivelyWithCommentsAndBlankLines() {
        for (header in listOf("graph TD", "graph td", "flowchart TB", "Flowchart td")) {
            val res = parse("$header\n%% a comment\n\n  a[Alpha]\n")
            assertTrue(res.ok, header)
            assertEquals(listOf(PlanNode(id = "a", title = "Alpha")), res.plan!!.nodes, header)
        }
    }

    @Test
    fun bareIdsFallBackToIdAsTitleAndBothLabelStylesWork() {
        val res = parse("graph TD\n  bare\n  bracket[Bracket title]\n  paren(\"Paren title\")\n")
        assertEquals(
            listOf(
                PlanNode(id = "bare", title = "bare"),
                PlanNode(id = "bracket", title = "Bracket title"),
                PlanNode(id = "paren", title = "Paren title"),
            ),
            res.plan!!.nodes,
        )
    }

    @Test
    fun edgesRegisterBareEndpointsAsNodesAndDedupeDuplicateEdges() {
        val res = parse("graph TD\n  a --> b[Bee]\n  a --> b[Bee]\n")
        assertEquals(
            listOf(PlanNode(id = "a", title = "a"), PlanNode(id = "b", title = "Bee")),
            res.plan!!.nodes,
        )
        assertEquals(listOf(e("a", "b")), res.plan!!.edges)
    }

    @Test
    fun labelsOnBothEdgeEndpointsSurviveAndForwardReferencesAreFine() {
        val res = parse("graph TD\n  downstream[Later thing] --> upstream[Earlier thing]\n")
        assertEquals(listOf(e("downstream", "upstream")), res.plan!!.edges)
        assertEquals(
            listOf(
                PlanNode(id = "downstream", title = "Later thing"),
                PlanNode(id = "upstream", title = "Earlier thing"),
            ),
            res.plan!!.nodes,
        )
    }

    @Test
    fun rejectsNonSlugIdsSelfLoopsSubgraphsMissingHeaderAndEmptyPlans() {
        // EVERY bad id reaches the slug check — the message names the id.
        assertFalse(parse("graph TD\n  Foo Bar[x]\n").ok, "id with a space")
        assertTrue(parse("graph TD\n  Foo Bar[x]\n").problems[0].contains("line 2") && parse("graph TD\n  Foo Bar[x]\n").problems[0].contains("slug"))
        assertTrue(
            parse("graph TD\n  mps.translation[x]\n").problems[0]
                .contains("node id `mps.translation` must be a lowercase slug"),
        )
        assertTrue(
            parse("graph TD\n  MPS[x]\n").problems[0].contains("node id `MPS` must be a lowercase slug"),
        )
        assertTrue(
            parse("graph TD\n  a[Alpha] --> mps.translation[Beta]\n").problems[0]
                .contains("node id `mps.translation` must be a lowercase slug"),
            "bad id inside an edge also gets the specific message",
        )
        assertFalse(parse("graph TD\n  a --> a\n").ok, "self-loop")
        assertFalse(parse("graph TD\n  subgraph cluster\n").ok, "subgraph")
        assertFalse(parse("digraph G\n  a\n").ok, "wrong header")
        assertFalse(parse("%% only a comment\n").ok, "empty plan")
    }

    @Test
    fun freeFormPassKeepsUnderscoresChainsArrowSynonymsAndQuotedTitles() {
        // Underscores are first-class slug chars.
        val us = parse("graph TD\n  mps_translation[Ribosomes build protein] --> net_balance[Net balance]\n")
        assertTrue(us.ok, "underscore ids")
        assertEquals(
            listOf(
                PlanNode(id = "mps_translation", title = "Ribosomes build protein"),
                PlanNode(id = "net_balance", title = "Net balance"),
            ),
            us.plan!!.nodes,
        )

        // The exact muscle-protein shape: quoted titles with colons, commas,
        // equals signs.
        val quoted = parse(
            "graph TD\n  mps_translation[\"MPS = ribosomes building protein\"] --> " +
                "per_meal[\"Per-meal dose: ~20-40 g saturates, excess oxidized\"]\n",
        )
        assertTrue(quoted.ok, "quoted punctuation-rich titles")
        assertEquals(
            listOf(
                PlanNode(id = "mps_translation", title = "MPS = ribosomes building protein"),
                PlanNode(id = "per_meal", title = "Per-meal dose: ~20-40 g saturates, excess oxidized"),
            ),
            quoted.plan!!.nodes,
        )

        // Chains expand to consecutive pairs.
        val chain = parse("graph TD\n  a[Alpha] --> b[Bee] --> c[See]\n")
        assertTrue(chain.ok, "chained edges")
        assertEquals(listOf(e("a", "b"), e("b", "c")), chain.plan!!.edges)

        // Arrow synonyms are the same requires-edge.
        for (arrow in listOf("==>", "-.->")) {
            val res = parse("graph TD\n  a $arrow b\n")
            assertTrue(res.ok, arrow)
            assertEquals(listOf(e("a", "b")), res.plan!!.edges, arrow)
        }

        // Any direction header (the layout is ours).
        for (header in listOf("graph LR", "flowchart RL", "graph BT")) {
            assertTrue(parse("$header\n  a --> b\n").ok, header)
        }
    }

    @Test
    fun theFirstLabelWinsWhenANodeLineRepeats() {
        val res = parse("graph TD\n  a[First label]\n  a[Second label]\n")
        assertEquals(listOf(PlanNode(id = "a", title = "First label")), res.plan!!.nodes)
    }

    @Test
    fun anEmptyPlanCarriesTheHonestExpectedHeaderMessage() {
        val res = parse("%% only a comment\n")
        assertFalse(res.ok)
        assertNotNull(res.problems.firstOrNull())
        assertTrue(res.problems.first().contains("graph TD"))
    }
}
