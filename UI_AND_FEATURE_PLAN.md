# Android UI & feature parity plan

Status: **living plan**. Scope: take `:composeApp` from "runnable shell" to a phone
app that feels designed, covers the desktop reference's feature surface where the
platform allows it, and is honest about what it cannot do.

Baseline verified at the end of the second slice (Gradle 8.11.1 / JDK 21 / SDK 35):

| Command | Result |
|---|---|
| `:core:jvmTest` | 1068 tests / 100 classes, 0 failures (4 skipped) |
| `:composeApp:assembleDebug` | BUILD SUCCESSFUL · `composeApp-debug.apk`, 73.9 MB (v0.2.1) |
| reference clone | `9f15f73e` upstream, v0.7.0 |

Evidence in this document points at real files; everything under *Landed* has run
through Gradle, everything else is a plan item. The slice-by-slice record is
`§2` (foundation) and `§2.5` (surfaces); `§4` carries the remaining gap.

---

## 1. What exists today (honest inventory)

The port strategy so far was **domain first**. `:core` carries the reference's
agent loop, questions, practice, graph, review, compaction, prompts, model catalog,
search and theme engine — with the ported spec green. `:data` carries Room +
Keystore + JSON stores. `:composeApp` is where the debt sits.

Before this slice the entire UI was **one 1,212-line `App.kt`**: a top row of text
buttons, plain `MaterialTheme {}` with no palette, no back handling, no insets, no
onboarding, three bare settings toggles and a provider form. Concretely:

| Area | Before | Reference has |
|---|---|---|
| Navigation | `when` over booleans; system back finished the activity | routed sessions, overlays, `mod+,` settings dialog, session overlays |
| Theme | default Material purple/white | 11 presets + 12 per-color overrides + import/export (`docs/themes.md`) |
| Providers | one OpenAI-compatible URL form | 33 keyed providers + curated tool keys + subscriptions + custom endpoint (`components/settings/keys-section.tsx`) |
| Models | none | strong/cheap/vision slots, 13 roles, thinking levels, cache retention, catalog (`components/settings/agent-section.tsx`, `src/core/contracts/models.ts`) |
| Practice | one free-text dock | practice dock + plugin problems (flashcards, coding, drawing) |
| Dictation | Android `SpeechRecognizer` only | Deepgram Nova-3 streaming with short-lived token (`app/api/stt/token/route.ts`) |
| Search | none surfaced (engine fully ported in core) | Tavily/Brave/Exa/Firecrawl/Ollama BYOK (`src/core/service/SearchService` port) |
| Prompt overrides | none surfaced (store + segments ported) | per-segment editor + switches (`components/settings/prompt-segment-*.tsx`) |
| Plugins | stubs (`core/plugins/PluginStubs.kt`) | 4 core plugins + community packages, API v1 |
| Errors | silent `when` branches | refusal cards, abort dialog, recovery, retry, banners |
| Onboarding | none | setup CTA/dialog, startup message, update banner |

---

## 2. Landed in this slice (P0 foundation)

All of the following compiled and shipped into
`composeApp/build/outputs/apk/debug/composeApp-debug.apk` in this session.

### 2.1 Theme engine with colour theory — **done**

`composeApp/src/commonMain/kotlin/ai/learnharness/ui/Palettes.kt`

- Four app-owned palettes authored as one side each: **Bloom** (pink, soft),
  **Lavender** (violet), **Ink** (near-black, cool blue), **Paper** (ivory,
  terracotta).
- The ten ported desktop presets (Catppuccin ×4, Rosé Pine ×2, Gruvbox, Ivory,
  Pastel, NvChad) are pickable unchanged, from `core/theme/Themes.kt`.
- The opposite side of every palette is **derived**, not hand-tuned: hue kept,
  saturation damped on large surfaces, lightness pushed into contrast bands
  (`sideOf()`); accent lifted/dropped to stay readable; `onPrimary` chosen by
  relative luminance (`contrastOn()`).
- 12 theme colours map onto a full Material 3 `ColorScheme` (containers,
  `surfaceVariant`, `outlineVariant`, error containers), plus a
  `LocalHarnessAccents` local for bold/italic/code/success/warning which M3 has
  no slot for.
- Type: serif headlines/titles, sans body, 16sp/26 line-height reading body;
  shapes 8–28dp.

**Mode preference**: `System / Light / Dark`, persisted as
`appearance.themeMode` (new optional key, sanitizer accepts only those three
values, absent = `system`). This is a deliberate Android deviation from the
desktop's "theme declares its mode"; it is recorded in `RECONCILIATION.md`.

### 2.2 Back gesture — **done**

- `ui/BackHandler.kt` (`expect`) + `androidMain/.../BackHandler.android.kt`
  delegates to `androidx.activity.compose.BackHandler`, i.e. the activity's
  `OnBackPressedDispatcher` — the predictive-back gesture now pops a route
  instead of backgrounding the app.
- `App.kt` owns a real `Route` back stack (Home → Chat / Settings → detail),
  with push/pop depth driving a slide+fade `AnimatedContent` transition.
- Manifest: `android:enableOnBackInvokedCallback="true"`; `adjustResize` so the
  composer's `imePadding()` and the answer dock agree about the IME.
- Back targets: 44dp circular hit areas for every bar action (`LhIconButton`),
  and the whole left edge of the bar is the back target.

### 2.3 App icon — **done**

- `docs/branding/icon.svg` (source of truth) +
  `res/drawable/ic_launcher_foreground.xml` (adaptive, inside the 66dp safe zone)
  + `res/drawable/ic_launcher_monochrome.xml` (Android 13 themed icon) +
  `res/mipmap-anydpi-v26/ic_launcher{,_round}.xml` + `values/colors.xml`.
- Mark: a monogram "L" whose stem is the lesson path, one pink segment for "the
  step you are on", and the four-point teacher spark. Aubergine page
  `#17131B` so the pink reads warm and the stem keeps > 12:1 contrast.

### 2.4 Shell, home, chat, settings — **done (first pass)**

- **Home**: serif title, provider + settings actions, search field, two primary
  actions (New lesson / Practice), scan-a-page row, session cards
  (long-press → bottom sheet Rename / Delete / Open with haptics), empty state,
  bottom navigation (Lessons / Review / Graph).
- **Chat**: thin bar with title + kind + message count + stop; transcript with
  user bubbles right, teacher prose in serif, collapsible reasoning, tool pills,
  read-aloud chip; scroll-to-bottom FAB; "Next step" affordance; dock that swaps
  between question / practice / composer; plan bottom sheet; snackbar for turn
  failures; per-turn abort.
- **Question dock**: lettered full-width options (A/B/C), multi-select support,
  "something else", progressive "add your reasoning", submit + "I don't know".
- **Practice dock**: statement, thinking field, explicit "solution hidden until
  you commit".
- **Settings hub** → Appearance (mode selector, palette grid with live mini
  previews, reading size, serif names, compact list), Agent & tools (graph
  pipeline, tool switches), Providers & models (endpoint editor, role rows,
  subscriptions/tools status), Security (biometric), About (replay tour).
- **Onboarding**: 3-page swipeable tour with dots, skip, replay from About,
  first-run flag in `SharedPreferences` (`AndroidUiPrefs`).
- **Graph**: pan / pinch-zoom / double-tap-to-fit, legible labels, legend.
- **Review**: due queue with Again/Hard/Good/Easy chips coloured by semantics.

---

## 2.5 Landed in the second slice (feature surfaces)

Everything below compiled into `composeApp-debug.apk` and passed `:core:jvmTest`
in this session. Each surface is a **controller in `:core`** (pure, unit-tested,
constructor-injected stores) plus a **stateless screen** in `:composeApp` that
holds only transient UI state — the pattern the plan asked for.

| Surface | Files | What it does |
|---|---|---|
| **Providers & keys** | `core/app/ConnectionsController.kt` (319), `ui/ConnectionsScreen.kt` (649) | All 36 plain-key model providers A–Z plus the six curated tool keys (Deepgram + 5 search engines). Fuzzy add-provider sheet, masked rows, env-owned rows read-only ("from environment" pill, no delete), inline rejection of a bad paste with the shape message, delete behind a confirm, live search-engine line ("live via Tavily" / "add a key"), custom-endpoint card, and an honest subscriptions block (ChatGPT/Claude Code/Copilot/Grok marked unavailable with the reason). |
| **Models** | `core/app/ModelsController.kt` (525), `ui/ModelsScreen.kt` (640) | Slot tabs Strong/Cheap/Vision, model catalog list with context/cost/vision/reasoning badges, thinking-level chips limited to the levels the chosen model reports, prompt-cache retention chips, clear-slot behind a confirm, the `modelsNotConfigured` banner, six background role overrides in a picker sheet, and a refresh action that degrades to a message offline. |
| **Prompts** | `core/app/PromptsController.kt` (258), `ui/PromptsScreen.kt` (530) | Every bundled segment grouped Base/Prober/Teacher/Practice/Shared/Side chat with the first line of its default text as the hint, per-segment enable switch (writes a `false` delta, removes the key on re-enable), an editor that shows the read-only default above your override, "use the default" (delete), a composed-prompt preview per agent with copy, and "reset all overrides" behind a counted confirm. |
| **Graph depth** | `core/app/GraphDepthController.kt` (67), `ui/GraphSettingsScreen.kt` (194) | The extraction chunk budget as a stepper whose floor comes from `EXTRACTION_CHUNK_TOKENS_FLOOR` in core (never hard-coded), with the cost/thoroughness tradeoff spelled out, plus the canvas-render switch. |
| **Appearance depth** | `core/app/AppearanceController.kt` (578), `ui/AppearanceDepthScreen.kt` (812) | Nine colour overrides on top of the palette (swatch, effective hex, "overridden" marker, live preview card), reset-all; theme export/import as JSON text with a copy button and named validation failures plus delete of imported themes; and the reading surface — transcript-width chips limited to values `isTranscriptMaxWidth` accepts, adaptive questions, code ligatures, serif names, compact list. |
| **Practice log** | `core/practice/PracticeHistory.kt`, `core/app/PracticeHistoryController.kt`, `ui/PracticeHistory.kt` | A new **Practice** tab. The log is *derived* from transcripts, never stored twice: every clean `problem` pose with its statement/mode/hidden solution, the learner's `practice-thinking` text, and the `conclude` outcome/verdict. Errored poses never appear (the same clean-activation rule the turn pipeline uses), and deleting a session removes its problems with it. |
| **Error matrix** | `core/app/TurnFailure.kt`, `Chat.kt` | Turn failures are now classified once, in core, into model-refusal / key-refusal / auth / throttle / context / network / abort / unknown, each with a title, a body and the one action that fixes it. The chat renders them as a card between the transcript and the dock, with deep links to Models or Keys, retry where retry can help, and copy-details. **This closed a real hole**: refusals arrive as in-band `AgentEvent.Error` events (the SSE shape), which the old screen discarded. |
| **Abort confirmation** | `Chat.kt` | Stopping a live turn asks first, with wording that changes for a dock vs the composer. |
| **Compaction seams** | `Chat.kt` | `data-compaction` / `data-compaction-cut` parts were being projected by `core/view/View.kt` and drawn as empty user bubbles. They now render as divider lines that expand to the summary the tutor kept. |
| **Session stats** | `core/view/SessionStats.kt`, `Chat.kt` | Tokens, billed responses, cache reads/writes and reasoning, folded from the providers' own usage reports. Cost is deliberately absent: this build has no local pricer, and the sheet says so instead of inventing dollars. |
| **Dictation in every dock** | `ui/Docks.kt` | A mic on every answer field — question text, "something else", the reasoning field and practice thinking — not just the composer, and the composer no longer double-consumes a transcript while a dock is up. |

Routing: `App.kt` now owns nine settings routes (`Connections`, `Models`,
`Prompts`, `GraphDepth`, `ColorOverrides`, `ThemeTransfer`, `ReadingLayout`,
`Providers`, `Appearance`) behind one back stack, and the settings hub, the home
bar and the chat failure cards all deep-link into them.

Deliberate deviations recorded here rather than silently: nothing above uses a
WebView, a JS runtime or a network call at render time; every list is read from
the stores at entry.

## 2.6 Landed in the third slice (native plugin host)

The desktop's plugin system is JavaScript (API v1: Node backend + browser
frontend). The owner decided **native Kotlin SPI** for Android; this slice builds
the host and one real package.

| Piece | What it does |
|---|---|
| `core/plugins/spi/PluginSpi.kt` | Manifest (id/name/version/apiVersion), capability types (`PluginProblemType`, `PluginQuestionType`, `PluginGuidance`), `NativePlugin`, `PluginHost` with reserved ids, **package-atomic admission** (a bad manifest, a duplicate id, a colliding tool name or a throwing `capabilities()` refuses the whole package with a named reason), and `PluginRuntime` as the process-wide install point. |
| `core/plugins/spi/BuiltinPlugins.kt` | Drawing pad is live: a `drawing_problem` practice type with drawing-kind submissions, honest validators (a drawing problem needs a statement and a solution; a submission needs a sketch or a note), observations (`images`, `noteLength` — never a verdict), and practice guidance naming the tool. Flashcards / Coding questions / Rich code blocks are declared and reserved but marked unavailable, so the screen can say so instead of hiding them. |
| `core/ports/PluginStateStore` + `data/store/JsonPluginStateStore.kt` | The reference's `plugins-state.json`: flat id→enabled map, defensive parse (corrupt file ⇒ everything off), atomic write through `FileStore`. Every package, core included, defaults to **off**. |
| `core/app/PluginsController.kt` + `ui/PluginsScreen.kt` | List with a switch per package, the contribution line ("1 problem type · prompt guidance" / "not implemented in this build" / "refused: …"), the refusal reason in the error colour, and a preview of the exact prose the package adds. |
| `TeacherAgent.baseAgentOptions` | Appends enabled guidance to the composed prompt after a `---` separator, so a package's prose is separable and a disabled one leaves no trace. |

Verified: `PluginHostTest` (12 tests) covers default-off, enable→persist→publish,
reserved-id refusal (and the core package's right to its own id), throwing
registration, tool-name collisions, duplicate ids, manifest errors, unavailable
packages, guidance ordering, and the drawing package's validators/observations.

**Deliberately not in the SPI**: no filesystem or network handle (a compiled
package links what it wants; handing it a capability would only pretend to
sandbox it), no DOM/UI mount API (renderers are Compose composables the package
registers itself), and no external package loading (a `.jar` would be arbitrary
code with none of the reference's provenance story).

## 2.7 The model catalog is fetched, not bundled (bug fix)

**Symptom reported**: after adding an API key, Models showed no catalog.

**Cause**: the picker federates over the engine registry, and the registry only
ever contained the ONE custom OpenAI-compatible endpoint — the app had no model
list for any other provider. The desktop gets its list from pi-ai's build-time
snapshot of models.dev; Android has no pi-ai, so nothing was ever fetched.

**Fix** (`core/catalog/`):
- `ModelsDev.kt` — parse+project `https://models.dev/api.json` (one public,
  unauthenticated GET, ~0.6 MB gzipped). Only providers this build can actually
  stream are kept: `@ai-sdk/openai-compatible` / `@ai-sdk/openai` /
  OpenRouter → the ported OpenAI-compatible provider; `@ai-sdk/google` → the
  ported native Gemini provider. Everything else (Anthropic Messages, Bedrock,
  Vertex…) is **excluded rather than listed and then failing at the first
  token**. Provider-id aliases (`fireworks`→`fireworks-ai`,
  `together`→`togetherai`, `vercel-ai-gateway`→`vercel`, `kimi-coding`, …) and a
  base-URL fallback table cover the ids that differ and the entries without an
  `api` field.
- `ModelCatalogService.kt` — fetch, project, cache, and build `ProviderConnection`s
  for keyed providers; the on-disk cache is the compact projection (versioned,
  so an upgrade refetches instead of misreading), and **a failed fetch never
  clears the cache**.
- `core/net/HttpJson.kt` + `UrlConnectionHttpJson(Android)` — a bounded GET seam
  beside the SSE client (a catalog fetch is not a stream).
- `ports.ModelCatalogStore` / `data/store/JsonModelCatalogStore.kt` —
  `model-catalog.json` with `fetchedAt`.
- Wiring: `AndroidPlatform.createRuntime` installs the service and passes a lazy
  `extraConnections` lambda, so a keyed provider becomes a real provider in the
  registry — which is what makes `modelCatalog()` return its models. The app
  start path refreshes when the cache is missing or older than a week; the
  Models screen's refresh runs the same fetch and reports the result.

Verified: `ModelsDevCatalogTest` (12 tests) pins transport filtering, base-URL
fallback, cost/context/modality/effort mapping, alias resolution, keyed-only
connection building, refresh success/failure/cache-version behaviour and the
staleness policy.

## 3. Design system rules (apply to every new screen)

1. **Thumb-first**: primary action in the bottom third; destructive actions
   behind long-press or an explicit confirm.
2. **One bottom surface**: transcript + (dock | composer), never both.
3. **44dp minimum** hit target, 8dp minimum gap between adjacent targets.
4. **System chrome is the app's**: edge-to-edge, `statusBarsPadding` for bars,
   `navigationBarsPadding` for sheets/bottom bars, `imePadding` for input.
5. **Motion only explains**: 180–260ms slide+fade for routes, scale-in for
   scroll-to-bottom, no decorative loops. Respect the system animator scale
   (Compose does when using `tween` inside `AnimatedContent`).
6. **Haptics for state changes that are invisible**: long-press, send, grade,
   stop. Never on every tap.
7. **Colour comes from the palette**: no literal `Color(0x…)` outside
   `Palettes.kt` and the icon.
8. **Type does the hierarchy**: serif for titles/teacher prose, sans for UI,
   mono for code/ids. No all-caps except 10.5sp section labels.
9. **Empty states teach**: icon + one sentence of what to do + one action.
10. **Accessibility**: content descriptions on icon-only buttons (already),
    contrast from palette derivation, text scaling survives (no fixed-height
    text rows), touch targets independent of text size.

---

## 4. Gap inventory (everything missing, by area)

### 4.1 Providers, keys and models

**Status after §2.5**: P1, P2, P3, P4 and P9 landed; P5 works only for providers
whose key is present; P6's editor landed earlier (the endpoint form); P7 stays
unavailable on purpose and the UI says so; P8 has record-level support (the turn
gate honours a per-chat model) and lacks only the chat-bar chip.

Current: `ProvidersScreen` edits the **custom OpenAI-compatible endpoint only**
(`core/app/ProviderConfigController.kt`). The core already supports far more, and
the auth store is generic (`AuthStore.authVars()` → Keystore-backed map), so most
of the desktop section is *reachable today* with UI + a controller.

| # | Item | Reference | Core/data ready? | Plan |
|---|---|---|---|---|
| P1 | 33-provider key table (add-provider picker, masked rows, env-owned read-only, delete) | `components/settings/keys-section.tsx` | auth store yes; provider catalog needs port (`pi-ai` list → Kotlin table) | `KeysController` + `ConnectionsScreen` |
| P2 | Curated tool keys: Tavily, Brave, Exa, Firecrawl, Ollama (search) + Deepgram (dictation) | same file, `AUTH_KEYS` | `agent/tools/Web.kt` + `service/SearchService.kt` fully ported | rows + availability chips |
| P3 | Model **slots**: Strong / Cheap / Vision with model + thinking level + cache retention | `agent-section.tsx` §Models | `core/service/ModelCatalog.kt`, `ModelsSettings` | model picker sheet per slot |
| P4 | **13 background roles** with per-role overrides | `src/core/settings.ts` `BackgroundModelRole` | enums + `ROLE_SLOT` ported | "Advanced roles" screen |
| P5 | Model catalog refresh + per-model cost/context/modality display | `/api/models` | `catalog()` + DTOs ported; needs provider registry wiring | refresh action, picker rows |
| P6 | Custom endpoint: model discovery + per-model budget overrides | `keys-section` custom block | `CustomModel`, `CustomModelOverride` ported | extend editor |
| P7 | Subscriptions: ChatGPT, Claude Code, Copilot, Grok | `subscription-connections.tsx`, `chatgpt-connection.tsx` | stubs (`NATIVE_SUBSCRIPTIONS`, `CatalogSeams`) | Phase 5; ChatGPT OAuth + Claude CLI are desktop-only → mark unavailable honestly |
| P8 | Per-session model override in chat | `model-picker.tsx` | `ChatSettings` ported | chip in chat bar → sheet |
| P9 | Refusal cards: `ModelsNotConfigured`, `ProviderKeyMissing` with actions | error surfaces | pure functions ported (`modelsNotConfigured`, `providerKeyMissing`) | render in chat, deep-link to the exact row |

**Why this is P1 not P0**: the endpoint form already makes the app *usable* with
one provider; the table is breadth, and it needs the provider catalog port before
it can be honest about 33 rows.

### 4.2 Practice modes

**Status after §2.5**: A1 landed as the Practice tab (§2.5), A6's outcome card
landed as the status pill on each entry. A2 (flashcard generation), A3 (code
answers), A4 (drawing answers) and A5 (syntax highlighting) remain.

Current: native practice dock only (thinking-first), plus quiz/explain questions.

| # | Item | Reference | Android approach |
|---|---|---|---|
| A1 | Practice record persistence + review of past problems | `components/practice-cards.tsx` | Room table + a "Practice" tab history |
| A2 | Flashcards (spaced repetition) | `plugins/flashcards` | **native**: review queue + card generation from graph (FSRS already ported) |
| A3 | Coding questions (code editor + test runs) | `plugins/coding-questions` | native code block + no test execution on device (state the limit) |
| A4 | Drawing pad answers | `plugins/drawing-pad` | Canvas capture → image attachment |
| A5 | Rich code blocks (syntax highlighting) | `plugins/rich-code-blocks` | AnnotatedString highlighter, no WebView |
| A6 | Problem "mode badge" + conclusion card | `practice-dock.tsx`, `ConcludeCard` | render `tool-conclude` as a card instead of a pill |

### 4.3 Dictation & speech

**Status after §2.5**: D3 landed — the mic is on every answer field, not just the
composer. D1 (Deepgram streaming) and D2 (Nova-3 language table) remain; the
on-device recognizer follows the device language, and the UI does not pretend
there is a per-app choice.

Current: Android `SpeechRecognizer` (`platform/AndroidDictation.kt`), TTS.

| # | Item | Reference | Android approach |
|---|---|---|---|
| D1 | Streaming dictation via Deepgram Nova-3, short-lived token | `app/api/stt/token/route.ts`, `components/dictation.tsx` | OkHttp WebSocket + `DEEPGRAM_API_KEY` from auth store; keep on-device as the offline fallback |
| D2 | Dictation language setting (Nova-3 codes + multi) | `components/dictation-language.tsx` | `DictationSettings.language` ported → settings row |
| D3 | Dictation into answer docks (not just composer) | `plugin-dictation.tsx` | mic button on every `LhTextField` |
| D4 | Read-aloud controls (rate/voice) | `reading-thinking.tsx` | extend `SpeechOutput` with voice picker |

### 4.4 Search

**Status after §2.5**: S1 and S2 landed — the five engines are key rows and the
Connections header names the live engine or says to add a key. S3 (citation
chips in lessons) remains.

Current: **engine logic fully ported and working** (`SearchService` reads keys and
pins); there is simply no way to enter a key. Fastest parity win in the app.

| # | Item | Plan |
|---|---|---|
| S1 | Key rows for Tavily / Brave / Exa / Firecrawl / Ollama | reuse `ConnectionsScreen` |
| S2 | Engine preference + availability status | `searchStatus()` → settings row ("live via Tavily" / "add a key") |
| S3 | Web fetch/citation rendering in lessons | citation chips + source sheet |

### 4.5 Prompt overrides

**Status after §2.5**: O1, O2 and O3 all landed.

Core ports: `core/agent/prompts/Prompts.kt`, `core/prompt/PromptSegments.kt`,
`data/store/JsonPromptOverrideStore.kt`. Missing: the surface.

| # | Item | Reference |
|---|---|---|
| O1 | Segment list grouped Teacher / Prober / Practice / Shared with switches | `agent-section.tsx` §Prompts |
| O2 | Per-segment editor (read default, write override, delete, reset) | `prompt-segment-dialog.tsx` |
| O3 | "Reset all overrides" | same |

### 4.6 Plugins

The desktop plugin API v1 is **JS on both sides** (backend in Node, frontend in the
page; `docs/plugin-architecture.md`). A native Android app cannot execute those
packages without embedding a JS engine.

**Decision required** (see §9): recommended path is a **Kotlin plugin SPI** for
core capability parity, not a JS runtime:

| # | Item | Approach |
|---|---|---|
| PL1 | `core/plugins` SPI: manifest (id/name/version/settings schema), question + problem providers, dock renderers, agent tool contributions | Kotlin interfaces; no dynamic code loading (Play policy + no JS) |
| PL2 | Core plugin parity: flashcards, coding-question, drawing-pad, rich-code | implemented against the SPI as modules |
| PL3 | Plugin settings surface (per-plugin page) | `PluginSettingsRegistry` → settings hub rows |
| PL4 | Community plugins | out of scope on Android unless the user wants a QuickJS sandbox (heavy, slow, security surface) |

### 4.7 Chat surface details still missing

**Status after §2.5**: compaction dividers and the stats bar landed. Everything
else in this list is still open; the folders item can reuse
`JsonSourceOrganizationStore` as noted.

Reference components with no Android counterpart yet:

- Session **folders**, drag-to-move, folder delete, session search across tree
  (`sidebar.tsx`, `sidebar-folders.tsx`) — `JsonSourceOrganizationStore` already
  ported.
- **Citations**: chips, source sheet, comment editor (`citation-*.tsx`) — core
  `citations/Citations.kt` ported.
- **Mermaid** plan/diagram rendering (`mermaid-render.ts`) — needs a native
  parser/renderer or a static-image path; scope it explicitly.
- **Compaction divider** (`compaction-divider.tsx`) — core compaction ported.
- **Side thread** (clarification chat) (`side-thread.tsx`) — `SideChatService`
  ported.
- **Steering / queued messages** (`queued-steers.tsx`) — core supports.
- **Find in session** (`session-find.tsx`).
- **Attachments / images** (`attach-files-button.tsx`, `submitted-images.tsx`) —
  `ShareIntentImporter` + image snapshots exist; composer picker missing.
- **Activity dock / jobs** (`activity-dock.tsx`) — jobs + notifications exist.
- **Stats bar** (tokens, cost, cache hit rate) — `costs/CostSummary.kt` ported.
- **Keyboard shortcuts** (`keyboard-shortcuts.tsx`) → Android: hardware keyboard
  + volume-key shortcuts where sensible; not a priority on phones.
- **Update banner** — Play handles updates; drop.

### 4.8 Error handling

**Status after §2.5**: the rows for turn failure, abort, missing model, missing
key, provider HTTP errors, dictation failure, search unavailable, import failure
and app lock now have surfaces (the first five through `TurnFailure`). Still
open: offline banner, job-failure activity dock, one-shot Keystore failure
notice.

Every one of these is a real state the core already returns:

| State | Where | UI today | Needs |
|---|---|---|---|
| Turn failure | `service.send` flow | snackbar (new) | retry action + "copy details" |
| Abort | user stop | stop button (new) | confirmation when tools are mid-run |
| Missing model / key | `modelsNotConfigured`, `providerKeyMissing` | none | in-chat card → deep link |
| Provider HTTP errors (401/429/5xx) | provider adapters | snackbar text | typed error card with fix hint |
| Dictation failure | `DictationState.Failed` | inline (new) | "open settings" when permission denied |
| Search unavailable | `searchStatus()` | not shown | provider row + tool hint |
| Import failure | `NotesImportResult.Failed` | dialog (kept) | retry + partial-merge report |
| Job failure / stale job | `jobs` + WorkManager | notification only | activity dock |
| Storage / Keystore failure | `AndroidAuthStore` catches | silent | surface once, not every call |
| App lock unavailable | `AppLock.available` | text | disable row + explain |
| Offline | any network call | unhandled | offline banner + queue hint |

### 4.9 Settings inventory vs reference

Reference sections (`components/settings/settings-dialog.tsx:67-73`): Providers,
Agent, Appearance, Graph, Keyboard, General + Core plugins + Community plugins +
per-plugin pages.

Android after this slice: Appearance, Agent (graph + tools), Providers, Security,
About. Missing: **Graph advanced** (extraction chunk budget), **Keyboard**
(n/a on touch), **General** (cache retention / updates), **Prompts**, **Plugins**,
**Model catalog**, **roles**, **subscriptions**, **dictation language**,
**search engine**, **file access folders**.

---

## 5. Phases

Each phase is a commit-sized slice with a test story. Estimates assume one focused
session per phase. The exhaustive per-capability matrix lives in
[`FEATURE_GAP_AUDIT.md`](FEATURE_GAP_AUDIT.md).

### Phase 0 — Transcript rendering · **landed**

The lesson body is markdown; it rendered as plain `Text()` until this slice.

1. `ui/Markdown.kt`: paragraphs, headings, lists, quotes, emphasis, inline code,
   fenced code (language label, copy), rules, links.
2. Math: `core/export/MathDelims.kt` is ported — add inline/display spans with a
   serif italic fallback for unsupported symbols.
3. Image parts: decode `LhViewPart.image` (base64) → `Image` with a pinch-zoom
   sheet; keep a graceful placeholder on decode failure.
4. Acceptance: the reference's own lesson fixtures render with headings, lists,
   code and math; a 4k-word lesson scrolls at 60fps.

**Shipped**: `ui/md/MarkdownModel.kt` (parser: headings, nested lists, quotes,
fenced code, tables + alignment, rules, images, inline/display math),
`ui/md/Tex.kt` (Unicode fallback for TeX), `ui/md/Markdown.kt` (renderer with
copy affordances and clickable links), `ui/Images.kt` + Android decoder
(downsampled decode, full-screen pinch-zoom). Wired into teacher prose, user
bubbles, question and practice text. `MarkdownParseTest` pins 16 cases.
Open: syntax highlighting, mermaid, HTML, footnotes.

### Phase 1 — Connections (providers & keys) · **landed**

The catalog is **already ported**: `core/service/Keys.kt` carries
`AUTH_PROVIDER_KEYS` (37 providers) + `AUTH_KEYS` (Deepgram/Tavily/Brave/Exa/
Firecrawl/Ollama) with `keyStatuses()`, `keyValue()`, save/delete and env-shadow
semantics. This phase is the surface only.

1. `core/app/KeysController.kt`: masked status rows, save (shape-gated), delete,
   env-owned read-only.
2. `ui/ConnectionsScreen.kt`: grouped rows (providers / search / dictation /
   subscriptions), add-provider sheet with fuzzy search, inline paste field,
   status chips ("saved", "from environment", "missing").
3. Search engine row reads `searchStatus()` and names the live engine.
4. Acceptance: a Tavily key activates search without restart; a provider key
   makes its models appear in the catalog; delete returns the row to "add".

**Shipped**: `ConnectionsController` + `ConnectionsScreen`; the hub, the home
bar and every key-refusal card deep-link here. `ConnectionsControllerTest`
pins save/delete/reject/env-shadow/sort behaviour.
**Open**: subscriptions (P7) stay unavailable on purpose — ChatGPT OAuth and the
Claude Code CLI have no device equivalent.


### Phase 2 — Models · **landed**

1. Wire `:data` provider registry into `ModelCatalog` (keyed providers only).
2. `ui/ModelPickerScreen.kt`: slot tabs (Strong/Cheap/Vision), search, rows with
   context/cost/modality/thinking badges, refresh action.
3. Write `ModelsSettings` slots + thinking level + cache retention; surface
   validation refusals inline.
4. Advanced: 13 background roles, each defaulting to its tier slot.
5. Chat bar model chip → per-session `ChatSettings` override.
6. Acceptance: pick a strong model → new session uses it (assert on the built
   engine); unset → `ModelsNotConfigured` card appears with a tap-through.

**Shipped**: `ModelsController` + `ModelsScreen` (slots, thinking, cache
retention, six role overrides, catalog list with cost/context/modality badges,
refresh). Selection writes the same `models` record the turn gate reads, so a
pick is live on the next turn — no restart.
**Open**: per-session model override in the chat bar (P8) — the record field
(`ChatSettings`) exists and is honoured by the turn gate; only the chip is
missing. Model-catalog *refresh* is best-effort: with no keyed provider it
returns an empty list and the screen says so.

### Phase 3 — Appearance completion · **landed except fonts**

1. Per-colour overrides (`AppearanceColorOverrides`) with the 12-field editor,
   live preview, reset-all.
2. Custom theme import/export (file picker + `ThemeStore`; `sanitizeThemeFile`
   already rejects bad files with a named key).
3. Font family picker (bundled: Serif/Sans/Mono + system families via
   `FontFamily` list; no `queryLocalFonts` equivalent).
4. Code ligatures toggle (needs a mono font that ships ligatures — pick one and
   licence it).
5. Transcript width / adaptive questions: map to a max content width on tablets.
6. Acceptance: a chosen palette + 3 overrides survives process death; exported
   JSON re-imports identically.

**Shipped**: colour overrides (9 slots, live preview, reset-all), theme
export/import as JSON text with named validation failures and imported-theme
management, and the reading surface (transcript width, adaptive questions, code
ligatures, serif names, compact list). `AppearanceControllerTest` round-trips an
export through `sanitizeThemeFile` and pins the width/hex validators.
**Open**: font-family picker and a bundled ligature mono font (Q4 below —
licensing), which is why the ligature switch is stored but the UI says the font
is not shipped yet.

### Phase 4 — Prompts & agent depth · **landed (except file-access folders)**

1. `ui/PromptsScreen.kt`: sections, switches (`agent.prompts[path]`), segment
   editor reading the packaged default, writing overrides, delete/reset.
2. Graph advanced: extraction chunk budget (floor 4096), rendering switch.
3. File access restriction (folders list) — needs SAF folder picker; scope as
   "allowed folders" with `DocumentFile` persisted URIs.
4. Acceptance: toggling a segment changes the built prompt (assert on
   `PromptComposer` output); override text round-trips.

**Shipped**: `PromptsController` + `PromptsScreen` (sections, switches, editor
with the read-only default above the override, delete/reset-all, per-agent
composed preview with copy) and `GraphDepthController` +
`GraphSettingsScreen` (chunk budget with core's floor, canvas switch).
**Open**: file-access folders (needs SAF persisted URIs and a policy story) —
not built, and the settings hub says nothing pretends otherwise.

### Phase 5 — Practice & review depth · **history landed; generation open**

1. Practice history (Room table + list in the Practice flow).
2. Card generation from graph nodes (native flashcards) + review badges.
3. Conclude card, problem-mode badges, per-problem stats.
4. Drawing answer (Canvas → PNG) and code answers (mono editor, no execution).
5. Acceptance: finish a practice problem → appears in history with thinking text;
   generated card enters the FSRS queue.

**Shipped**: the Practice tab and `PracticeHistory` fold — every clean pose with
its statement, mode, thinking, verdict and revealed solution, grouped by
session, plus the Conclude outcome as a status pill. 8 unit tests.
**Open**: card *generation* from graph nodes (A2), the drawing-pad answer (A4),
code answers with no execution (A3) and rich-code highlighting (A5).

### Phase 6 — Chat completeness · **3 of 7 landed**

1. Folder tree + drag-to-move + session search (uses `sourceOrganization` store).
2. Citations: chips in prose, source sheet, "open source".
3. Compaction divider + stats bar (tokens/cost/cache).
4. Attachments: camera/gallery picker, image parts render, PDF attach.
5. Side thread (clarification) as a bottom sheet over the chat.
6. Steers (queued message while busy) + abort confirmation.
7. Mermaid: decide (a) skip with a plain-text fallback, or (b) tiny native
   renderer for the subset the plan tool emits. Recommend (a) first.

**Shipped**: compaction seams (tap to read the summary the tutor kept) and the
session stats sheet (tokens, billed responses, cache reads/writes, reasoning).
The error card, abort confirmation and dictation-in-docks from §4.8 also landed
with this slice.
**Open**: folder tree + drag-to-move, citations (chips + source sheet),
attachments picker, side thread, queued steers, find-in-session, activity dock.
Each is a route-sized job on top of stores that already exist.

### Phase 7 — Plugins (native SPI) · **host + drawing package landed**

**Decision (owner): native Kotlin SPI.** The desktop's JavaScript API v1 is not
hostable on Android without a runtime the phone app cannot pay for; the SPI keeps
the host's contract *shape* (identity, enable state, atomic admission, prompt
contribution) and replaces the runtime with compiled packages.

**Shipped**: `core/plugins/spi/PluginSpi.kt` (manifest, capabilities, problem
types, guidance, `PluginHost` admission, `PluginRuntime`) +
`core/plugins/spi/BuiltinPlugins.kt` (Drawing pad live; Flashcards, Coding
questions and Rich code blocks declared and reserved, marked unavailable) +
`ports.PluginStateStore` / `data/store/JsonPluginStateStore.kt` (the reference's
`plugins-state.json`, defaulting every package to off) + `core/app/PluginsController.kt`
+ `ui/PluginsScreen.kt` (a switch per package, the contribution line, refusal
text, prompt-text preview) + the agent hook in `TeacherAgent.baseAgentOptions`,
which appends enabled guidance to the composed prompt. 12 tests in `PluginHostTest`.

**Open**: the drawing editor in the practice dock (the submission path already
carries images; the canvas and the type-aware dock are next), plugin-contributed
tools reaching the agent's tool list, flashcards generation into the FSRS queue,
and coding questions.

### Phase 8 — Dictation & speech streaming · ~1–2 sessions

Deepgram WebSocket + token mint from the Keystore key, language setting, mic in
every dock, voice picker. Keep `SpeechRecognizer` as the offline path and label
which one is in use.

### Phase 9 — Hardening · ~1–2 sessions

Error matrix from §4.8, offline banner, crash-free session smoke, TalkBack pass,
font-scale 200% pass, dark/light pass per palette, release-size trim
(`minifyEnabled` + ABI splits: the debug APK is 74 MB, release should be ~20 MB).

---

## 6. Test plan

| Layer | What | How |
|---|---|---|
| Core | every new controller (keys, models, prompts, graph depth, appearance depth) | `commonTest` with in-memory stores: `ConnectionsControllerTest`, `ModelsControllerTest`, `PromptsControllerTest`, `GraphDepthControllerTest`, `AppearanceControllerTest`, `TurnFailureTest`, `PracticeHistoryTest`, `SessionStatsTest` — 48 new tests, 1044 total, 0 failures |
| Theme | palette derivation (contrast ≥ 4.5 for body text on background/surface), mode flip, override precedence | `PalettesTest` in `composeApp/commonTest` (no Android) |
| Nav | route stack semantics (push/pop/notification) | extract `NavStack` from `App.kt` into a plain class + tests |
| UI smoke | home → chat → question → submit, settings → theme change | Compose UI test on an emulator (`androidTest`) |
| Device | light/dark per palette, 200% font, RTL, hardware back, predictive back | manual matrix (below) |
| Regression | `:core:jvmTest` + `assembleDebug` on every commit | existing CI |

Device matrix: Pixel-class 6" (primary), small 5" (text overflow), tablet
(transcript width), Android 8.0 (minSdk 26, no predictive back), Android 14/15
(predictive back, themed icons, foreground service types), RTL locale.

---

## 7. Sequencing (what to do next, in order)

**Done, in this order**: Phase 0 (transcript) → Phase 1 (Connections) →
Phase 2 (Models) → Phase 4 (Prompts + graph depth) → Phase 3 (Appearance minus
fonts) → Phase 5's history half → the error/abort/compaction/stats parts of
Phase 6 and §4.8.

**Remaining, in the order I would take them**:

1. **Chat depth** (Phase 6's open half): folders + session search (the store is
   ported), citations (chips + source sheet), attachments picker, side thread,
   queued steers, find-in-session. Highest user-visible value left; no new
   platform risk.
2. **Practice generation** (Phase 5's open half): flashcards from graph nodes
   into the FSRS queue, drawing answers, code answers without execution.
3. **Dictation streaming** (Phase 8): Deepgram WebSocket + short-lived token
   minted from the Keystore key, with `SpeechRecognizer` kept as the offline
   path and the UI naming which one is live.
4. **Plugin features** (Phase 7's remainder) — the drawing dock editor, then
   flashcards generation, which also finishes Phase 5's open half.
5. **Hardening** (Phase 9): offline banner, job-failure dock, TalkBack pass,
   font-scale 200%, and the release trim (`minifyEnabled` + ABI splits; the
   debug APK is 75 MB, release should land near 20 MB).
6. **Per-session model chip** (P8) — small, do it whenever the chat bar is next
   touched.
7. **Mermaid** — still a decision, still recommend the plain-text fallback.

---

## 8. Deviations to record in `RECONCILIATION.md`

- `appearance.themeMode` (`system|light|dark`) — Android-only key; desktop theme
  declares its mode.
- Palettes authored as one side + tonal derivation — desktop ships fixed sides.
- Plugin host: Kotlin SPI instead of JS API v1 (pending decision).
- Mermaid: plain-text fallback unless a native renderer is approved.
- Subscriptions: ChatGPT OAuth / Claude Code CLI are unavailable on device.
- **Theme exchange is JSON text, not a file picker** (`ThemeTransferScreen`):
  Android has no equivalent of the desktop's `queryLocalFonts`/file dialogs in
  commonMain, so copy/paste is the honest transport.
- **Cost is not shown**: `SessionStats` reports tokens and cache only. Pricing a
  session locally would need a pricer wired into the UI layer, and the record can
  span model switches — so the sheet points at the provider dashboard instead.
- **Practice history is derived, not stored** (`core/practice/PracticeHistory.kt`):
  no practice table exists on Android; the transcript is the ledger.

## 9. Open decisions (need the user)

None of these block what landed; each blocks a phase.

1. ~~**Plugins**: native Kotlin SPI vs embedded JS runtime.~~ **Decided: native
   Kotlin SPI**, and the host now exists (Phase 7). The remaining plugin work is
   feature work, not a decision.
   Android cannot run the desktop's JS plugin packages without a runtime, and the
   three core plugin capabilities (flashcards, coding questions, drawing) are
   cheaper as native features — which is why practice generation is sequenced
   before plugins.
2. **Mermaid**: text fallback or invest in a native renderer?
3. **Search/fetch**: keep BYOK only, or add a proxy for users without keys?
4. **Fonts**: may the app bundle a licensed mono font for code ligatures?

---

## 10. Non-goals on Android

- Electron auto-update (Play handles it for store builds; GitHub builds update
  by reinstall).
- Desktop keyboard shortcut parity (⌘K etc. have no phone meaning).
- Local-font enumeration (`window.queryLocalFonts` has no Android equivalent).
- Executing arbitrary JS plugin backends.
