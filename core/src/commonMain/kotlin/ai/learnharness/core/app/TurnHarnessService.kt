package ai.learnharness.core.app

import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.contracts.ChatKind
import ai.learnharness.core.contracts.ChatListItem
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.input.ChatInput
import ai.learnharness.core.serial.str
import ai.learnharness.core.service.ChatHandler
import ai.learnharness.core.service.Stores
import ai.learnharness.core.service.TurnHandle
import ai.learnharness.core.service.TurnResult
import ai.learnharness.core.service.TurnWireEvent
import ai.learnharness.core.service.runningTurn
import ai.learnharness.core.view.LhViewMessage
import ai.learnharness.core.view.projectView
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect

/**
 * The in-process [HarnessService] over the ported turn composition root.
 *
 * This is the Android analogue of the reference's HTTP routes: the UI calls it
 * directly, the handler runs the turn as a background object, and [send]
 * forwards the same wire events the SSE route would serialize.
 *
 * Persistence is the platform's [Stores]; no store implementation lives here.
 * Wiring (constructing [Stores], the provider registry, and the handler scope)
 * stays with the composition root.
 */
class TurnHarnessService(
    private val stores: Stores,
    private val handler: ChatHandler,
    /** Background context-compaction status for the session list. The
     *  compaction service owns that state; absent = never compacting. */
    private val compacting: (chatId: String) -> Boolean = { false },
) : HarnessService {
    override fun listSessions(): List<ChatListItem> =
        stores.chatStore.listChats().map { summary ->
            ChatListItem(
                id = summary.id,
                title = summary.title,
                createdAt = summary.createdAt,
                updatedAt = summary.updatedAt,
                kind = summary.kind,
                messageCount = summary.messageCount,
                phase = summary.phase,
                pendingQuestion = summary.pendingQuestion,
                pendingProblem = summary.pendingProblem,
                settings = summary.settings,
                busy = runningTurn(summary.id) != null,
                compacting = compacting(summary.id),
            )
        }

    override fun createSession(title: String, kind: ChatKind): ChatRecord =
        stores.chatStore.createChat(
            title,
            // ChatStore.createChat's kind is the record's wire string; teach is
            // the absent/default kind.
            if (kind == ChatKind.PRACTICE) "practice" else null,
        )

    override fun getRecord(chatId: String): ChatRecord? = stores.chatStore.getChat(chatId)

    override fun view(chatId: String): List<LhViewMessage> =
        stores.chatStore.getChat(chatId)?.let { projectView(it.messages) } ?: emptyList()

    /**
     * Run one input event and stream the turn. Cancelling the collector only
     * detaches this view (the turn keeps running); [abort] is the remote kill.
     *
     * THE ATTACH RULE (this is why a send used to produce no reply): the ported
     * handler follows the reference's HTTP contract — it STARTS the turn as a
     * background object and answers `{ok:true}` with a 200 ack. On the desktop
     * the client then opens the SSE stream for that chat; here there is no
     * second request, so `send` must itself reattach to the running turn. A 2xx
     * JSON ack therefore means "look up `runningTurn(chatId)` and drain it",
     * not "this turn is over".
     */
    override fun send(chatId: String, input: ChatInput): Flow<AgentEvent> = channelFlow {
        suspend fun pump(handle: TurnHandle) {
            handle.subscribe().collect { wire ->
                when (wire) {
                    is TurnWireEvent.Agent -> send(wire.event)
                    is TurnWireEvent.Error -> {
                        send(AgentEvent.Error(wire.errorText))
                        send(AgentEvent.TurnEnd("error"))
                    }
                    // Reattach terminal: nothing is running (or it already
                    // settled). The caller refetches durable record truth.
                    TurnWireEvent.TurnSettled -> Unit
                }
            }
        }

        when (val result = handler.handleTurn(chatId, input)) {
            is TurnResult.Stream -> pump(result.handle)
            is TurnResult.Json -> {
                if (result.status in 200..299) {
                    // The turn started in the background. Attach to it. A fast
                    // turn can settle before we look, and a steer/background
                    // input has no turn of its own — both end here, and the UI
                    // refetches the record either way.
                    val running = runningTurn(chatId)
                    if (running != null) {
                        pump(running)
                    } else {
                        send(AgentEvent.TurnEnd("end"))
                    }
                } else {
                    // Never reduce a refusal to a bare status: when the envelope
                    // has no `error` field, show the body's own words so the card
                    // names the cause instead of printing a number.
                    val words = result.body.str("error")
                        ?: result.body.toString().take(400).takeIf { it.isNotBlank() && it != "{}" }
                        ?: "Turn refused (${result.status})"
                    send(AgentEvent.Error(words))
                    send(AgentEvent.TurnEnd("error"))
                }
            }
            is TurnResult.Text -> {
                send(AgentEvent.Error(result.text))
                send(AgentEvent.TurnEnd("error"))
            }
        }
    }


    override fun abort(chatId: String) {
        handler.abort(chatId)
    }

    override fun renameSession(chatId: String, title: String) {
        stores.chatStore.renameChat(chatId, title)
    }

    /**
     * Delete the session record and its background jobs.
     *
     * PRESERVE-GRAPH semantics: the graph ledgers are left untouched, so the
     * learner's knowledge survives the session removal (graph readers treat a
     * missing chat id as an unlabeled birth session). Destructive node deletion
     * is the separate `core/graphdel` choreography and needs an explicit mode
     * from the UI.
     */
    override fun deleteSession(chatId: String) {
        stores.jobStore.deleteJobsForChat(chatId)
        stores.chatStore.deleteChat(chatId)
    }

    override fun isBusy(chatId: String): Boolean = runningTurn(chatId) != null
}
