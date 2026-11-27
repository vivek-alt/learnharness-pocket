package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.ToolResult
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.ChatSummary
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.ProvenancePoint
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.CreateJobInit
import ai.learnharness.core.ports.JobPatch
import ai.learnharness.core.ports.JobStore
import ai.learnharness.core.propositions.CandidateProposition
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeGraphStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/graph-tools.test.ts`.
 *
 * THE PROBER'S GRAPH TOOLS (wave 7; understanding levels removed
 * 2026-09-27) — pinned behaviors:
 * 1. REGISTRATION: the factory registers list_sessions/list_propositions
 *    on the prober ONLY when the composition root passes a graphStore
 *    (the graphToolsEnabled gate lives server-side; absent store = closed
 *    gate — the factory must not reach for settings itself).
 * 2. OUTPUT: names only — the owner ruling bars statement text and session
 *    contents from the prober's view of the map.
 * 3. HONESTY: empty graph, unknown session id — the tools answer in
 *    their own voice, never throw, never guess.
 *
 * The reference's object-literal fakes become [FakeGraphStore] +
 * [FakeChatStore]; the chat fixtures are summaries the graph derivation
 * reads (a fixed-id subclass pins the reference's ids/timestamps).
 */
class GraphToolsTest {
    // ─── fixtures ────────────────────────────────────────────────────────────

    private fun pt(chatId: String, messageId: String = "m1") = ProvenancePoint(chatId = chatId, messageId = messageId)

    private fun node(
        id: String,
        name: String,
        provenance: List<ProvenancePoint>,
    ): GraphNode = GraphNode(
        id = id,
        name = name,
        statement = "statement of $name", // must NEVER leak into tool output
        aliases = emptyList(),
        createdAt = "2026-09-23T00:00:00.000Z",
        provenance = provenance,
    )

    /** The reference fake's fixed-id chat list: the graph derivation only
     *  reads `listChats`/`getChat`, so delegation keeps the rest of the port. */
    private class FixedChatStore(
        private val summaries: List<ChatSummary>,
    ) : ChatStore by FakeChatStore() {
        override fun listChats(): List<ChatSummary> = summaries

        override fun getChat(id: String): ChatRecord? =
            summaries.firstOrNull { it.id == id }?.let { s ->
                ChatRecord(id = s.id, title = s.title, createdAt = s.createdAt, updatedAt = s.updatedAt)
            }
    }

    private fun fakeStores(
        nodes: List<GraphNode>,
        chats: List<ChatSummary> = emptyList(),
    ): Pair<ChatStore, FakeGraphStore> {
        val graphStore = FakeGraphStore().apply { nodeLines.addAll(nodes) }
        return FixedChatStore(chats) to graphStore
    }

    private object StubJobStore : JobStore {
        override fun createJob(init: CreateJobInit): JobRecord = error("no job creation in graph-tool tests")
        override fun getJob(id: String): JobRecord? = null
        override fun updateJob(id: String, patch: JobPatch): JobRecord? = null
        override fun listJobs(chatId: String): List<JobRecord> = emptyList()
        override fun findJobByToolCallId(chatId: String, toolCallId: String): JobRecord? = null
        override fun deleteJobsForChat(chatId: String): Int = 0
    }

    private fun baseCtx(chatStore: ChatStore, graphStore: FakeGraphStore?): ProberToolContext =
        object : ProberToolContext {
            override val chatId: String = "c1"
            override val chatStore: ChatStore = chatStore
            override val deliver: (SteerMessage) -> Unit = {}
            override val jobStore: JobStore = StubJobStore
            override val spawn: (JobRecord, JsonElement) -> Unit = { _, _ -> }
            override val searchAvailable: (() -> Boolean)? = null
            override val graphStore: FakeGraphStore? = graphStore
        }

    private fun graphCtx(chatStore: ChatStore, graphStore: FakeGraphStore): GraphToolContext =
        object : GraphToolContext {
            override val chatStore: ChatStore = chatStore
            override val graphStore: FakeGraphStore = graphStore
        }

    /** The string a string-returning tool body carries in `details`. */
    private fun ToolResult.detailsText(): String = (details as JsonPrimitive).content

    private suspend fun call(tools: Map<String, AgentTool<*>>, name: String, input: JsonElement): ToolResult =
        tools.getValue(name).execute("tc", input)

    private fun emptyInput(): JsonElement = buildJsonObject { }

    // ─── registration (the factory gate) ────────────────────────────────────

    @Test
    fun noGraphStoreInTheContextTheToolsAreAbsentGateDecidedServerSide() {
        val (chatStore, _) = fakeStores(emptyList())
        val tools = createProberTools(baseCtx(chatStore, null))
        assertEquals(false, "list_sessions" in tools)
        assertEquals(false, "list_propositions" in tools)
    }

    @Test
    fun graphStorePresentListSessionsAndListPropositionsJoinTheRegistryBesideTheUsualSet() {
        val (chatStore, graphStore) = fakeStores(listOf(node("n1", "Water cycle", listOf(pt("c1")))))
        val tools = createProberTools(baseCtx(chatStore, graphStore))
        // The standing set (fix wave 2026-09-20: research + pdf are
        // phase-omnipresent) plus the two graph-map readers.
        assertEquals(
            listOf(
                "ask_user_question",
                "find",
                "grep",
                "list_propositions",
                "list_sessions",
                "ls",
                "pdf",
                "probe",
                "probe_done",
                "read",
                "research",
            ),
            tools.keys.sorted(),
        )
    }

    // ─── output shape + the no-prose rule ──────────────────────────────────

    @Test
    fun listSessionsNamesKindsCountsDatesIdsInTheProbersVoiceNoStatements() = runBlocking {
        val (chatStore, graphStore) = fakeStores(
            listOf(
                node("n1", "Water cycle", listOf(pt("c1"))),
                node("n2", "Evaporation", listOf(pt("c1"))),
                node("n3", "Nietzsche", listOf(pt("c-file"))),
            ),
            listOf(
                ChatSummary(
                    id = "c1",
                    title = "First lesson",
                    createdAt = "2026-09-20T10:00:00.000Z",
                    updatedAt = "2026-09-21T10:00:00.000Z",
                ),
            ),
        )
        val tools = createProberTools(baseCtx(chatStore, graphStore))
        val out = call(tools, "list_sessions", emptyInput()).detailsText()
        assertTrue(
            Regex("2 session\\(s\\) in the knowledge graph, most recent first:").containsMatchIn(out),
            out,
        )
        // The chat: name, kind, born count, dates, id — the full resume.
        assertTrue(
            Regex(
                "First lesson \\(chat, 2 propositions, born 2026-09-20T10:00:00.000Z, " +
                    "last active 2026-09-21T10:00:00.000Z\\) — id: c1",
            ).containsMatchIn(out),
            out,
        )
        // The unrecorded birth session falls back honestly: the id, no fake date.
        assertTrue(Regex("c-file \\(file, 1 proposition, born unknown date\\) — id: c-file").containsMatchIn(out), out)
        // The owner ruling: the map's prose never reaches the prober.
        assertFalse(out.contains("statement of"))
    }

    @Test
    fun anEmptyGraphGetsAnHonestAnswerNotAnEmptyStringOrAThrow() = runBlocking {
        val (chatStore, graphStore) = fakeStores(emptyList())
        val tools = createProberTools(baseCtx(chatStore, graphStore))
        val out = call(tools, "list_sessions", emptyInput()).detailsText()
        assertEquals("The knowledge graph is empty — no session has contributed propositions yet.", out)
    }

    @Test
    fun listPropositionsNamesOnlyWhatTheSessionCoveredNoLevelsNoDating() = runBlocking {
        val (chatStore, graphStore) = fakeStores(
            listOf(
                node("n1", "Water cycle", listOf(pt("c1"))),
                node("n2", "Evaporation", listOf(pt("c1"))),
            ),
        )
        val tools = createProberTools(baseCtx(chatStore, graphStore))
        val out = call(tools, "list_propositions", buildJsonObject { put("session", "c1") }).detailsText()
        assertTrue(Regex("2 proposition\\(s\\) covered in this session:").containsMatchIn(out), out)
        assertTrue(Regex("- Water cycle").containsMatchIn(out), out)
        assertTrue(Regex("- Evaporation").containsMatchIn(out), out)
        // The owner ruling: no levels, no dating, never the statement text.
        assertFalse(out.contains("as of"))
        assertFalse(out.contains("solid"))
        assertFalse(out.contains("statement of"))
    }

    @Test
    fun noEvaluationMachineryAtAllTheCoveredListIsTheWholeOutput() = runBlocking {
        val (chatStore, graphStore) = fakeStores(listOf(node("n1", "Water cycle", listOf(pt("c1")))))
        val tools = createProberTools(baseCtx(chatStore, graphStore))
        val out = call(tools, "list_propositions", buildJsonObject { put("session", "c1") }).detailsText()
        assertTrue(Regex("- Water cycle").containsMatchIn(out), out)
        assertFalse(out.contains("never evaluated"))
    }

    @Test
    fun anUnknownSessionIdHonestRedirectNotAThrow() = runBlocking {
        val (chatStore, graphStore) = fakeStores(listOf(node("n1", "Water cycle", listOf(pt("c1")))))
        val tools = createProberTools(baseCtx(chatStore, graphStore))
        val out = call(tools, "list_propositions", buildJsonObject { put("session", "no-such") }).detailsText()
        assertEquals(
            "No propositions born in session \"no-such\". Call list_sessions for the current ids.",
            out,
        )
    }

    // ─── the auditor's toolset (2026-09-27 relink) ─────────────────────────

    private fun auditorNodes(): List<GraphNode> = listOf(
        node("n1", "Will to power", listOf(pt("c1"))).copy(
            statement = "The will to power is Nietzsche's central drive.",
            aliases = listOf("power drive"),
        ),
        node("n2", "Eternal recurrence", listOf(pt("c1"))).copy(
            statement = "Eternal recurrence is the thought experiment of living again.",
            aliases = emptyList(),
        ),
    )

    private fun finding(id: String, name: String, statement: String): CandidateProposition =
        CandidateProposition(id = id, name = name, statement = statement, aliases = emptyList())

    private fun lookup(id: String, hints: List<String>? = null, cursor: String? = null): JsonObject =
        buildJsonObject {
            put("id", id)
            if (hints != null) putJsonArray("hints") { for (hint in hints) add(hint) }
            if (cursor != null) put("cursor", cursor)
        }

    private fun lookupInput(vararg lookups: JsonObject): JsonObject = buildJsonObject {
        putJsonArray("propositions") { for (entry in lookups) add(entry) }
    }

    private fun batch(result: ToolResult): AuditorCandidateBatch =
        CoreJson.json.decodeFromJsonElement(AuditorCandidateBatch.serializer(), result.details!!)

    @Test
    fun findCandidatesUsesTheActualFindingsAndReturnsFullDeduplicatedStatementsAliasesAndSourcePointers() = runBlocking {
        val nodes = auditorNodes()
        val (chatStore, graphStore) = fakeStores(nodes)
        val review = prepareAuditorReview(
            graphCtx(chatStore, graphStore),
            listOf(
                finding("p1", "Power drive", "power drive"),
                finding("p2", "Power", "Nietzsche's central drive"),
            ),
        )
        val tools = review.tools
        assertEquals(false, "find" in tools, "the auditor's glob interface is replaced; the prober remains separate")
        val result = call(
            tools,
            "find_candidates",
            lookupInput(lookup("p1"), lookup("p2")),
        )
        val out = result.details as JsonObject
        assertEquals(batch(result), review.initialCandidates, "the initial page is prepared without any model call")
        // No lexical totals, offsets or hasMore become a coverage challenge.
        val matches = out.getValue("matches").jsonArray
        val firstMatch = matches[0].jsonObject
        assertEquals(listOf("propositionId", "candidateIds", "nextCursor"), firstMatch.keys.toList())
        val outBatch = batch(result)
        assertEquals(listOf(listOf("n1"), listOf("n1")), outBatch.matches.map { it.candidateIds })
        assertEquals(1, outBatch.candidates.size)
        assertEquals(nodes[0].statement, outBatch.candidates[0].statement)
        assertEquals(listOf("c1"), outBatch.candidates[0].sessions)
        assertTrue(outBatch.candidates[0].matchedAliases.contains("power drive"))
        // The model receives the structured result, not just record metadata.
        assertEquals(1, result.content.size)
        val text = (result.content[0] as LhTextBlock).text
        assertEquals(out.toString(), text, "the content text is the same JSON.stringify(out) payload")
        val repeat = call(tools, "find_candidates", lookupInput(lookup("p1"), lookup("p2")))
        assertEquals(out, repeat.details, "there is no hidden cross-call suppression")
    }

    @Test
    fun aCandidateToolInstanceNeverReusesAnotherAuditsGraphOrFindings() = runBlocking {
        val (chatStore, graphStore) = fakeStores(auditorNodes())
        val first = prepareAuditorReview(
            graphCtx(chatStore, graphStore),
            listOf(finding("p1", "Recurrence", "living again")),
        ).tools
        val (emptyChats, emptyGraph) = fakeStores(emptyList())
        val second = prepareAuditorReview(
            graphCtx(emptyChats, emptyGraph),
            listOf(finding("p2", "Recurrence", "living again")),
        ).tools
        val one = batch(call(first, "find_candidates", lookupInput(lookup("p1"))))
        val two = batch(call(second, "find_candidates", lookupInput(lookup("p2"))))
        assertEquals("n2", one.candidates[0].id)
        assertEquals(emptyList(), two.candidates)
        assertFailsWith<IllegalArgumentException> {
            call(second, "find_candidates", lookupInput(lookup("p1")))
        }.let { assertTrue(it.message.orEmpty().contains("Unknown proposition id"), it.message) }
    }

    @Test
    fun continuationsRetainTheirExactQueryFreshHintsAlwaysStartAtTheFirstPage() = runBlocking {
        val graph = (0 until 7).map { i ->
            node("n$i", "Amber", listOf(pt("c1"))).copy(statement = "Amber canoe", aliases = emptyList())
        } + node("violet", "Other", listOf(pt("c1"))).copy(statement = "Violet kayak", aliases = emptyList())
        val findings = listOf(finding("p", "Amber", "Amber canoe"))
        val (graphChats, graphStore) = fakeStores(graph)
        val review = prepareAuditorReview(graphCtx(graphChats, graphStore), findings)
        val cursor = assertNotNull(review.initialCandidates.matches[0].nextCursor)
        val tool = review.tools.getValue("find_candidates")

        val next = batch(tool.execute("next", lookupInput(lookup("p", cursor = cursor))))
        assertEquals(listOf("n5", "n6"), next.matches[0].candidateIds)
        assertNull(next.matches[0].nextCursor)
        assertFailsWith<IllegalArgumentException> {
            tool.execute("mixed", lookupInput(lookup("p", hints = listOf("violet kayak"), cursor = cursor)))
        }.let { assertTrue(it.message.orEmpty().contains("Omit hints"), it.message) }

        val fresh = batch(tool.execute("fresh", lookupInput(lookup("p", hints = listOf("violet kayak")))))
        assertTrue(
            fresh.matches[0].candidateIds.contains("violet"),
            "new wording cannot accidentally skip its first page",
        )
        assertEquals(
            next,
            batch(tool.execute("repeat", lookupInput(lookup("p", cursor = cursor)))),
        )
        assertEquals(
            review.initialCandidates,
            batch(tool.execute("first-again", lookupInput(lookup("p")))),
        )
        val (otherChats, otherStore) = fakeStores(graph)
        val other = prepareAuditorReview(graphCtx(otherChats, otherStore), findings)
        assertFailsWith<IllegalArgumentException> {
            other.tools.getValue("find_candidates")
                .execute("foreign", lookupInput(lookup("p", cursor = cursor)))
        }.let { assertTrue(it.message.orEmpty().contains("Unknown cursor"), it.message) }
    }

    @Test
    fun aContinuationCannotBeUsedForAnotherFinding() = runBlocking {
        val graph = (0 until 6).map { i ->
            node("n$i", "Amber", listOf(pt("c1"))).copy(statement = "Amber canoe", aliases = emptyList())
        }
        val (chatStore, graphStore) = fakeStores(graph)
        val review = prepareAuditorReview(
            graphCtx(chatStore, graphStore),
            listOf(
                finding("p1", "Amber", "Amber canoe"),
                finding("p2", "Amber", "Amber canoe"),
            ),
        )
        val cursor = assertNotNull(review.initialCandidates.matches[0].nextCursor)
        assertFailsWith<IllegalArgumentException> {
            review.tools.getValue("find_candidates")
                .execute("wrong-id", lookupInput(lookup("p2", cursor = cursor)))
        }.let { assertTrue(it.message.orEmpty().contains("Unknown cursor"), it.message) }
    }

    @Test
    fun initialPreparationDeduplicatesFindingIdsWithTheMergersFirstOccurrenceMeaning() {
        val (chatStore, graphStore) = fakeStores(auditorNodes())
        val review = prepareAuditorReview(
            graphCtx(chatStore, graphStore),
            listOf(
                finding("p1", "Power", "power drive"),
                finding("p1", "Recurrence", "living again"),
            ),
        )
        assertEquals(1, review.initialCandidates.matches.size)
        assertEquals(listOf("n1"), review.initialCandidates.matches[0].candidateIds)
    }

    @Test
    fun listSessionsNamesKindsCountsIdsNoTimestampsIdentityWorkNeedsContentNotChronology() = runBlocking {
        val (chatStore, graphStore) = fakeStores(
            auditorNodes(),
            listOf(
                ChatSummary(
                    id = "c1",
                    title = "Nietzsche seminar",
                    createdAt = "2026-09-20T10:00:00.000Z",
                    updatedAt = "2026-09-21T10:00:00.000Z",
                ),
            ),
        )
        val tools = prepareAuditorReview(graphCtx(chatStore, graphStore)).tools
        val out = call(tools, "list_sessions", emptyInput()).detailsText()
        assertTrue(Regex("1 session\\(s\\):").containsMatchIn(out), out)
        assertTrue(Regex("Nietzsche seminar \\(chat, 2 propositions\\) — id: c1").containsMatchIn(out), out)
        assertFalse(out.contains("2026-09-20"), "no dates in the auditor's view")
    }

    @Test
    fun listPropositionsFullStatementTextIdentityWorkNoDates() = runBlocking {
        val (chatStore, graphStore) = fakeStores(auditorNodes())
        val tools = prepareAuditorReview(graphCtx(chatStore, graphStore)).tools
        val out = call(tools, "list_propositions", buildJsonObject { put("session", "c1") }).detailsText()
        assertTrue(Regex("2 proposition\\(s\\) born in this session:").containsMatchIn(out), out)
        assertTrue(Regex("- n1 :: Will to power").containsMatchIn(out), out)
        assertTrue(Regex("statement: The will to power is Nietzsche's central drive\\.").containsMatchIn(out), out)
        assertFalse(out.contains("2026-09"), "no dates in the auditor's view")
        val miss = call(tools, "list_propositions", buildJsonObject { put("session", "no-such") }).detailsText()
        assertEquals(
            "No propositions born in session \"no-such\". Call list_sessions for the current ids.",
            miss,
        )
    }
}
