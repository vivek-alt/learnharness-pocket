package ai.learnharness.core.service

import ai.learnharness.core.agent.subagents.ExtractionAbortController
import ai.learnharness.core.agent.subagents.ExtractionPhase
import ai.learnharness.core.agent.subagents.ExtractionRunKind
import ai.learnharness.core.agent.subagents.RunningExtraction
import ai.learnharness.core.agent.subagents.RunningExtractionUsage
import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.graph.coverageSlots
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeGraphStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of the `session coverage read` group of `reference/tests/graph.test.ts`
 * (the `chats.ts sessionCoverage` seam): derived uncovered counts, the newest
 * fold, and the chat-kind registry pin.
 */
class SessionCoverageTest {
    private fun teacher(id: String, text: String): LhMessage =
        LhAssistantMessage(id = id, content = listOf(LhTextBlock(text)))

    private fun run(chatId: String, kind: ExtractionRunKind, startedAt: Long): RunningExtraction =
        RunningExtraction(
            chatId = chatId,
            kind = kind,
            phase = ExtractionPhase.EXTRACTING,
            startedAt = startedAt,
            usage = RunningExtractionUsage(),
            controller = ExtractionAbortController(),
        )

    @Test
    fun oneSessionsBlockDerivesUncoveredTheNewestFoldAndHonestNulls() {
        val chats = FakeChatStore()
        val graph = FakeGraphStore()
        val chat = chats.createChat("coverage read")
        chats.saveMessages(
            chat.id,
            listOf(
                teacher("cov_t1", "tell me about coverage reads") ,
                teacher("cov_t2", "and about per-session blocks"),
                teacher("cov_t3", "a third distinct message"),
            ),
        )

        val empty = sessionCoverage(chats, graph, chat.id, statuses = { emptyList() })!!
        assertEquals(3, empty.totalMessages)
        assertEquals(0, empty.coveredCount)
        assertEquals(3, empty.uncoveredCount)
        assertEquals(0, empty.coveredTokens)
        assertTrue(empty.uncoveredTokens > 0)
        assertFalse(empty.running)
        assertNull(empty.lastFoldedAt, "no fold yet")

        // Fold the first two messages: the read derives the split + the newest
        // fold timestamp from the ledger rows.
        val slots = coverageSlots(chats.getChat(chat.id)!!.messages)
        graph.appendCoverage(
            CoverageEntry(chatId = chat.id, fp = slots[0].fp, tokens = slots[0].tokens, foldedAt = "2026-09-24T10:00:00.000Z"),
        )
        graph.appendCoverage(
            CoverageEntry(chatId = chat.id, fp = slots[1].fp, tokens = slots[1].tokens, foldedAt = "2026-09-24T11:30:00.000Z"),
        )
        // Another session's row must not leak into this read.
        graph.appendCoverage(
            CoverageEntry(chatId = "chat_other", fp = slots[2].fp, tokens = slots[2].tokens, foldedAt = "2026-09-24T23:00:00.000Z"),
        )

        val cov = sessionCoverage(chats, graph, chat.id, statuses = { emptyList() })!!
        assertEquals(3, cov.totalMessages)
        assertEquals(2, cov.coveredCount)
        assertEquals(1, cov.uncoveredCount)
        assertEquals(slots[0].tokens + slots[1].tokens, cov.coveredTokens)
        assertEquals(slots[2].tokens, cov.uncoveredTokens)
        assertEquals("2026-09-24T11:30:00.000Z", cov.lastFoldedAt, "the NEWEST fold, scoped to this session's rows")
    }

    @Test
    fun runningIsTrueOnlyForThisSessionsChatKindRun() {
        val chats = FakeChatStore()
        val graph = FakeGraphStore()
        val chat = chats.createChat("coverage running")

        val notMine = listOf(
            // a notes run for the same id is NOT this session's chat run
            run("src_notes", ExtractionRunKind.NOTES, 1),
            run("other_chat", ExtractionRunKind.CHAT, 2),
        )
        assertFalse(sessionCoverage(chats, graph, chat.id, statuses = { notMine })!!.running)

        val mine = listOf(run(chat.id, ExtractionRunKind.CHAT, 3))
        assertTrue(sessionCoverage(chats, graph, chat.id, statuses = { mine })!!.running)
    }

    @Test
    fun unknownChatIsNullTheCallerOwnsThe404() {
        assertNull(sessionCoverage(FakeChatStore(), FakeGraphStore(), "chat_never_was"))
    }
}
