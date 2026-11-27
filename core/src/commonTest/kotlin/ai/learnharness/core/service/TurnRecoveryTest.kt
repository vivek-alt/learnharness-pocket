package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.PiAgent
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.ports.ChatStore
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/turn-recovery.test.ts`: the settlement seam reports
 * a failed canonical save before the terminal, cleans up before reporting, and
 * never replaces an already-reported loop failure.
 */
class TurnRecoveryTest {
    private val model = object : LlmModel {
        override val id = "fake"
        override val provider = "fake"
        override val reasoning = false
        override val input = listOf("text")
        override val contextWindow = 10_000L
        override val maxTokens = 1_000L
        override val supportedThinkingLevels = listOf(ThinkingLevel.OFF)
        override val cost = null
    }

    private fun agent(loopFailure: Throwable? = null) = PiAgent(
        identity = PiAgent.AppIdentity("ua", "name", "url"),
        sessionId = null,
        systemPrompt = "",
        model = model,
        thinkingLevel = ThinkingLevel.OFF,
        tools = emptyList(),
        initialMessages = emptyList(),
        streamFn = StreamFunction { _, _, _, _ ->
            if (loopFailure != null) throw loopFailure
            LlmAssistantOutput(
                content = listOf(LhTextBlock("Synthetic reply")),
                stopReason = "end",
                provider = "fake",
                model = "fake",
            )
        },
        convertToLlm = { emptyList() },
    )

    private fun wire(spec: PiTurnSpec): List<TurnWireEvent> = runBlocking {
        runPiTurn(this, spec).subscribe().toList()
    }

    private fun errorCount(events: List<TurnWireEvent>) =
        events.count { it is TurnWireEvent.Error }

    @Test
    fun reportsAFailedCanonicalSaveBeforeTheTerminalAndCleansUpBeforeReporting() {
        val order = mutableListOf<String>()
        val events = wire(
            PiTurnSpec(
                agent = agent(),
                onFinish = { _, _ ->
                    order.add("save")
                    throw IllegalStateException("synthetic disk failure")
                },
                onSettleFailure = { _, _ -> order.add("cleanup") },
                onSettleError = { _ ->
                    order.add("report")
                    "The reply could not be saved."
                },
            ),
        )
        assertEquals(listOf("save", "cleanup", "report"), order)
        assertEquals(1, errorCount(events))
        val lastError = events.filterIsInstance<TurnWireEvent.Error>().single()
        assertTrue(lastError.errorText.contains("The reply could not be saved."))
    }

    @Test
    fun stillReportsSettlementFailureWhenCleanupItselfThrows() {
        val events = wire(
            PiTurnSpec(
                agent = agent(),
                onFinish = { _, _ -> throw IllegalStateException("synthetic save failure") },
                onSettleFailure = { _, _ -> throw IllegalStateException("synthetic cleanup failure") },
                onSettleError = { "The reply could not be saved." },
            ),
        )
        assertEquals(1, errorCount(events))
    }

    @Test
    fun doesNotReplaceAnAlreadyReportedLoopFailureWithASecondSettlementError() {
        var cleanups = 0
        var reportedErrorText: String? = null
        val events = wire(
            PiTurnSpec(
                agent = agent(IllegalStateException("synthetic loop failure")),
                onError = { "An error occurred." },
                onFinish = { _, _ -> throw IllegalStateException("synthetic save failure") },
                onSettleFailure = { error, reported ->
                    cleanups++
                    assertTrue(error.message.orEmpty().contains("synthetic save failure"))
                    reportedErrorText = reported
                },
            ),
        )
        assertEquals(1, cleanups)
        assertEquals(1, errorCount(events))
        assertEquals("An error occurred.", reportedErrorText)
    }

    @Test
    fun aHealthyTerminalFollowsPersistenceAndEmitsNoError() {
        var saves = 0
        val events = wire(
            PiTurnSpec(
                agent = agent(),
                onFinish = { _, _ -> saves++ },
            ),
        )
        assertEquals(1, saves)
        assertEquals(0, errorCount(events))
    }

    @Test
    fun doesNotContainACanonicalWriteFailureAsAnEmptySuccessfulPersist() {
        val store = object : ChatStore {
            override fun createChat(title: String, kind: String?): ChatRecord = error("unused")
            override fun getChat(id: String): ChatRecord? =
                ChatRecord(id = id, title = "", createdAt = "", updatedAt = "", messages = emptyList())
            override fun listChats() = error("unused")
            override fun saveMessages(id: String, messages: List<LhMessage>) =
                throw IllegalStateException("synthetic disk failure")
            override fun saveImageSnapshot(id: String, snapshotId: String, image: ai.learnharness.core.contracts.ImageSnapshot) = error("unused")
            override fun saveTree(id: String, tree: ai.learnharness.core.contracts.PlanTree) = error("unused")
            override fun appendTurnUsage(id: String, entry: ai.learnharness.core.contracts.TurnUsage) = error("unused")
            override fun appendExtractionUsage(id: String, entry: ai.learnharness.core.contracts.ExtractionRunUsage) = error("unused")
            override fun saveSettings(id: String, settings: ai.learnharness.core.contracts.ChatSettings) = error("unused")
            override fun renameChat(id: String, title: String): ChatRecord = error("unused")
            override fun deleteChat(id: String): Boolean = error("unused")
            override fun updateSideChats(
                id: String,
                update: (List<ai.learnharness.core.contracts.SideChatThread>) -> List<ai.learnharness.core.contracts.SideChatThread>,
            ) = error("unused")
        }
        val message: AgentMessage = LhAssistantMessage(
            id = "m1",
            content = listOf(LhTextBlock("Synthetic reply")),
            stopReason = "stop",
            timestamp = 1,
        )
        val error = assertFailsWith<TurnPersistenceError> {
            persistTurn(store, "fixture", 0, listOf(message), false)
        }
        assertTrue(error.message.orEmpty().contains("The reply could not be saved."))
    }
}
