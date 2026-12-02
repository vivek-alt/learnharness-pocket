package ai.learnharness.core.service

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ProviderModel
import ai.learnharness.core.agent.ProviderRegistry
import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.app.TurnHarnessService
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.input.TextInput
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.settings.ModelSlot
import ai.learnharness.core.settings.ModelsSettings
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.support.FakeAuthStore
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeGraphStore
import ai.learnharness.core.support.FakeJobStore
import ai.learnharness.core.support.FakeSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The whole turn, end to end, WITHOUT a device — through [TurnHarnessService],
 * which is exactly what the UI calls.
 *
 * This test exists because "I send a message and nothing comes back" shipped
 * once: the ported handler follows the desktop's HTTP contract (start the turn
 * in the background, answer `{ok:true}`), and the in-process service treated
 * that ack as "turn over" instead of attaching to `runningTurn(chatId)`.
 *
 * The pipeline is the real one — Stores, ChatHandler, the ported agent loop,
 * the tool registry, the composed prompts — and only the model transport is a
 * scripted [StreamFunction].
 */
class TurnEndToEndTest {

    private fun scripted(registry: ProviderRegistry, text: String = "The sky is blue.") {
        registry.registerModel(ProviderModel(id = "fake-model", provider = "fake"))
        registry.registerProvider(
            "fake",
            StreamFunction { model, _, _, onDelta ->
                onDelta(text)
                LlmAssistantOutput(
                    content = listOf(LhTextBlock(text = text)),
                    stopReason = "end",
                    provider = model.provider,
                    model = model.id,
                )
            },
        )
    }

    private fun service(
        chats: FakeChatStore,
        settings: UserSettings,
        registry: ProviderRegistry,
    ): TurnHarnessService {
        val stores = Stores(
            chatStore = chats,
            graphStore = FakeGraphStore(),
            jobStore = FakeJobStore(),
            settingsStore = FakeSettingsStore(settings),
            engineFactory = EngineFactory(registry),
        )
        installServiceRuntime(stores, FakeAuthStore(emptyMap()))
        // Unconfined: the turn must not depend on a real dispatcher to progress.
        return TurnHarnessService(stores, ChatHandler(stores, CoroutineScope(Dispatchers.Unconfined)))
    }

    private suspend fun collectText(
        service: TurnHarnessService,
        chatId: String,
    ): Pair<String, List<AgentEvent>> {
        val events = mutableListOf<AgentEvent>()
        withTimeout(30_000) {
            service.send(chatId, TextInput("why is the sky blue?")).collect { events += it }
        }
        val text = events.filterIsInstance<AgentEvent.MessageEnd>()
            .flatMap { (it.message as? LhAssistantMessage)?.content.orEmpty() }
            .filterIsInstance<LhTextBlock>()
            .joinToString("") { it.text }
        return text to events
    }

    @Test
    fun aTextTurnActuallyStreamsAReply() = runBlocking {
        val chats = FakeChatStore()
        val chat = chats.createChat("E2E")
        val registry = ProviderRegistry().apply { scripted(this) }
        val settings = UserSettings(
            models = ModelsSettings(strong = ModelSlot(model = ModelPin(provider = "fake", id = "fake-model"))),
        )
        val service = service(chats, settings, registry)

        val (text, events) = collectText(service, chat.id)

        assertTrue(
            events.none { it is AgentEvent.Error },
            "no error events: ${events.filterIsInstance<AgentEvent.Error>().map { it.message }}",
        )
        assertTrue(events.any { it is AgentEvent.TurnEnd }, "the turn must settle")
        assertEquals("The sky is blue.", text, "the reply must reach the view")
        assertTrue(
            events.filterIsInstance<AgentEvent.MessageUpdate>().isNotEmpty(),
            "the reply must STREAM — the UI renders deltas, not only the final message",
        )

        // Durable truth: the record the UI re-reads holds both messages.
        val record = chats.getChat(chat.id)!!
        assertEquals(2, record.messages.size, "one user turn, one assistant reply")
        assertTrue(record.messages.last() is LhAssistantMessage)
    }

    @Test
    fun aSecondTurnContinuesTheSameConversation() = runBlocking {
        val chats = FakeChatStore()
        val chat = chats.createChat("E2E twice")
        val registry = ProviderRegistry().apply { scripted(this) }
        val settings = UserSettings(
            models = ModelsSettings(strong = ModelSlot(model = ModelPin(provider = "fake", id = "fake-model"))),
        )
        val service = service(chats, settings, registry)

        collectText(service, chat.id)
        val (second, events) = collectText(service, chat.id)

        assertEquals("The sky is blue.", second)
        assertTrue(events.none { it is AgentEvent.Error })
        assertEquals(4, chats.getChat(chat.id)!!.messages.size, "two exchanges are four messages")
    }

    @Test
    fun theChatsOwnModelOverrideWinsOverTheStrongSlot() = runBlocking {
        val chats = FakeChatStore()
        val chat = chats.createChat("E2E override")
        chats.saveSettings(chat.id, ChatSettings(model = ModelPin(provider = "fake", id = "fake-model")))
        val registry = ProviderRegistry().apply { scripted(this, text = "override reply") }
        val settings = UserSettings(
            models = ModelsSettings(strong = ModelSlot(model = ModelPin(provider = "fake", id = "other-model"))),
        )
        val service = service(chats, settings, registry)

        val (text, _) = collectText(service, chat.id)

        assertEquals("override reply", text)
    }
}
