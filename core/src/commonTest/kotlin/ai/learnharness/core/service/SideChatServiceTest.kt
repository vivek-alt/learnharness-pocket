package ai.learnharness.core.service

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ProviderConnection
import ai.learnharness.core.agent.ProviderModel
import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.ModelCallError
import ai.learnharness.core.agent.loop.NoDispatchKind
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.agent.providerRegistryOf
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.SideChatAnchor
import ai.learnharness.core.contracts.SideChatThread
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.settings.ModelSlot
import ai.learnharness.core.settings.ModelsSettings
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.sidechat.SideAskInput
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The server-side side-chat service's usage seams:
 * - a subscription dispatch refusal (`noDispatch`) must suppress the usage
 *   record, exactly like the reference's `sideUsageAdmitted`;
 * - a provider failure that carries usage still records it (with the
 *   one-hour cache-write split preserved);
 * - an admitted call still records usage.
 */
class SideChatServiceTest {

    private val anchor = SideChatAnchor(
        messageId = "m1",
        partId = "m1-t0",
        blockIndex = 0,
        blockText = "lesson passage",
    )

    private var savedSettingsStore: ai.learnharness.core.ports.SettingsStore? = null
    private var savedEngineFactory: EngineFactory? = null
    private var savedChatStore: ai.learnharness.core.ports.ChatStore? = null
    private var savedSubscriptionSeam: ((String?) -> Boolean)? = null

    @BeforeTest
    fun saveRuntime() {
        savedSettingsStore = ServiceRuntime.settingsStore
        savedEngineFactory = ServiceRuntime.engineFactory
        savedChatStore = ServiceRuntime.chatStore
        savedSubscriptionSeam = ConnectionSeams.isSubscriptionProvider
        ConnectionSeams.isSubscriptionProvider = { false }
    }

    @AfterTest
    fun restoreRuntime() {
        ServiceRuntime.settingsStore = savedSettingsStore
        ServiceRuntime.engineFactory = savedEngineFactory
        ServiceRuntime.chatStore = savedChatStore
        ConnectionSeams.isSubscriptionProvider = savedSubscriptionSeam ?: { false }
    }

    private fun chatWithThread(store: FakeChatStore): String {
        val chat = store.createChat("side fixture")
        store.updateSideChats(chat.id) {
            listOf(
                SideChatThread(
                    id = "side_1",
                    anchor = anchor,
                    open = true,
                    createdAt = "2026-01-01T00:00:00.000Z",
                ),
            )
        }
        return chat.id
    }

    private fun model() = ProviderModel(
        id = "m",
        provider = "test",
        supportedThinkingLevels = listOf(ThinkingLevel.OFF),
    )

    private fun serviceWith(store: FakeChatStore, streamFn: StreamFunction): SideChatService =
        createSideChatService(
            SideChatDeps(
                chatStore = store,
                engineFor = {
                    SideEngineResult.Ok(
                        SideEngine(
                            engine = PiEngine(model = model(), streamFn = streamFn, level = ThinkingLevel.OFF),
                        ),
                    )
                },
                instructions = { "Helper" },
                scope = CoroutineScope(Dispatchers.Unconfined),
            ),
        )

    private fun installProductionRuntime(store: FakeChatStore, streamFn: StreamFunction) {
        ServiceRuntime.settingsStore = FakeSettingsStore(
            UserSettings(
                models = ModelsSettings(
                    strong = ModelSlot(model = ModelPin(provider = "test", id = "m")),
                ),
            ),
        )
        ServiceRuntime.engineFactory = EngineFactory(
            providerRegistryOf(
                listOf(ProviderConnection(providerId = "test", streamFn = streamFn, models = listOf(model()))),
            ),
        )
        ServiceRuntime.chatStore = store
    }

    private fun answeredUsage(usage: LhUsage): StreamFunction = StreamFunction { model, _, _, _ ->
        LlmAssistantOutput(
            content = emptyList(),
            stopReason = "end",
            usage = usage,
            provider = model.provider,
            model = model.id,
            api = "test",
        )
    }

    @Test
    fun noDispatchLifecycleSuppressesTheSideUsageRecord() = runBlocking {
        val store = FakeChatStore()
        val chatId = chatWithThread(store)
        var sawLifecycle = false
        installProductionRuntime(
            store,
            StreamFunction { model, _, options, _ ->
                sawLifecycle = options.lifecycle != null
                options.lifecycle?.noDispatch(NoDispatchKind.BACKGROUND)
                LlmAssistantOutput(
                    content = emptyList(),
                    stopReason = "end",
                    usage = LhUsage(input = 10, output = 4),
                    provider = model.provider,
                    model = model.id,
                )
            },
        )
        val service = createSideChatService(
            SideChatDeps(
                chatStore = store,
                engineFor = ::productionEngineFor,
                instructions = { "Helper" },
                scope = CoroutineScope(Dispatchers.Unconfined),
            ),
        )

        val response = service.ask(chatId, SideAskInput(threadId = "side_1", text = "Why?", quotes = emptyList()))
        assertEquals(200, response.status)
        service.settled(chatId, "side_1")

        assertTrue(sawLifecycle, "the engine factory must hand the lifecycle to the stream")
        assertTrue(store.getChat(chatId)!!.turns.isEmpty(), "a refused dispatch is not billable usage")
        assertEquals(2, store.getChat(chatId)!!.sideChats[0].messages.size)
    }

    @Test
    fun anAdmittedDispatchStillRecordsSideUsage() = runBlocking {
        val store = FakeChatStore()
        val chatId = chatWithThread(store)
        installProductionRuntime(store, answeredUsage(LhUsage(input = 10, output = 4)))
        val service = createSideChatService(
            SideChatDeps(
                chatStore = store,
                engineFor = ::productionEngineFor,
                instructions = { "Helper" },
                scope = CoroutineScope(Dispatchers.Unconfined),
            ),
        )

        service.ask(chatId, SideAskInput(threadId = "side_1", text = "Why?", quotes = emptyList()))
        service.settled(chatId, "side_1")

        val turns = store.getChat(chatId)!!.turns
        assertEquals(1, turns.size)
        assertEquals(10L, turns[0].steps[0].inputTokens)
        assertEquals(4L, turns[0].steps[0].outputTokens)
    }

    @Test
    fun aFailedCallKeepsProviderUsageTextAndTheOneHourSplit() = runBlocking {
        val store = FakeChatStore()
        val chatId = chatWithThread(store)
        val service = serviceWith(
            store,
            StreamFunction { _, _, _, _ ->
                throw ModelCallError(
                    message = "provider exploded",
                    usage = LhUsage(input = 9, output = 4, cacheRead = 1, cacheWrite = 6, cacheWrite1h = 2),
                    partialText = "Partial answer",
                    api = "openai-compatible",
                )
            },
        )

        service.ask(chatId, SideAskInput(threadId = "side_1", text = "Why?", quotes = emptyList()))
        service.settled(chatId, "side_1")

        val record = store.getChat(chatId)!!
        val answer = record.sideChats[0].messages.last()
        assertEquals("assistant", answer.role)
        assertEquals("provider exploded", answer.error)
        assertEquals("Partial answer", answer.text)
        assertEquals(1, record.turns.size)
        val step = record.turns[0].steps[0]
        assertEquals(9L, step.inputTokens)
        assertEquals(4L, step.outputTokens)
        assertEquals(6L, step.cacheWriteTokens)
        assertEquals(2L, step.cacheWrite1hTokens)
    }

    @Test
    fun aSuccessfulCallAlsoCarriesTheOneHourSplit() = runBlocking {
        val store = FakeChatStore()
        val chatId = chatWithThread(store)
        val service = serviceWith(
            store,
            answeredUsage(LhUsage(input = 3, output = 2, cacheWrite = 5, cacheWrite1h = 1)),
        )

        service.ask(chatId, SideAskInput(threadId = "side_1", text = "Why?", quotes = emptyList()))
        service.settled(chatId, "side_1")

        val step = store.getChat(chatId)!!.turns.single().steps.single()
        assertNotNull(step.cacheWrite1hTokens)
        assertEquals(5L, step.cacheWriteTokens)
        assertEquals(1L, step.cacheWrite1hTokens)
    }
}
