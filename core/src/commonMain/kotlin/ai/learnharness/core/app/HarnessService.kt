package ai.learnharness.core.app

import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.contracts.ChatKind
import ai.learnharness.core.contracts.ChatListItem
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.input.ChatInput
import ai.learnharness.core.view.LhViewMessage
import kotlinx.coroutines.flow.Flow

/**
 * The app-facing service contract — the one seam the Compose UI codes
 * against. On the web build this is HTTP routes; on Android it is an
 * in-process service (the chat-handler + stores + providers, wired once by
 * the composition root). Kept intentionally small: sessions, the projected
 * view, one input event at a time, and streamed agent events.
 */
interface HarnessService {
    /** All sessions, newest activity first (the sidebar). */
    fun listSessions(): List<ChatListItem>

    /** Create a session; kind "practice" marks the practice agent. */
    fun createSession(title: String, kind: ChatKind = ChatKind.TEACH): ChatRecord

    /** The full durable record, or null. */
    fun getRecord(chatId: String): ChatRecord?

    /** The UI projection of the record (messages, docks, plan blocks). */
    fun view(chatId: String): List<LhViewMessage>

    /**
     * Run one input event (text/answer/continue/retry/...) for [chatId],
     * emitting streamed agent events until the turn settles. Cancelling the
     * collector aborts the turn.
     */
    fun send(chatId: String, input: ChatInput): Flow<AgentEvent>

    /** Explicitly abort the running turn (distinct from detaching the view). */
    fun abort(chatId: String)

    fun renameSession(chatId: String, title: String)

    fun deleteSession(chatId: String)

    /** True while a turn is in flight for [chatId]. */
    fun isBusy(chatId: String): Boolean
}
