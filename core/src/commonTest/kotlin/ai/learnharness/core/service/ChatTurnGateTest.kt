package ai.learnharness.core.service

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ProviderRegistry
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.input.TextInput
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.asStringOrNull
import ai.learnharness.core.serial.str
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.support.FakeAuthStore
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeGraphStore
import ai.learnharness.core.support.FakeJobStore
import ai.learnharness.core.support.FakeSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Port of the two pre-turn refusal groups of `reference/tests/chat-flow.test.ts`:
 * the BYOK turn gate ("no factory floor") and the provider-key-presence gate.
 *
 * Both are placement tests: the refusal must land BEFORE `beginTurn` and the
 * write-ahead persist, so a refused turn leaves no liveness flag and no
 * durable message. The reference drives `handleChatRequest`; the Kotlin port
 * drives `ChatHandler.handleTurn` and reads the same machine envelopes.
 *
 * The scripted full-lesson groups (streaming, answer continuation, steering,
 * dismiss) still need the provider/tool-schema band and are not ported here.
 */
class ChatTurnGateTest {

    private fun handler(
        chats: FakeChatStore,
        settings: UserSettings? = null,
        authVars: Map<String, String> = emptyMap(),
    ): ChatHandler {
        val stores = Stores(
            chatStore = chats,
            graphStore = FakeGraphStore(),
            jobStore = FakeJobStore(),
            settingsStore = FakeSettingsStore(settings),
            engineFactory = EngineFactory(ProviderRegistry()),
        )
        // The live key gate reads the service-runtime auth store (env-first);
        // a fresh install's empty store is the honest "no keys yet" truth.
        installServiceRuntime(stores, FakeAuthStore(authVars))
        return ChatHandler(stores, CoroutineScope(Dispatchers.Unconfined))
    }

    @Test
    fun aChatWithNoModelRefusesTheTurnWithThe503EnvelopeAndNothingLingers() {
        val chats = FakeChatStore()
        val chat = chats.createChat("Test: unconfigured chat")
        val handler = handler(chats)

        val result = runBlocking { handler.handleTurn(chat.id, TextInput("teach me the solar system")) }
        val json = result as TurnResult.Json

        assertEquals(503, json.status, "the universal turn gate refuses before beginTurn")
        assertEquals("models_not_configured", json.body.str("code"))
        assertEquals(listOf("strong"), json.body.arr("missing")?.map { it.asStringOrNull() })
        assertTrue(json.body.str("error").orEmpty().contains("No model configured"))

        // Nothing lingers: no phantom liveness, nothing durable.
        assertFalse(isTurnRunning(chat.id), "the refusal never registers a live turn")
        assertEquals(0, chats.getChat(chat.id)!!.messages.size, "no write-ahead persist before the gate")
    }

    @Test
    fun aPinnedProviderWhoseKeyIsGoneRefusesWith503ProviderKeyMissing() {
        val chats = FakeChatStore()
        val chat = chats.createChat("Test: keyless provider")
        // The chat's own model override pins the provider — the gate fires
        // BEFORE the engine build, so the fake model id never hits a catalog.
        chats.saveSettings(chat.id, ChatSettings(model = ModelPin(provider = "together", id = "no-such-model")))
        val handler = handler(chats)

        val result = runBlocking { handler.handleTurn(chat.id, TextInput("teach me something")) }
        val json = result as TurnResult.Json

        assertEquals(503, json.status, "the key-presence gate refuses before beginTurn")
        assertEquals("provider_key_missing", json.body.str("code"))
        assertEquals("together", json.body.str("provider"), "the envelope names whose key is gone")
        assertEquals(listOf("strong"), json.body.arr("slots")?.map { it.asStringOrNull() })
        val error = json.body.str("error").orEmpty()
        assertTrue(error.startsWith("No Together key is set"), "the human line names the provider")

        assertFalse(isTurnRunning(chat.id), "the refusal never registers a live turn")
        assertEquals(0, chats.getChat(chat.id)!!.messages.size, "no write-ahead persist before the gate")
    }
}
