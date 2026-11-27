package ai.learnharness.core.service

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.JobStore
import ai.learnharness.core.ports.PromptOverrideStore
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.settings.EffectiveSettings
import ai.learnharness.core.settings.resolveSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement

/**
 * THE NOTIFICATION CHANNEL + the shared in-process service runtime.
 *
 * Port of src/core/events.ts and src/server/events-stream.ts. The Android
 * build has no Next route entries, so `globalThis` module-sharing is replaced
 * by process-wide Kotlin objects (one per class loader) — the same singleton
 * semantics the reference gets from globalThis. There is no durable replay
 * log: a reconnect resyncs by fetching truth, exactly as the reference
 * documents.
 *
 * `ServiceRuntime` is the composition-root seam the HTTP route layer would
 * have supplied implicitly: stores, the engine factory, and the coroutine
 * scope fire-and-forget service work runs on. It is installed once by the
 * platform; core NEVER imports an adapter.
 */

// ─── server events (src/core/events.ts) ─────────────────────────────────────

/**
 * One notification: a type plus its tiny payload. Consumers fetch
 * authoritative state after a notification.
 *
 * The reference splits the payload by event type; the Kotlin port keeps a
 * JSON payload object because event names cross the in-process boundary as
 * strings (the same erasure the SSE wire performs).
 */
data class ServerEvent(
    val type: String,
    val payload: JsonObject = JsonObject(emptyMap()),
) {
    /** The SSE frame dialect: `event: <type>` + one JSON payload line. */
    fun toFrame(): String = "event: $type\ndata: $payload\n\n"
}

typealias ServerEventListener = (ServerEvent) -> Unit

/** The vocabulary's runtime names — the single source of truth for what the
 *  channel can carry (mirrors SERVER_EVENT_TYPES). */
val SERVER_EVENT_TYPES: List<String> = listOf(
    "turn-started",
    "turn-settled",
    "jobs-changed",
    "activity-changed",
    "chats-changed",
    "sources-changed",
    "subscriptions-changed",
    "record-changed",
    "compaction-changed",
    "side-chats-changed",
    "plugins-changed",
    "plugin-message",
)

/**
 * The shared listener set — process-wide so every layer sees ONE bus.
 * Ephemeral by design: a process restart drops the listeners with their
 * connections; emitters never queue.
 */
object ServiceEventBus {
    private val listeners = MutableStateFlow<List<ServerEventListener>>(emptyList())

    /** Listen. Returns the unsubscribe function — a dropped listener leaks nothing. */
    fun subscribe(listener: ServerEventListener): () -> Unit {
        listeners.update { it + listener }
        return { listeners.update { current -> current.filter { entry -> entry !== listener } } }
    }

    /**
     * Deliver one notification to the SSE listeners. Zero subscribers is a
     * no-op. One listener throwing must never break the others or the emitter:
     * each call is isolated, the failure logged, the loop continues. The
     * composition root's [emitEvent] calls this for BOTH its own emitters and
     * [emit], so every event has exactly one path onto the wire.
     */
    internal fun publish(event: ServerEvent) {
        // Snapshot: a listener that unsubscribes (or subscribes) mid-emit must
        // not mutate the set under iteration.
        for (listener in listeners.value) {
            try {
                listener(event)
            } catch (err: Exception) {
                println("[events] listener failed on ${event.type}: ${err.message}")
            }
        }
    }

    fun emit(type: String, payload: JsonObject = JsonObject(emptyMap())) {
        // The composition root's sink (turn/record consumers) fans out to the
        // SSE listeners via emitEvent, so the two views stay one bus.
        emitEvent(type, payload.toMap())
    }
}

/** Listen. Returns the unsubscribe function (the SSE route's cancel). */
fun subscribe(listener: ServerEventListener): () -> Unit = ServiceEventBus.subscribe(listener)

/** Notify every listener with a JSON payload object (default: `{}`). */
fun emit(type: String, payload: JsonObject = JsonObject(emptyMap())) {
    ServiceEventBus.emit(type, payload)
}

/** Notify every listener with field→value pairs (the reference's object literals). */
fun emitFields(type: String, vararg payload: Pair<String, JsonElement>) {
    ServiceEventBus.emit(type, JsonObject(payload.toMap()))
}

/** The common `{ chatId }` payload. */
fun emitChat(type: String, chatId: String) {
    ServiceEventBus.emit(type, JsonObject(mapOf("chatId" to JsonPrimitive(chatId))))
}

// ─── the in-process service runtime (composition root seam) ─────────────────

/**
 * The wired dependencies the server band used to import from `stores`.
 *
 * PORT NOTE: the reference reads the concrete store singletons and calls
 * `effectiveSettings()` fresh on every read (the record is small; turns are
 * rare). The Kotlin platform installs the same ports once at startup.
 */
object ServiceRuntime {
    var chatStore: ChatStore? = null
    var jobStore: JobStore? = null
    var settingsStore: SettingsStore? = null
    var authStore: AuthStore? = null
    /** The per-segment prompt overrides the side-chat/agent composers consult. */
    var promptOverrides: PromptOverrideStore? = null

    /** The one engine factory (provider registry + thinking clamp). */
    var engineFactory: EngineFactory? = null

    /** Fire-and-forget delivery/wake work. Caller-owned; never a worker. */
    var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The reference skips the lazy stale-job sweep under NODE_ENV=test. */
    var staleSweepEnabled: Boolean = true

    fun requireChatStore(): ChatStore = chatStore ?: error("ServiceRuntime.chatStore is not installed")
    fun requireJobStore(): JobStore = jobStore ?: error("ServiceRuntime.jobStore is not installed")
    fun requireSettingsStore(): SettingsStore = settingsStore ?: error("ServiceRuntime.settingsStore is not installed")
    fun requireAuthStore(): AuthStore = authStore ?: error("ServiceRuntime.authStore is not installed")
    fun requireEngineFactory(): EngineFactory = engineFactory ?: error("ServiceRuntime.engineFactory is not installed")
}

/**
 * The resolved view of the settings record — read fresh on every call (no
 * caching layer: stale toggles after a settings write would be worse).
 * A missing record is first boot and resolves to factory defaults.
 */
fun effectiveSettings(): EffectiveSettings =
    resolveSettings(ServiceRuntime.settingsStore?.readSettings())

/**
 * Wire the storage composition root into the service singletons. Call once
 * from the platform after constructing [Stores]; the reference's server
 * modules read the same singletons directly at import.
 */
fun installServiceRuntime(
    stores: Stores,
    authStore: AuthStore? = null,
    scope: CoroutineScope? = null,
) {
    ServiceRuntime.chatStore = stores.chatStore
    ServiceRuntime.jobStore = stores.jobStore
    ServiceRuntime.settingsStore = stores.settingsStore
    ServiceRuntime.engineFactory = stores.engineFactory
    ServiceRuntime.promptOverrides = stores.promptOverrides
    if (authStore != null) ServiceRuntime.authStore = authStore
    if (scope != null) ServiceRuntime.scope = scope
    // The keys/catalog/wake services consult one connection seam; the
    // composition root owns its concrete wiring.
    ConnectionSeams.isSubscriptionProvider = { provider ->
        stores.subscriptions.isSubscriptionProvider(provider)
    }
    ConnectionSeams.connectionBackgroundAllowed = { provider ->
        stores.subscriptions.connectionBackgroundAllowed(provider)
    }
    refreshWakeConnectionWatch()
}

// ─── in-process HTTP response shapes ────────────────────────────────────────

/**
 * The route results modelled in-process (the reference hands these to the
 * web runtime as `Response`). `body` carries a complete JSON/text body;
 * `stream` carries NDJSON/SSE frames.
 */
data class ServiceResponse(
    val status: Int = 200,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val stream: Flow<String>? = null,
)

/** A JSON response from an already-built element. */
fun jsonResponse(element: JsonElement, status: Int = 200): ServiceResponse = ServiceResponse(
    status = status,
    headers = mapOf("Content-Type" to "application/json"),
    body = element.toString(),
)

/** A JSON response from a serializable value. */
fun <T> jsonResponse(serializer: KSerializer<T>, value: T, status: Int = 200): ServiceResponse =
    jsonResponse(CoreJson.json.encodeToJsonElement(serializer, value), status)

/** The `Response.json({ error }, { status })` shape used by the route errors. */
fun jsonError(error: String, status: Int): ServiceResponse = jsonResponse(
    JsonObject(mapOf("error" to JsonPrimitive(error))),
    status,
)
