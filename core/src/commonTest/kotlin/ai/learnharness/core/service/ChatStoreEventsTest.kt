package ai.learnharness.core.service

import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ExtractionRunUsage
import ai.learnharness.core.contracts.ExtractionStageUsage
import ai.learnharness.core.contracts.ExtractionStages
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.contracts.TurnUsage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.support.FakeChatStore
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * CHAT STORE EVENT PINS (push-architecture S6, 2026-10-02): the sidebar's
 * 2.5s poll died — list truth now rides chats-changed. The store's law:
 * list-SHAPE writes (create/rename/delete) announce post-write; content
 * writes (messages/usage/settings/tree) are DELIBERATELY silent — the
 * silence law is pinned here so it reads as law, not oversight.
 *
 * Port of `reference/tests/chat-store-events.test.ts`.
 *
 * TEST ADAPTATION (RECONCILIATION "Server service band"; `android/data`
 * README §7): the ported data-module store deliberately carries no event bus —
 * emitting is the composition root's concern — so there is no production
 * store here to observe. [EventingChatStore] wraps [FakeChatStore] with the
 * reference store's post-write emissions verbatim (create/rename always,
 * delete only on a real removal) so the silence law stays executable. Replace
 * the wrapper with the real adapter when the data layer gains the bus.
 */
class ChatStoreEventsTest {

    /**
     * The reference `src/store/chats.ts` announcement points: post-write on
     * list-SHAPE mutations only.
     */
    private class EventingChatStore(
        private val inner: FakeChatStore = FakeChatStore(),
    ) : ChatStore by inner {
        override fun createChat(title: String, kind: String?): ChatRecord {
            val record = inner.createChat(title, kind)
            emit("chats-changed")
            return record
        }

        override fun renameChat(id: String, title: String): ChatRecord {
            val record = inner.renameChat(id, title)
            emit("chats-changed")
            return record
        }

        override fun deleteChat(id: String): Boolean {
            val removed = inner.deleteChat(id)
            if (removed) emit("chats-changed") // only a real removal — the present-entry law
            return removed
        }
    }

    private val chatStore = EventingChatStore()

    @Test
    fun createChatRenameChatDeleteChatEachAnnounceChatsChanged() {
        var announces = 0
        val off = subscribe { event ->
            if (event.type == "chats-changed") announces++
        }
        try {
            val chat = chatStore.createChat("Store events fixture")
            assertEquals(1, announces, "create announces post-write")

            chatStore.renameChat(chat.id, "Renamed")
            assertEquals(2, announces, "rename announces (a list-shape write)")

            assertTrue(chatStore.deleteChat(chat.id))
            assertEquals(3, announces, "a real delete announces")
        } finally {
            off()
        }
    }

    @Test
    fun deleteChatOnAMissingIdStaysSilent() {
        var announces = 0
        val off = subscribe { event ->
            if (event.type == "chats-changed") announces++
        }
        try {
            assertEquals(false, chatStore.deleteChat("chat_never_existed"))
            assertEquals(0, announces, "nothing was written — nothing announced")
        } finally {
            off()
        }
    }

    @Test
    fun contentWritesAreDeliberatelySilentTheLaw() {
        val chat = chatStore.createChat("Silent content fixture")
        var announces = 0
        val off = subscribe { event ->
            if (event.type == "chats-changed") announces++
        }
        try {
            // saveMessages: fires per turn-persist — would spam the bus during
            // turns; its list-visible effects arrive via turn-started/settled.
            chatStore.saveMessages(
                chat.id,
                listOf(LhUserMessage(id = "m1", content = JsonPrimitive("hello"), timestamp = 1)),
            )
            // usage appends + settings + tree: record CONTENT, not list shape.
            chatStore.appendTurnUsage(
                chat.id,
                TurnUsage(
                    id = "t1",
                    messageId = "m1",
                    at = "2026-10-02T00:00:00.000Z",
                    model = "x:y",
                    steps = emptyList(),
                ),
            )
            chatStore.appendExtractionUsage(
                chat.id,
                ExtractionRunUsage(
                    startedAt = 1,
                    at = "2026-10-02T00:00:00.000Z",
                    durationMs = 1,
                    stages = ExtractionStages(
                        extractor = ExtractionStageUsage(model = "x:y", steps = emptyList()),
                        auditor = ExtractionStageUsage(model = "x:y", steps = emptyList()),
                    ),
                ),
            )
            chatStore.saveSettings(chat.id, ChatSettings())
            chatStore.saveTree(chat.id, PlanTree(nodes = emptyList(), edges = emptyList(), version = 1))

            assertEquals(0, announces, "the silence law: content writes never announce")
        } finally {
            off()
            chatStore.deleteChat(chat.id)
        }
    }
}
