# Reconciliation punch list

Known deviations, seams, and `// VERIFY` items accumulated during the faithful
TS→Kotlin port. **Behavior is the spec** — these are reconciliation tasks for
the "fix bugs / builds / tests" phase, not now. Each entry names the file and
the exact follow-up.

## Android UI deviations (deliberate, 2026-11-28)

1. **`appearance.themeMode`** (`system` | `light` | `dark`) — new optional
   settings key, sanitized to those three values, absent = `system`. The
   reference lets each theme declare its single mode; a phone must follow the
   OS day/night switch. `ui/Palettes.kt` derives the palette's other side
   tonally (hue preserved, saturation damped on large surfaces, text/accent
   pushed into contrast bands) instead of shipping a hand-tuned pair. Desktop
   ignores the key.
2. **Palettes are authored one-sided.** Bloom / Lavender / Ink / Paper carry a
   single authored side each; the opposite side is computed by `sideOf()`. The
   ported desktop presets are used unchanged when their native mode matches and
   derived when it does not.
3. **Navigation is a Compose back stack**, not the reference's URL routes /
   modal-only settings. `App.kt` holds `Route` + depth; `SystemBackHandler`
   (expect/actual) delegates to `androidx.activity.compose.BackHandler` so the
   predictive-back gesture pops instead of finishing the activity.
4. **`ui/Icons.kt` draws a stroke icon set on Canvas** — the app ships no icon
   artifact and this keeps the silhouette consistent with the serif type
   system. Replace with a real icon dependency only if one is added.
5. **First-run tour flag lives in `SharedPreferences`** (`ui/AndroidUiPrefs`,
   key `onboarding.done`), not in the portable settings record.
6. **Launcher icon** is authored as `docs/branding/icon.svg` and mirrored into
   `res/drawable/ic_launcher_foreground.xml` (66dp safe zone) and
   `ic_launcher_monochrome.xml`; keep the three in sync.
7. **Provider keys are a phone-native table, not the desktop dialog.**
   `core/app/ConnectionsController.kt` + `ui/ConnectionsScreen.kt` surface the
   full ported catalog (`core/service/Keys.kt`: 36 plain-key providers + 6
   curated tool keys) with masked rows, env-owned read-only rows, an
   add-provider sheet and the search-engine status line. The desktop's
   subscription connections (ChatGPT OAuth, Claude Code CLI, Copilot, Grok) are
   **unavailable on device** and the section says so rather than faking a
   connection.
8. **Markdown is a hand-rolled CommonMark subset** (`ui/md/`), not streamdown:
   `$…$` math goes through `core/export/MathDelims.kt` and renders as readable
   Unicode (`ui/md/Tex.kt`), not typeset KaTeX. No syntax highlighting, mermaid,
   HTML or footnotes. Extending the subset is a test-first change
   (`MarkdownParseTest`).
9. **Theme exchange is JSON text, not a file dialog** — `ThemeTransferScreen`
   copies the exported theme to the clipboard and accepts a pasted one. There is
   no commonMain file picker; SAF would be a platform-specific addition, and the
   JSON path keeps the sanitizer (`sanitizeThemeFile`) as the only gate.
10. **Session cost is not computed.** `core/view/SessionStats.kt` reports tokens,
    billed responses and cache reads/writes from the providers' own usage. A
    local dollar figure would need a pricer in the UI layer and is meaningless
    across model switches inside one record — the stats sheet points at the
    provider dashboard instead of inventing a number.
11. **Practice history is derived, never stored** (`core/practice/PracticeHistory.kt`).
    The desktop keeps practice cards; the port folds the transcript (clean pose →
    thinking marker → conclude outcome). Deleting a session therefore deletes its
    practice entries, which is the honest behaviour, and there is no migration
    to maintain.
12. **Turn failures are classified in core** (`core/app/TurnFailure.kt`), not in
    the chat composable: the machine-readable refusals (`isModelsRefusal`,
    `isProviderKeyRefusal`) are matched first, then provider wording for
    auth/throttle/context/network. The desktop renders toasts and cards per call
    site; Android renders one card so the error matrix stays in one place.
14. **Plugins are a compiled Kotlin SPI, not the desktop's JavaScript API v1**
    (`core/plugins/spi/`). Owner decision: the JS host needs QuickJS + WASM + a
    DOM and a Play-review story the phone app cannot pay for. The port keeps the
    host's contract shape — package identity, enable state defaulting to off,
    package-atomic admission, prompt contribution, reserved core ids — and
    replaces the runtime with compiled `NativePlugin` objects. What has no
    equivalent: external package installation, hot replacement, backend/frontend
    module split, DOM mount APIs, and the plugin worker pool. Practice-problem
    types keep the native lifecycle (pose → submissions → `conclude`); plugins
    contribute validators and observations, never a verdict.
13. **The compaction seam is interactive prose, not a component.** `data-compaction`
    / `data-compaction-cut` parts render as divider lines that expand to the
    summary text; the desktop's `compaction-divider.tsx` opens a dialog.

## The turn attach rule (fixed in 0.2.4)

- **The handler is the desktop's HTTP route, not a call.** `ChatHandler.handleTurn`
  STARTS the turn as a background object and answers `{ok:true}` with a 200 ack;
  on the desktop the client then opens a second SSE request for that chat. The
  Android service is in-process and has no second request, so `send` must attach
  itself: a 2xx JSON result now looks up `runningTurn(chatId)` and drains that
  handle. Treating the ack as "turn over" is what produced a silent turn — the
  learner's message persisted, nothing streamed back, and (before 0.2.3) the
  ack was even rendered as "Turn refused (200)".
- **`TurnEndToEndTest` is the guard.** It drives `TurnHarnessService.send` with
  the real ported loop and a scripted `StreamFunction`, asserting deltas,
  `MessageEnd`, `TurnEnd` and the persisted record — so "no reply" fails in CI
  instead of on a phone.

## Platform bootstrap (fixed in 0.2.2)

- **`CorePlatformAndroid.install()` is called from `LearnHarnessApplication.onCreate`.** It was
  written, documented ("call once at startup") and then never called, so on
  Android the process ran with **no prompt assets, no filesystem seam and no
  HTTP clients** — the agents were instruction-less and the first catalog fetch
  reported `HttpJsonGet not installed`. The install now happens before anything
  can read a seam, and a boot log names the failure if the prompt assets do not
  load. `CorePlatformInstallTest` pins the JVM half of the same contract
  (prompts non-empty, `Net`/`HttpGet` installed) so dropping a seam fails in CI.
- Android-specific: prompt assets are read out of the core module's
  `resources/prompts` through the classloader; the APK packages them as Java
  resources, not Android `assets/`.

## Model catalog (fetched, not bundled)

- **pi-ai's catalog has no Android equivalent.** The desktop imports a
  build-time snapshot of models.dev; the port fetches `models.dev/api.json` at
  runtime (boot when stale, or on demand), caches the projected slice to
  `model-catalog.json`, and reads it synchronously afterwards. Consequence: the
  first Models visit after a fresh install needs one network round-trip, and an
  offline install shows only the custom endpoint until it can fetch.
- **Only streamable provider families are offered.** models.dev lists ~330
  providers; this build has transports for the OpenAI-compatible family and
  Gemini, so Anthropic Messages / Bedrock / Vertex entries are excluded instead
  of appearing in the picker and failing at the first token.
- **Cost and context come from models.dev**, so they can lag a provider's
  pricing page. The picker labels unknown prices as unknown rather than
  guessing.

## Plugins (native SPI, owner decision)

- **Compiled, not downloaded.** Desktop plugins are JavaScript packages (API v1:
  Node backend + browser frontend). The phone host loads `NativePlugin` objects
  compiled into the app: no external installation, no hot replacement, no
  backend/frontend module split, no DOM mount API, no plugin worker pool.
- **Same host rules, smaller surface.** Identity validation, enable state in
  `plugins-state.json` defaulting to off, package-atomic admission (a bad
  package contributes nothing and reports why), reserved core ids, and prompt
  contribution all survive the port — they are what keeps a plugin from being
  able to half-attach to a turn.
- **Practice keeps the native lifecycle.** A plugin contributes a problem type
  (tool, validators, finite-JSON observations); the tutor still poses with its
  tool, the learner still answers in the practice dock, and only `conclude`
  closes the problem. Validators return readable failures, never a verdict.
- **No capability objects at all.** A compiled package can link anything it
  likes, so handing it a filesystem or network handle would only pretend to
  sandbox it. The SPI exposes data (problem input, submission text, image
  count) and nothing else.
14. **Plugins are a compiled Kotlin SPI, not the desktop's JavaScript API v1**
    (`core/plugins/spi/`). Owner decision: the JS host needs QuickJS + WASM + a
    DOM and a Play-review story the phone app cannot pay for. The port keeps the
    host's contract shape — package identity, enable state defaulting to off,
    package-atomic admission, prompt contribution, reserved core ids — and
    replaces the runtime with compiled `NativePlugin` objects. What has no
    equivalent: external package installation, hot replacement, backend/frontend
    module split, DOM mount APIs, and the plugin worker pool. Practice-problem
    types keep the native lifecycle (pose → submissions → `conclude`); plugins
    contribute validators and observations, never a verdict.


## Cross-cutting

1. **`LhMessage : AgentMessage`** (`msg/NativeMessages.kt`) — nested sealed
   hierarchy (AgentMessage { LhSystemMessage, LhMessage { user/assistant/toolResult/custom } }).
   Verify kotlinx-serialization polymorphic encode/decode of the nested
   hierarchy works with `@JsonClassDiscriminator("role")` at both levels.
2. **`LhThinkingBlock` (added)** — `msg/NativeMessages.kt` now carries the pi
   `ThinkingContent` shape (`type:"thinking"`, `thinking`,
   `thinkingSignature?`, `redacted?`). Compaction's signed-thinking detection,
   the view's reasoning partition, the narration-signature guard, and
   `toLlmMessages` round-tripping all read it. **Open:** the provider adapters
   do not yet assemble reasoning deltas into blocks (live responses produce no
   thinking; replayed/persisted thinking works end to end).
3. **`LhSystemMessage` is minimal** — no `sections`/`toolsAdded`; compaction's
   system-message branch contributes nothing (noted).
4. **ImageContent is approximate** (`msg/NativeMessages.kt`) — reconcile the
   exact pi-ai `ImageContent` shape (image: string vs `{data,mediaType}`)
   when the provider layer lands.
5. **`epochMillis` / `randomUuid`** expect/actual in `serial/` (jvm/android) —
   replace `randomUuid`-based id minting with a proper nanoid-equivalent if
   matching the reference's `nanoid` format matters (message ids are opaque).
6. **`normalizeNfd`** expect/actual in `theme/` (java.text.Normalizer) — for
   theme-id slugging only.
7. **`normalizeNfkc`** expect/actual in `propositions/` — the reference's
   `text.normalize("NFKC")` for proposition candidate matching.

## Per-module swap-ins (private mirrors → shared exports)

- `toolparts/ToolParts.kt` now calls the shared `util/ArgumentHeal.kt`
  (`healEncodedArguments`) instead of its private mirror — this also fixes the
  `JsonNull`-subclasses-`JsonPrimitive` bug the mirror carried in its number
  branch. Its question problem functions (`optionProblems`/`askOptionProblems`/
  `quizInputProblems`) still mirror `question/QuestionCore.kt`; swap them when
  their display-schema call sites are reconciled.
- `graph/Graph.kt`, `graphdel/GraphDeletion.kt`, and `layout/LayoutSettle.kt`
  now consume the real `ai.learnharness.core.ports.{ChatStore,GraphStore,
  LedgerRewrite}` interfaces; the reduced local seams and the
  `Extraction.kt` adapters were deleted.
- `costs/Prices.kt` has a local `NATIVE_SUBSCRIPTIONS` copy → swap with a
  future `contracts/Subscriptions.kt` port.

## Compile status (manual kotlinc pass)

`core/src/commonMain` type-checks clean with Kotlin 2.1.0 + the serialization
plugin, except the four expected `expect` declarations (`epochMillis`,
`randomUuid`, `normalizeNfd`, `normalizeNfkc`) which are supplied by
`jvmMain`/`androidMain`. The `jvmMain` actuals are not verified by this
standalone harness (Gradle owns that build).

The **full `commonTest` suite** — 89 classes, **969 cases** — runs green under
JUnit 4 against a temp copy of `commonMain` with the four `expect`
declarations stubbed for JVM (kotlinc 2.1.0, `-Xmx3g`). The only non-running
cases are the documented `@Ignore`s that need the provider-tool-schema band,
the fs/desktop job adapter, or plugin-deferred inputs. Run it with:
`powershell -File "<ktcheck>/run-tests.ps1"`; a single class with
`-Only <Class> -Tag <tag>`.

Verified with the real toolchain too (Gradle 8.11.1, JDK 21, Android SDK 35):
`:core:jvmTest` → **969 tests, 0 failures** (real `jvmMain` actuals), and
`:composeApp:assembleDebug` → **BUILD SUCCESSFUL**, a ~19.4 MB debug APK
(including Room/KSP and the review migration).

`composeApp/src/commonMain/.../App.kt` also compiles with kotlinc 2.1.0 + the
Compose compiler plugin against `org.jetbrains.compose` 1.7.3 desktop
artifacts (Maven-resolved for this check). That pass caught two real UI bugs:
the `Phase3` import pointed at `contracts` instead of `phase`, and
`PartRow` smart-cast a nullable cross-module `part.text`.

Test-porting catch (6): `msg/NativeMessages.kt`'s `toLlmMessages` computed the
compaction cut over `filterIsInstance<LhMessage>()`, shifting the index
whenever the leading system "chrome" message was present — `dropped history`
leaked onto the wire. The kept id is now scanned in full-array coordinates,
matching the TS cast; `CompactionTest` pins the chrome-law cases.

Test-porting catch (7): `compaction/Compaction.kt`'s `textCharsOfContent` used
the throwing `JsonElement.jsonPrimitive`; any array content (tool results,
image-bearing user messages) crashed the cut walk. It now uses safe `as?
JsonPrimitive` casts like the reference's `typeof` check.

Test-porting catch (5): `render/RenderSettings.kt` used `kotlin.math.round`
(ties-to-even) where the reference uses JS `Math.round` (half-up).
`labelZoomDisplay(0.0625)` rendered `0.12×` instead of `0.13×`, and
`fromLadderPosition(45/55)` could pick the wrong stop. Both now use
`floor(x + 0.5)`; `RenderSettingsTest` pins the display and off-ladder cases.

Test-porting catch (20): `composeApp/commonMain` exposed `JsonElement` in its
API but did not declare `kotlinx-serialization-json`; Gradle (unlike the
standalone harness) requires the direct dependency. Added; this block only
appeared once the real Android build ran.

Test-porting catch (19): `core/jvmMain` had never been compiled by the
standalone harness. Its `CorePlatformJvm.kt` KDoc contained
`resources/prompts/**`; the trailing `/**` opened a nested block comment, so
every declaration after it (PromptLoader/JavaFileSystem/UrlConnection) read as
unresolved. The KDoc now says `resources/prompts`; `:core:jvmTest` compiles.

Test-porting catch (18): `data/LearnHarnessRuntime.kt` called
`settings.readSettings().agent` on a nullable first-boot record; now
`readSettings()?.agent?.fileAccess`.

Test-porting catch (17): `data/transfer/DesktopTransfer.kt`'s KDoc contained the
glob `prompts/**/*.md`; Kotlin block comments nest, so the inner `/*` opened
an unclosed comment and the whole `data` module failed to compile. The path is
now spelled `prompts/**/[name].md`.

Test-porting catch (16): `core/androidMain`'s `JavaFileSystemAndroid.readText`
used `java.nio.file.Files.readString` — invisible to the Android Kotlin
compile and API-33+ at runtime (minSdk 26). It now reads bytes and decodes
UTF-8, matching the JVM file system's behavior on every supported API.

Test-porting catch (15): `msg/NativeMessages.kt`'s `sendToUserText` /
`userFacingTextOf` accepted a numeric `message`/content value as learner prose;
the reference requires `typeof === "string"`. Both now reject non-string
primitives (exposed by the restored narration tests).

Test-porting catch (14): `service/Keys.kt`'s `deleteKey` used
`keyStatuses().first { it.id == id }`, throwing when the provider row is
already absent (the reference's `find(...)!` is `undefined` there and the
caller never reads it). It now returns `AuthKeyStatus?` via `find`.

Test-porting catch (12): `agent/tools/Tools.kt`'s canonical quiz example
double-escaped its LaTeX (`\\sin`/`\\frac`) and `prettyJson` used 4-space
indentation instead of `JSON.stringify(…, null, 2)`; the model-facing description
now matches the reference byte-for-byte (one backslash in source, 2-space
pretty print).

Test-porting catch (13): `input/InputEvents.kt`'s `retry-question` accepted a
stringified `"0"`, a fractional `0.5`, and `-1` as `contentIndex`. It now
requires a JSON number that is a safe, non-negative integer, as the reference
does.

Test-porting catch (10): `pending/Pending.kt`'s `findPending` rebuilt the
authority `PendingQuestion.key` as `toolCallId`, discarding the native
occurrence-qualified key; reused call ids could reset a live draft. It now
keeps the native key.

Test-porting catch (11): `plugins/PluginStubs.kt`'s submission-image
validation was far looser than the reference (non-native shapes, data URLs,
non-canonical base64, unsupported MIME, extra keys all accepted). The exact
reference rules now apply: `{type,image,mediaType}` only, PNG/JPEG/WebP/GIF,
canonical base64, exact channel keys, unknown channel fields rejected.

Test-porting catch (9): `agent/tools/Probe.kt`'s three `probe_done` refusal
branches returned `ImageFileResult(text = <json>, details = null)`, so the
`{ok:false,error}` object vanished from `details` (the reference returns the
plain object; `serverExecute` maps it into BOTH content and details). The
branches now return the refusal `JsonObject` directly.

Test-porting catch (8): `costs/Prices.kt`'s `sessionCacheHitRate` checked
negative cache read/write but not `input < 0`, so bad usage rendered a rate
instead of `null`; the guard now covers input. The rate accumulators are also
`Double` (JS number arithmetic) so a multi-step total beyond `Long.MAX` no
longer wraps, matching the reference's `isFinite` guard.

Test-porting catch (4): `serial/CoreJson.kt`'s field readers (`str`, `bool`,
`arr`, `long`, `double`, `asStringOrNull`) used the throwing `jsonPrimitive` /
`jsonArray` accessors. A non-primitive field would crash every caller; all now
use safe `as?` casts.

Test-porting catch (3): `export/MathDelims.kt` used `\b` inside a character
class (`[\b\t...]`). Java/Kotlin-JVM regex rejects that escape, so
`restoreMathEscapes` threw `PatternSyntaxException` on **every** call. It now
uses `\u0008`; `DisplayRecoveryTest` covers all six debris characters, both
delimiter syntaxes, code/comment exclusion, and the display-newline rule.

Test-porting catch (2): `question/QuestionCore.kt` also used the throwing
`JsonElement.jsonPrimitive` in `parseOptionsIfString` (every ordinary options
array would crash `normalizeOptions`), `normalizeQuizType`, and grading's
`jsonString`. All three now use safe `as? JsonPrimitive` casts;
`QuestionCoreTest` pins the array and JSON-string coercion paths.

Test-porting catch: `msg/NativeMessages.kt` used `JsonElement.jsonPrimitive`
(a THROWING accessor) where the reference does a JS `typeof` check. Every
assistant content array and image-bearing user message would have crashed
`userFacingTextOf`/`expandUserCitations`; both now use safe `as? JsonPrimitive`
casts (and a local `stringOrNull` helper). `CoverageTest` pins the behavior.

## Type-shape deviations (verified-by-comment)

- `question/QuestionCore.kt`: `compactAnswerForModel` returns a typed
  `QuestionAnswerData` (the TS returns a sparse record); `correctAnswer` is
  `JsonElement` (string|string[] union); `QuizOption.value` nullable;
  `thinkingWhileReading`→`readingThinking` mapping marked `// VERIFY`.
- `citations/Citations.kt`: offsets are `Int`; WHATWG URL parsing hand-rolled
  (calibrated to Node 24); types not `@Serializable` (never persisted).
- `contracts/Models.kt`: `RolePins`/`SlotPins` are string-keyed maps (the TS
  uses a fixed key union — tighten when the model-catalog server lands).
- `contracts/Jobs.kt`: `result` is `JsonElement` (plugin result types deferred);
  `isSubagentFailure`/`steerText` read fields structurally.

## Pending imports

- None: `sidechat/SideChat.kt` (view + session-markdown), `theme/Themes.kt`
  (appearance settings), and `render/RenderSettings.kt` (layout constants) all
  resolve against their parallel ports.

## Crypto / hashing

- `util/Sha256.kt` pure-Kotlin SHA-256 (FIPS 180-4), used by `graph/Coverage.kt`
  fingerprints. `// VERIFY against platform crypto` when wiring androidMain.

## Display-recovery seams (content-reader / math-delims)

- `export/ContentReader.kt` and `export/MathDelims.kt` are display-only
  recovery. The reference's `mdast-util-from-markdown`/`micromark` literal
  detection is replaced by a conservative fenced-code + inline-code scanner
  (`// VERIFY`); katex validation is replaced by `TexEngine` (a curated
  command set + a balanced-bracket heuristic, `// VERIFY`). The
  escaped-fence recovery (`decodeEscapedCodeFence`) is not ported yet.
- These modules are not on the agent-loop, extraction, or grading path.

## Agent-loop seams

- **Lacan call-id remint (ported):** `service/CallIds.kt` ports
  `src/server/pi/call-ids.ts` (`collectToolCallIds`, `ToolCallIdUniquifier`).
  `TurnRuns` remaps every live event and the settled state through one mint;
  `ChatHandler` seeds `usedToolCallIds` from the merged record. `CallIdsTest`
  pins the nine reference cases. Epoch opening is keyed off the first
  `MessageEnd` for an assistant message (the Kotlin loop emits no message
  object on `MessageStart`).

- `agent/tools/ToolExecute` uses coroutine `withTimeout` in place of the
  reference's `AbortSignal` race + 250ms grace; restore the abort-signal
  plumbing when the platform supplies a cancellation source.
- `agent/tools/NarrationGuard.isNarrationBlock` now reads the real thinking
  signature (base64-decodes `thinkingSignature`, searches the first 60 bytes
  for `"narration"`; invalid base64 → false). The remaining wiring gap is that
  no provider adapter emits thinking blocks yet, so live runs never exercise it.

## Cross-module reconciliations discovered during the tool-layer port

- **Thinking defaults:** `components/thinking-default.ts` had no Kotlin home;
  `defaultOrderLevel` / `populateLevel` now live beside `DEFAULT_THINKING_ORDER`
  in `settings/Settings.kt`, and `EngineFactory.defaultThinkingLevel`
  delegates to them so server and picker agree.

- **`read` tool rebinding:** `teacher-agent.ts` re-binds `read` with
  `createReadTool(model)`; `TeacherAgent.kt` skips this (readTool is fixed).
  Restore when the model-aware image limits land.
- **Platform seams added by the tool ports:** `FileSystem` (fs-shared),
  `ImageCodec` (learner-image), `HttpClient` (web), `PdfExtractor` (pdf). Wire
  real Android/JVM implementations in the platform module.
- **`AgentTool.parameters` is `null`** for the question tools (`Tools.kt`) —
  the provider layer must supply JSON tool schemas (Phase 3); healing via
  `withArgumentHeal` is therefore inert for them.

## Provider layer (Phase 3 — new code)

- `net/StreamingHttp.kt` — the SSE transport seam (`StreamingHttpClient`,
  installed via `Net.install`). The platform must implement it (OkHttp/Ktor on
  Android, java.net.http on JVM).
- `agent/providers/OpenAiCompatible.kt` — OpenAI/OpenRouter/Groq/`opencode-go`/
  custom endpoints. Assembles text deltas + tool-call argument deltas; parses
  `usage`. `reasoning_effort` mapping is approximate (`// VERIFY`).
- **OpenCode relay affinity (`agent/providers/OpencodeAffinity.kt`) — new
  code, no reference counterpart.** opencode.ai rejects a chat request without
  `x-opencode-session` (HTTP 400 `missing_session_id`, "cannot be routed
  efficiently") and uses the value to pin a conversation to one backend, so
  the adapter sends it on every relay request: `LlmRequestContext.sessionId`
  (the chat id, a subagent run id, or a side question's parent chat) when there
  is one, `oneshot-<uuid>` when there is not — never omitted. Relay requests
  also carry `User-Agent: learnharness-pocket/1.0` because the relay asks for a
  real client id rather than an HTTP library's default. Recognised by provider
  id (`opencode`, `opencode-*`) **and** by host (`opencode.ai`,
  `*.opencode.ai`), so a custom entry pointed at the relay behaves the same.
  Every other provider is untouched.
- `agent/providers/Gemini.kt` — `streamGenerateContent?alt=sse`. Gemini
  tool-result encoding is approximate (`// VERIFY`).
- `agent/Engines.kt` — `ProviderRegistry` + `EngineFactory.piEngineForSpec`
  (role→spec→engine, default thinking order).
- `agent/ProviderSetup.kt` — platform-facing connection builder: a provider id,
  its `StreamFunction`, and its models → `ProviderRegistry`/`EngineFactory`.
  `openAiCompatibleConnection` and `geminiConnection` wrap the existing adapter
  classes; model lists and preset URLs stay platform config.
- `app/CustomProviderSetup.kt` — the user-configured OpenAI-compatible
  endpoint. **URL and key are user input**: `settings.customProvider.baseUrl`
  plus the `AuthStore` var `CUSTOM_OPENAI_API_KEY` (or keyless local servers).
  `customProviderConnection()` builds the connection, `customProviderModels()`
  applies discovery + user pins, and `installCustomProviderAvailability()`
  installs the `providerKeyPresent("custom")` gate. `configuredEngineFactory()`
  rebuilds the registry from current settings on every resolution, so editing
  the URL/key/models needs no runtime rebuild. `opencode-go` is entered this
  way — no baked URL/token (the plan's open item is resolved as user-supplied
  rather than a guessed preset).
- `LhUsage` gained a `reasoning: Long?` field for the provider usage mapping.

## Platform wiring (added)

- `core/src/{jvmMain,androidMain}/.../platform/CorePlatform*.kt` — `install()`
  loads the bundled prompts into `PromptAssets`, installs a java.nio
  `FileSystem` (`Files.install`), and installs an `HttpURLConnection` SSE
  `StreamingHttpClient` (`Net.install`). Call it once at startup.
- **Android resource packaging caveat:** `commonMain/resources/prompts/**` is on
  the classpath for `jvmTest`/JVM, but AGP may not package KMP `commonMain`
  resources into the APK. If prompts don't load on Android, move them to
  `composeApp/androidMain/src/main/assets/prompts/` (or `core/src/androidMain/resources/`)
  and read via an Android asset loader. Verify at first build.
- The `HttpURLConnection` SSE client is basic (no redirect/retry/backoff); the
  platform can swap in OkHttp/Ktor without touching the providers.

## Subagent infrastructure notes

- `subagents/` compiles clean (JDK 17 + kotlinc 2.1.0) along with the rest of
  `commonMain`; the earlier Plan.kt/TeacherAgent.kt/Sha256.kt errors are fixed.
- Worker admission gates a single suspend `StreamFunction.generate` (not pi-ai's
  event stream); default 8, FIFO, cancel-while-queued.
- `runSubmitAgent<T>` takes `fill: (JsonElement?) -> T`, `signal: Job?`,
  `extraTools`, `maxTurns`, `prepareArguments`; an optional `serialize` was
  added (commonMain has no reflection).
- Hand-written worker loops expose `cancelled: () -> Boolean`; `AbortController`
  maps to coroutine child-job cancellation.
- `Headless` execution is a platform `HeadlessEngine` (browser/SVG/PDF); the
  default reports `NO_CHROME_MESSAGE`.
- `AnnotationSvg` uses a dependency-free XML scanner (no LinkeDOM).
- `Plan.kt`/`TeacherAgent.kt`/`Sha256.kt` errors from the parallel-port phase are
  fixed in the current tree.

## Server service band (`core/service`)

- `Stores` (composition root) must be wired with `installServiceRuntime(stores, authStore, scope)`
  before turns run: `Keys.providerKeyPresent`, `SearchService.searchProvider`,
  `ModelCatalog.catalogContextLimits`, `SideChatService.sideChats`, `Pricing`, and the
  wake pipeline read `ServiceRuntime`, while `ChatHandler` uses the `Stores` instance.
  `Stores.jobs` defaults to `WakeJobsSeam` and `Stores.sideChats` to `sideChatSnapshot`.
- `ServiceEvents` is the events.ts port + runtime seam; `EventsStream` is the SSE
  route. `Stores.emitEvent` fans every event into `ServiceEventBus.publish`, so
  turn/record emitters and the SSE channel share one bus.
- Keys env is `AuthEnvironment` (platform-installed map) — no `process.env` in
  commonMain. `ConnectionSeams` (subscriptions / custom endpoint / Claude Code)
  defaults to BYOK; the platform replaces it. `installCustomProviderSource` has no
  Kotlin analogue yet.
- Model catalog: `ProviderRegistry` gained `allModels()`/`providerIds()`;  the
  subscription/ChatGPT catalogs arrive through `CatalogSeams`. `ModelPinWithLevel`
  gained `cacheRetention` for `catalogSlots`.
- Pricing: the loop catalog carries no `cost.tiers`, so `calculateCost` uses base
  rates only and `jobCost` never suppresses a tier-priced aggregate.
- Side chat (seams closed): `composeSideChatInstructions` honors per-fragment
  overrides (shared voice/accuracy/formatting only), `piEngineForSpec` carries
  the no-dispatch `SubscriptionDispatchLifecycle` and per-operation cache
  retention, `LhUsage.cacheWrite1h` rides usage/pricing (short vs 1h split,
  `2 × input` for 1h), and failed model calls preserve provider usage/partial
  text via `ModelCallError`. Remaining: no native ChatGPT/subscription stream
  implementation, and provider adapters still do not assemble reasoning deltas
  into `LhThinkingBlock`s.
- Settings body parsers: the reference casts any string to `ThinkingLevel`; the
  Kotlin enum drops unrecognized wire values (the read-side sanitizer behavior).
  `file-access` and `dictation` membership helpers are private mirrors in
  `SettingsService` until their core ports expose them.
- Job delivery: `PiAgent` is the live vehicle through `DeliveryAgent`/`PiDeliveryAgent`;
  settlement identity uses cached adapters. `turn-liveness` is the parallel port,
  not re-declared here.
- `TurnLiveness.turnClock` is an internal test seam (production wall clock); the
  prepared-turn TTL tests use it. `TurnPreparationTest` covers claim/handoff,
  view cancellation, settlement termination, TTL reset/exemption, owner fences,
  and the settlement-event successor race.

## Phase 8 / batch B — durable job vehicle (WorkManager)

- **Seam:** `JobDispatch.schedule` (`agent/subagents/JobDispatch.kt`) is the
  vehicle slot the reference does not have. `JobRunner.spawn`'s default now
  consults it: installed → the durable scheduler runs the job; absent → the
  reference's `scope.launch { runJob }`. `JobDispatchTest` pins both paths.
  The runner (loop, record writes, steer, liveness, sweep) is untouched — the
  vehicle and the work stay separate concerns.
- **Android vehicle:** `platform/BackgroundJobs.kt` — `JobWorker` runs
  `JobRunner.runJob(jobId)`; `BackgroundJobs.enqueue` installs one unique
  `OneTimeWorkRequest` per job id (`KEEP`, so re-dispatch and the recovery
  sweep are idempotent). Dispatch input is NOT carried in worker `Data`: the
  record is authoritative (`createJob` saves input before spawn,
  `Runner.resolveInput` falls back to the record, then to the assistant tool
  call), so a worker started after a process kill reconstructs the same run.
- **Process root:** `LearnHarnessApplication` now owns `AndroidPlatform`,
  `HarnessRuntime` and the turn-dispatcher scope. `MainActivity` reads them and
  no longer closes stores in `onDestroy` — a `JobWorker` can outlive the
  activity, and two runtimes in one process would mean two liveness registries
  racing on one job record.
- **Startup recovery:** the Application boots the runtime, then (off the turn
  dispatcher) runs `BackgroundJobs.recover` + the ported `recoverStaleJobs`.
  `setJobRespawn` is rebound to the WorkManager enqueue so the sweep's respawn
  path is durable too. Both are idempotent; the core sweep's liveness gate is
  what prevents a double run.
- **Long runs:** `JobWorker` calls `setForeground` with a `dataSync`
  `ForegroundInfo`, which is what lifts the ten-minute Worker limit. Android
  12+ can refuse a background FGS start; the call is wrapped in `runCatching`
  so the job still runs inline instead of crashing (it merely loses the
  long-run guarantee). Requires `FOREGROUND_SERVICE` +
  `FOREGROUND_SERVICE_DATA_SYNC` and the merged `SystemForegroundService`
  node with `android:foregroundServiceType="dataSync"` — all added.
- **Deviation — network constraint:** the request requires
  `NetworkType.CONNECTED`, so an offline dispatch is deferred rather than
  failed. Every job kind makes model calls, so the reference's behavior offline
  is a guaranteed failure the teacher must read; deferral is strictly better.
  Revisit if offline/on-device models land.
- **Deviation — completion notification ownership:** job completion is posted
  by the worker (real chat id, deep link, backgrounded check via
  `ProcessLifecycleOwner`), not by `TurnNotificationObserver`'s old generic
  `jobs-changed` branch, which is now silent. Dedicated `learnharness.jobs`
  LOW channel added for the foreground notification.
- **Bug fixed:** the manifest had **no `INTERNET` permission** at all —
  provider SSE calls and web tools could never have worked on device. Added
  (WorkManager's own manifest supplies `ACCESS_NETWORK_STATE`).
- **Unexpected-throw path:** `runJob` is contracted never to throw; if it does,
  the worker writes `status=error` + a pending `failure` delivery and delivers
  the reference's failure steer, so the lesson resumes with an honest refusal
  instead of hanging.
- **Verified:** compile + unit tests only. Nothing here has run on a device or
  emulator: WorkManager scheduling, the FGS promotion, and process-death
  resumption still need an on-device pass (kill the app mid-research, reopen,
  confirm the steer lands).
- **Build was red before this slice:** `ShareIntentImporter.kt` (written by the
  previous session) carried the nested-comment trap — its KDoc listed
  `text/*` and `image/*`, so the `/*` opened a nested block comment and the
  file ended unclosed (`Syntax error: Unclosed comment` at EOF, the only
  `:composeApp` error). Spelled `text/…` / `image/…` now. The first real
  Gradle run of batch B is what caught it; no compile claim had been made
  against that file.
- **APK size:** the universal debug build is 73 MB (ML Kit OCR `.so` ≈ 11 MB
  × 4 ABIs + PDFBox). Phase 11 owns per-ABI splits / `abiFilters`; noted so
  the size jump from the old 19 MB figure is not mistaken for a regression.

## Upstream sync — v0.7.0 (`e3cfff6e`, 1276 commits)

The port was based on `cb25c8e`; upstream has since moved 1276 commits to
`e3cfff6e` (v0.7.0). Source-band diff: **54 files, +1520/−222 lines** (the other
~90 changed files are React UI and Electron, which this port rewrites rather
than translates).

**Synced in this pass (verified, 975 tests / 90 classes, 0 failures):**

- **Prompt assets** — 7 fragments re-copied verbatim: `prober/10-probe-doctrine`,
  `shared/20-question-tools`, `shared/25-confidence`, `teacher/10-planning`,
  `teacher/20-teaching`, `teacher/28-predictions`, `teacher/55-images`. The
  probe doctrine rewrite is the substantive one (goal → evidence → bracket →
  hand off; binary-search language retired, "don't escalate until they miss"
  now explicitly discouraged).
- **Appearance settings** — `compactSessionList`, `transcriptMaxWidth`
  (`TRANSCRIPT_WIDTH_*_REM`, even integers 46–120, absent = Full), and
  `adaptiveQuestions`: record fields, factory values, read-sanitizer, resolver,
  and the PUT parser with the upstream rejection text. `isTranscriptMaxWidth`
  takes `Any?` so the sanitizer can feed it a `JsonElement` number.
- **Option lettering** — `OptionOrder` (`letter → authored position`),
  `questionDisplayOptions` (shuffle only for quizzes, lettering only for
  single-select with ≤26 options), `optionLetterAt`, `displayedOptionLetter`,
  `answeredOptionLetters`; `QuestionData`/`QuestionAnswerData` carry
  `optionOrder`; `buildAnswer` snapshots it; `compactAnswerForModel` emits the
  mapping plus each selected answer's `letter` (via a new `OptionAnswer.letter`
  field, present only in the compact projection).
- **Side-chat lesson document** — answered and open options now render
  `- A. label`; open questions parse the saved call through
  `parseQuestionInput` + `questionDisplayOptions` (so an encoded
  `multiSelect: "true"` stays unlettered, like the dock); answers pair with the
  *preceding* call for their toolCallId instead of the last reuse in the
  session (a call can precede the compaction cut while its answer is retained).
- **Tool descriptions/schemas** — `optionLetterDescription` shared sentence on
  `ask_user_question`/`quiz`/`probe`; the "ONE question per turn / end your
  turn" wording removed from descriptions and schema fields (four schemas),
  matching the new prompt doctrine; `probe_done` assessment/summary wording.
- **Contracts** — `VisualToolInput.pdf` (`{path, page}`), `VisualResult.image`
  gains `page` + `crop`, `ModelCatalogRefreshOutcome`/`…Response`.
- **Keys** — `qwen-token-plan-individual-cn` row (its own row standing on the
  CN env var), pinned in `AuthProviderKeysTest`.

**Still to port (next slices, in dependency order):**

1. `core/source-organization.ts` + `core/session-folders.ts` (new, 222 lines;
   upstream test `session-folders.test.ts`). **`source-organization.ts` was
   never ported** — `SourceOrganizationState` is still a `JsonElement`
   placeholder — so the folders/session-tree feature needs it first.
2. Server band: `remote-model-catalog.ts` (new, 255), `source-deletion.ts`
   (+93, folder-aware), `chats.ts` (+24, session folders), `model-catalog.ts`,
   `custom-provider.ts`, `plugin-*`.
3. Agent band: `tools/pdf-figure.ts` (new, 160) + `visual-maker.ts` (+158, PDF
   page crop/annotate), `headless.ts` (+109), `subagents/runner.ts`/`pi-run.ts`,
   `worker-request-admission.ts` (parked-continuation handoff, +46),
   `claude-code/stream.ts` (+78, retry a dropped stream).
4. Not applicable / deliberate: `models.ts` catalog overlay (Next.js
   multi-module workaround — one process on Android), `auth-env.ts` desktop
   secret stripping (no desktop bridge), React-only layout tests.

## FSRS (new v1 feature)

- `review/Fsrs.kt` implements **FSRS-6** (21 weights, py-fsrs 6.3.0 /
  `fsrs-rs` defaults, desired retention 0.9; learning 1m/10m, relearning 10m,
  max 36500 days). Pure: `now` is passed in; no clock reads.
- `app/ReviewController.kt` is the app-facing review surface (due queue,
  counts, grading, ensure-card, injected clock + `StateFlow`).
- `ReviewStore` + `InMemoryReviewStore` were added additively to
  `ports/Ports.kt`; `android/data` adds `review_cards`, `ReviewDao`,
  `RoomReviewStore`, and `REVIEW_MIGRATION_1_2` (Room version 2). The data
  module is **unverified here** (no Android SDK/Room KSP) and needs a real
  Gradle schema-validation run.
- Review UI: added to `composeApp/.../App.kt` (Reviews screen: due counts,
  card list, Again/Hard/Good/Easy grading). v1 seeds one card per graph
  proposition at boot; a live extraction hook can call `ensureCard` later.
  `App.kt` is compile-verified against Compose Desktop 1.7.3 + the Kotlin 2.1.0
  Compose compiler plugin.
- Deliberate deviations: deterministic intervals (fuzzing off), card identity is
  the graph `nodeId`, `reps`/`lapses` are additive bookkeeping, and weight-range
  validation/optimizer are out of v1 scope.
- `FsrsTest` pins published py-fsrs/fsrs-rs vectors (state/step/S/D/due/
  retrievability and a 13-review interval history).

## Still to port / open seams

- **Core tests — COMPLETE:** the pure `commonTest` port is 89 classes /
  **969 cases** green (see Compile status). This includes the graph
  merger/deletion/clusters, plan tree/blocks, question core/contract/dock,
  practice record/flow, compaction, citations, session markdown, themes,
  render settings, costs/usage, settings bodies, keys/auth, providers, search/
  web, file tools, call-id uniquifier, and `sessionCoverage`. The remaining
  `@Ignore`s are the provider-tool-schema band (TypeBox →
  `AgentTool.parameters`), the fs/desktop job adapter, and plugin-deferred
  inputs — not core logic.
- **Plugins (P3)** — `plugins/PluginStubs.kt` only; the real host is deferred
  per plan §10.
- **Session coverage read — ported:** `service/SessionCoverage.kt` +
  `SessionCoverageTest` (derived uncovered counts, newest fold, chat-kind
  registry pin).
- **Compose UI** — `MainActivity` wires `AndroidPlatform` →
  `configuredEngineFactory` → `LearnHarnessStores.createRuntime` and passes the
  real `HarnessService` into `App(service)`. The shell now includes a provider
  setup screen (`StoreProviderConfigController`: URL, key, keyless switch,
  model ids); the fake remains only as the composable default. Remaining: the
  rest of Phase 9 UI.
- **Platform integrations** — speech/TTS, notifications, WorkManager,
  biometric lock, SAF/share-sheet, OCR (plan Phase 10).
- **`data` module** — adapters are written but only compile under Gradle (Room,
  Android Keystore, security-crypto dependencies).
- **Provider reasoning deltas** — the adapters do not yet assemble
  provider thinking/reasoning streams into `LhThinkingBlock`s (persisted
  thinking already round-trips). The native ChatGPT/subscription stream
  implementation is also still open; the admission seam it will consume is in
  place.

Generated during the port; update as modules land.
