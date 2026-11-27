# LearnHarness → Android Native Port — Detailed Plan

> **Repo:** https://github.com/amosblomqvist/learnharness (AGPL-3.0)
> **App:** an AI "agent harness for learning" — adaptive teaching, practice, and a persistent knowledge graph.
> **Current stack:** Next.js 16 (React 19) server + Electron desktop host + TypeScript, built on the MIT-licensed `@earendil-works/pi-agent-core` / `pi-ai` SDK.
> **Goal of this document:** a concrete, staged plan to port the product to Android **natively** (Kotlin).

---

## 1. Executive summary

LearnHarness is not a thin chat wrapper. It is a **stateful agent runtime** with a carefully engineered turn lifecycle, an extraction pipeline that builds a persistent knowledge graph, and a filesystem-backed persistence model. The UI is a projection of a server-owned conversation record; the server does the real work.

Porting it to Android means reproducing three things that currently live in a Node.js process:

1. **The agent loop** (model streaming, tool calling, steering, turn lifecycle) — today provided by `pi-agent-core`.
2. **The domain logic** (turn validation/recovery, message projection, question/problem contracts, graph derivation) — today in `src/core/` and `src/agent/` (mostly framework-independent TypeScript).
3. **The persistence + background work layer** (chats, jobs, graph ledgers, settings, auth) — today JSON/JSONL files.

The good news: the *hard-won* logic in `src/core/` and the agent prompts are plain, portable artifacts. The agent loop is conceptually simple to reimplement in Kotlin. The UI is the largest single surface.

The honest caveat: this is a **large** project. A faithful native port is a multi-month effort for an experienced team. This plan sequences the work so a usable v1 (teaching + practice + knowledge graph + core providers) ships first, with advanced features (plugins, research, PDF, demos) following.

---

## 2. Repository analysis — what actually needs porting

### 2.1 Architecture (as-is)

```
┌─────────────────────────────────────────────────────────────┐
│  Electron main (electron/)  — desktop shell, updater, keys   │
│  ┌───────────────────────────────────────────────────────┐  │
│  │  Next.js server (Node)  — owns agent runs & persistence│  │
│  │  ┌─────────────────────────────────────────────────┐  │  │
│  │  │  app/            HTTP transport (api/chat, etc.)│  │  │
│  │  │  src/server/     chat-handler, jobs, stores,     │  │  │
│  │  │                  side-chat, plugins host         │  │  │
│  │  │  src/agent/      agent construction, tools,      │  │  │
│  │  │                  providers, prompts, subagents   │  │  │
│  │  │  src/core/       contracts, projections, graph,  │  │  │
│  │  │                  input events (PURE LOGIC)       │  │  │
│  │  │  src/store/      fs adapters (JSON/JSONL)        │  │  │
│  │  └─────────────────────────────────────────────────┘  │  │
│  └───────────────────────────────────────────────────────┘  │
│  React client (components/) — session-core, chat, graph     │
└─────────────────────────────────────────────────────────────┘
```

### 2.2 Module-by-module port map

| Source area | What it is | Portability | Android destination |
|---|---|---|---|
| `src/core/ports.ts` | Hexagonal storage interfaces (ChatStore, GraphStore, JobStore, SettingsStore, AuthStore…) | **High** — pure interfaces | Kotlin `interface` per store |
| `src/core/contracts.ts` | Record/type shapes (ChatRecord, GraphNode, GraphChain, JobRecord…) | **High** | Kotlin data classes / `@Serializable` |
| `src/core/input-events.ts` | Input taxonomy + validation (`text`, `answer`, `thinking`, `retry`, `next`, `dismiss`…) | **High** — pure | Kotlin sealed classes + validators |
| `src/core/native-messages.ts` | Native message list + model-facing projection (`toLlmMessages`) | **High** — pure | Kotlin |
| `src/core/view.ts` | Record → UI view projection (docks, artifacts) | **High** — pure | Kotlin (feeds Compose state) |
| `src/core/graph.ts` | Graph snapshot derivation (edges from chains, clusters) | **High** — pure | Kotlin |
| `src/core/coverage.ts`, `layout.ts`, `graph-deletion.ts`, `question-core.ts`, `pending.ts`, `settings.ts`, `themes.ts` | Domain algorithms | **High** — pure | Kotlin |
| `src/agent/prompts/**` | System prompts (markdown) | **Trivial** — copy verbatim | Android assets |
| `src/agent/teacher-agent.ts` | Agent construction (Prober/Teacher/Practitioner) | **Medium** — reimplement against Kotlin agent loop | Kotlin |
| `src/agent/tools.ts`, `tools/**` | Tool registry + execution | **Medium** — reimplement | Kotlin |
| `src/agent/models.ts` | Provider/engine resolution | **Medium** — replace with Kotlin LLM client | Kotlin + OkHttp |
| `src/agent/subagents/**` | Research, extraction, demos, visuals, PDF | **Medium-High** — reimplement | Kotlin + WorkManager |
| `src/server/chat-handler.ts` | Turn orchestration, liveness, settlement | **High** — reimplement (the trickiest logic) | Kotlin |
| `src/server/jobs.ts` | Background job delivery | **High** — reimplement | Kotlin + WorkManager |
| `src/store/**` | FS adapters | **Medium** — replace with Room/SQLite | Room DAOs |
| `components/**` | React UI (chat, graph, plan, settings) | **None** — rewrite | Jetpack Compose |
| `electron/**` | Desktop shell | **None** — drop | N/A |
| `plugins/**` | Trusted local plugin host | **Low** — defer/simplify | Defer (see §10) |

### 2.3 The agent loop (what `pi-agent-core` gives us)

`pi-agent-core`'s `Agent` is the runtime the whole app rides on. Its responsibilities, all of which a Kotlin reimplementation must reproduce:

- Build an agent from `systemPrompt + model + tools + initial messages`.
- Stream model output; emit fine-grained events (`text_delta`, `tool_call`, `message_end`…).
- Parse tool calls from the model, execute tools, feed results back into the next request.
- **Steering** — inject mid-turn learner messages at response boundaries.
- Hooks: `finishTurn` (stop rule), `convertToLlm` (message projection), `prepareRequest` (context validation/usage tagging), `prepareNextTurnWithContext` (context updates between calls).
- Thinking-level handling, usage capture, abort semantics.

LearnHarness adds its own turn lifecycle on top (input event → write-ahead save → rebuild agent from record → run → settle → stream), plus the **question stop rule** (a resolved `quiz`/`ask_user_question`/`problem` pose ends the turn).

**Port decision:** reimplement this loop in Kotlin. It is a well-bounded state machine (~a few hundred lines for the core loop; the complexity is in faithful recovery semantics). Do **not** attempt to run the TS SDK on-device for the native path (see §3).

### 2.4 The knowledge graph pipeline

Post-hoc extraction from teacher prose/imported notes: **Extractor → Auditor → deterministic Merge → ledgers → canvas view.**

- Extractor/Auditor are LLM-driven (prompted subagents).
- Merge is deterministic and pure (`src/core/graph.ts` + merge logic).
- Storage is append-only JSONL ledgers (`nodes`, `chains`, `sessions`, `coverage`) + JSON maps (`sources`, `positions`, `render-settings`).

This maps cleanly: LLM calls via the Kotlin client, deterministic merge ported to Kotlin, ledgers → SQLite tables (or keep append-only JSONL in app files dir for byte-compatibility with desktop exports — see §8).

---

## 3. Porting strategy — options & recommendation

### Option A — Full native Kotlin (recommended)
Jetpack Compose UI + Kotlin reimplementation of the agent loop, domain logic, storage, and background work. No Node, no WebView, no JS engine.

- **Pros:** true native (size, perf, battery, Play review friendliness, accessibility, Material You), full control, no runtime licensing/APK-bloat from a JS engine, best long-term.
- **Cons:** largest effort; risk of subtle behavioral divergence from the reference; must reimplement the agent loop faithfully.
- **Effort (rough):** 5–8 developer-months to feature parity minus plugins; a v1 core in ~2–3 months.

### Option B — Hybrid: embedded Node (nodejs-mobile) + native Compose UI
Run the existing TS server inside `nodejs-mobile`, expose it over a local socket/HTTP, build a native Compose UI that talks to it.

- **Pros:** reuses ~100% of proven logic; fastest path to a working app; native UI.
- **Cons:** ships a Node runtime (~30–60 MB APK bloat), background-execution headaches on Android (Doze), "native" only at the UI layer, AGPL/Node packaging complexity, harder Play review, ongoing divergence risk.
- **Effort:** ~1–2 developer-months to a working app, but perpetual maintenance of the Node bridge.

### Option C — WebView wrapper (Capacitor/Cordova/TWA)
Package the existing web app in a WebView.

- **Pros:** trivial, instant.
- **Cons:** not native; poor UX/perf; doesn't satisfy the request.

### Recommendation — **DECIDED: Option A (full native Kotlin)**

**Locked decision:** full native Kotlin reimplementation — Compose Multiplatform UI + Kotlin agent loop, domain logic, Room persistence, and WorkManager background work. No Node, no WebView.

**Locked decision:** **Compose Multiplatform** (not Android-only Jetpack Compose). The Kotlin domain/agent logic is 100% shareable; only the UI layer and platform services (speech, files, notifications) are Android-specific. This keeps iOS/macOS/desktop open as future targets without a second rewrite.

Rationale recap: Option A is the largest effort but the only path that yields a true native product (size, perf, battery, Play review friendliness, accessibility, Material You, no JS-engine APK bloat). Option B (embedded Node) remains a documented fallback only if a demo is needed on a very short clock.

---

## 4. Target Android architecture

Mirror the reference's hexagonal split so core logic stays framework-free and testable.

```
app/                              (Compose Multiplatform UI + DI wiring)
├── ui/                           (screens: sessions, chat, plan, graph, settings)
│   ├── session/  chat/  plan/  graph/  practice/  settings/
│   └── theme/                    (Material You + custom themes)
├── di/                           (composition root)
├── MainActivity.kt / NavGraph.kt

core/                             (PURE Kotlin — no Android imports)
├── model/                        (contracts: ChatRecord, GraphNode, ...)
├── ports/                        (store interfaces)
├── input/                        (input-event taxonomy + validation)
├── messages/                     (native message + toLlmMessages projection)
├── view/                         (record → UI projection)
├── graph/                        (snapshot derivation, merge, layout, deletion)
├── question/  practice/  settings/  themes/
└── agent/                        (Kotlin agent loop + construction + tools)
    ├── loop/                     (Agent state machine — replaces pi-agent-core)
    ├── tools/
    ├── prompts/                  (assets: prober/teacher/practice/shared)
    ├── llm/                      (provider client: OpenAI/Anthropic/Google/...)
    └── subagents/                (extraction, research, ...)

data/                             (Android-bound adapters)
├── db/                           (Room: chats, jobs, graph ledgers, sources)
├── prefs/                        (DataStore: settings; EncryptedSharedPrefs: keys)
├── files/                        (image snapshots, PDFs, exported JSON)
└── work/                         (WorkManager: research/extraction/jobs)

platform/                         (Android services: speech, notifications, camera)
```

Key principles:
- **One writer per store** (same discipline as the reference).
- **The persisted record is the source of truth**; the agent is rebuilt from it each turn and discarded at turn end (stateless per-turn engine — same as reference).
- **Write-ahead input** before inference; failed writes refuse inference.
- Core has **zero Android imports** → unit-testable with plain Kotlin + fake ports (same testing philosophy as the reference's injected engines).

---

## 5. Detailed phased plan

Estimates are rough, in developer-weeks, for one experienced Android+LLM dev.

### Phase 0 — Decision & scaffolding (~1 wk)
- Finalize strategy (native vs hybrid), UI framework (Compose vs CMP), v1 scope, providers.
- Set up Gradle project, Kotlin, Compose, Hilt, Room, OkHttp, kotlinx.serialization, Coroutines/Flow.
- CI (GitHub Actions), lint (ktlint/detekt), test harness.
- **Port the prompts verbatim** into `core/agent/prompts/` assets (prober, teacher, practice, shared fragments, `system-prompt.md`). These are text and portable today — the single highest-leverage artifact.
- **Deliverable:** building app shell, prompts loaded and parsed.

### Phase 1 — Core domain port (~3–4 wks)
Port the pure `src/core/` layer 1:1 (this is deterministic, testable, and framework-free):
- Contracts/records → Kotlin `@Serializable` data classes.
- Input-event taxonomy + validation (`parseChatInput`, `inputAppends`, `dismissAppends`, `retryDrops`).
- Native message list + `toLlmMessages` (model-facing projection incl. compaction cut, interrupted-pair repair).
- View projection (`projectView`) → drives Compose state.
- Question/problem contracts, pending/dangling detection, practice gate.
- Settings resolution, themes.
- **Port the corresponding tests** (`tests/*.test.ts`) to Kotlin unit tests — they are the executable spec of the tricky semantics.
- **Deliverable:** core logic green against ported tests; no UI yet.

### Phase 2 — Persistence layer (~2 wks)
- Room schema for: chats (record + messages + image snapshots + side chats + usage log), jobs, graph ledgers (nodes/chains/sessions/coverage), sources, positions, render settings.
- Stores implementing `core/ports/` interfaces (ChatStore, GraphStore, JobStore, SettingsStore, AuthStore, PromptOverrideStore, ThemeStore).
- Settings via DataStore; API keys via Android Keystore-backed EncryptedSharedPreferences (not plaintext — see §12).
- Optional: keep an **export/import** path that reads/writes the desktop JSON/JSONL format for migration (§8).
- **Deliverable:** CRUD + golden-fixture compatibility tests pass.

### Phase 3 — LLM provider layer (~2 wks)
- `core/agent/llm/` client: streaming chat completions over OkHttp (SSE) for the chosen providers.
- Provider adapters: **Anthropic, OpenAI-compatible, Google Gemini, OpenRouter** (start with the top 2–3; see §7).
- Thinking/reasoning-level mapping, usage/cost capture, streaming deltas, abort (cancellation).
- Custom OpenAI-compatible endpoint support (the reference's headline flexibility) — cheap to add once the base client exists.
- **Deliverable:** streaming model calls + usage accounting, unit/integration tested with a fake SSE server.

### Phase 4 — Kotlin agent loop (~3–4 wks)
Reimplement `pi-agent-core`'s `Agent`:
- State machine: build → stream → parse tool calls → execute → feed results → repeat, with `finishTurn` stop rule.
- Events: text deltas, tool calls, message_end, usage.
- Steering rail (`steeringMode: "all"`), `convertToLlm`, `prepareRequest`, `prepareNextTurnWithContext`, `beforeToolCall`.
- Abort/recovery semantics matching the reference.
- **Fake engine** for deterministic tests (same injection pattern as the reference's scripted faux engines).
- **Deliverable:** loop drives a simple tool-calling agent end-to-end against a fake and a live model.

### Phase 5 — Agent construction + tools (~3–4 wks)
Port `teacher-agent.ts` + `tools/**`:
- Prober, Teacher, Practitioner construction + the `probe_done` → teacher handoff seam.
- Question tools (`quiz`, `explain`, `ask_user_question`) with the **question stop rule**.
- `plan_init` (Mermaid DAG plan) + current/visited position derivation.
- Practice tools (`problem`, `conclude`) + one-active-problem gate.
- File tools (`read`, `ls`, `find`, `grep`) scoped to a safe directory (Android: SAF / app dirs).
- `send_to_user`, argument healing, narration guard.
- **Deliverable:** full teach/practice flow works headlessly (no UI), driven by tests.

### Phase 6 — Turn orchestration (~2–3 wks)
Port `chat-handler.ts` + `side-chat.ts` semantics:
- Input event → validate → write-ahead save → rebuild agent from record → run → settle → stream.
- Liveness/409 (per-chat single active turn), abort, retry/compaction recovery.
- Streaming to UI via Flow (replay + live coalesced fan-out).
- Side questions (side-chat threads) — tool-less streamed call, may defer to v1.1.
- **Deliverable:** turn lifecycle correct against recovery tests (port `chat-flow`, `turn-recovery`, `session-core` tests).

### Phase 7 — Knowledge graph (~3 wks)
- Extractor + Auditor subagents (LLM prompts, already ported in Phase 0/5 style).
- Deterministic merge + simplification (port `src/core/graph.ts` merge logic).
- Coverage fingerprinting + automatic-extraction trigger (uncovered-token threshold).
- Notes import (`POST /api/graph/import` equivalent) — text + PDF→markdown.
- **Spaced-repetition scheduler (new)** — SM-2/FSRS review state keyed to graph nodes, a review queue, and a due-now surface. (No upstream equivalent; net-new feature.)
- **Deliverable:** graph builds from a teaching session; canvas read model derives edges/chains; nodes carry review state.

### Phase 8 — Background work (~2 wks)
- Port `jobs.ts` delivery model onto **WorkManager** (battery-aware, Doze-safe — a meaningful improvement over the desktop's in-process workers).
- Shared request-concurrency gate (default 8).
- Restart recovery of unfinished obligations.
- **Deliverable:** research/extraction jobs complete and deliver on Android lifecycle.

### Phase 9 — Compose UI (~6–8 wks — the largest surface)
Mobile-first redesign (see §9), not a pixel-port of the desktop UI:
- Session list + new-session flow.
- Chat composer (text, dictation, attach), streaming message rendering (Markdown, math/Katex-equivalent, Mermaid, code).
- Thinking fields, question docks (quiz/explain), practice dock.
- Plan view (Mermaid DAG → Compose Canvas/arrow rendering).
- Knowledge graph canvas (force-directed layout, pan/zoom).
- Settings (models, providers, tools toggles, prompts, themes).
- Side threads (floating/docked → bottom sheets).
- **Deliverable:** polished, touch-first UI.

### Phase 10 — Platform integrations & polish (~3 wks)
- **Speech-to-text** via Android `SpeechRecognizer` (replaces Deepgram — free + offline-capable).
- **Text-to-speech** for reading lessons aloud.
- **Camera → photo a page → OCR (ML Kit) → notes import** (confirmed v1 feature).
- **Share-sheet intents** — share any text/PDF/photo into LearnHarness (confirmed).
- **Biometric lock** — fingerprint/face gate over API keys, notes, and records via BiometricPrompt + Keystore (confirmed).
- **Cross-device backup/sync** — Auto Backup + desktop-format JSON export/import (confirmed).
- Notifications for job completion; home-screen widget (defer widget to v1.1).
- Dark/light + Material You dynamic theming.

### Phase 11 — Release & hardening (~2 wks)
- Play Store / F-Droid packaging, signing, privacy/security review.
- AGPL compliance: publish source, in-app About/License screen (see §13).
- On-device integration + E2E tests (Compose UI tests), performance pass, APK size trim.

---

## 6. Feature parity matrix & v1 prioritization

| Feature | Desktop | Android v1 (MVP) | Priority |
|---|---|---|---|
| Teaching sessions (Prober→Teacher) | ✅ | ✅ | **P0** |
| Practice sessions | ✅ | ✅ | **P0** |
| Knowledge graph (build + browse) | ✅ | ✅ | **P0** |
| Notes import (text + PDF) | ✅ | ✅ | **P0** |
| Web research (Tavily/Brave/Exa…) | ✅ | ✅ | **P0** |
| File/image attachments | ✅ | ✅ (camera/gallery/share) | **P0** |
| Dictation + TTS | ✅ (Deepgram) | ✅ (system) | **P0** |
| BYOK providers | ✅ | ✅ (OpenAI-compatible + Gemini + custom) | **P0** |
| Custom OpenAI-compatible endpoint | ✅ | ✅ (incl. OpenCode/`opencode-go`) | **P0** |
| Spaced repetition scheduler | ❌ (new) | ✅ | **P0** |
| Camera → OCR → notes import | ❌ (new) | ✅ | **P0** |
| Share-sheet import | ❌ (new) | ✅ | **P0** |
| Biometric lock | ❌ (new) | ✅ | **P0** |
| Cross-device backup / sync | partial (files) | ✅ (desktop-format JSON) | **P0** |
| Notifications + widget | ❌ (new) | ✅ (notif P0, widget P1) | P0/P1 |
| Side questions / threads | ✅ | ✅ (simplified → bottom sheets) | P1 |
| Cost meter | ✅ | ✅ | P1 |
| Visual explanations / demos | ✅ | ⏳ v1.2 | P2 |
| Claude Code CLI bridge | ✅ | ❌ (no CLI on Android) | Drop |
| Subscription connections | ✅ | ❌ (mobile providers direct) | Drop |
| Local plugin host | ✅ | ⏳ / simplified | P3 |
| In-app updates | ✅ | ✅ (Play/F-Droid) | P0 |

---

## 7. Providers & model layer on Android

**Locked providers for v1:** OpenAI-compatible (covers OpenAI, OpenRouter, Groq, Together, and any custom/local endpoint), **Google Gemini**, and **`opencode-go`**.

- **OpenAI-compatible** is the workhorse: one adapter covers OpenAI, OpenRouter, Groq, Together, local Ollama/llama.cpp servers, and the **OpenCode provider** (`opencode-go`, which speaks an OpenAI-compatible API). Build this first.
- `opencode-go` is treated as a named preset over the OpenAI-compatible adapter (base URL + auth wiring), but **base URL and API key are user input** — no endpoint or token is baked into the app. The same editor covers any OpenAI-compatible server.
- **Google Gemini** via its native API (or its OpenAI-compatible surface) — added after the OpenAI-compatible adapter stabilizes.
- Anthropic: **defer** — not selected for v1; can be added later behind the same provider abstraction.
- `Claude Code CLI` and desktop "subscription connections" have no Android equivalent — dropped; BYOK + custom endpoint is the mobile-native model.
- **New capability (confirmed, defer to v1.1): on-device models.** Run a local LLM via MLCEngine/llama.cpp, MediaPipe LLM Inference, or Gemini Nano, behind an opt-in toggle (memory/battery cost). Matches the "your data stays local" ethos and enables offline mode.

---

## 8. Storage & data design

Two viable approaches:

1. **Room/SQLite (recommended):** relational tables for chats/messages/jobs/graph ledgers. Fast queries, transactional, Android-native, survives process death. Requires mapping the reference's JSONL/JSON shapes to SQL.
2. **File-system JSONL (byte-compatible):** mirror the desktop `data/` layout in app-internal storage. Zero logic change; enables **direct import/export** of desktop learning records. Simpler, but slower queries for large graphs.

**Recommendation (confirmed for v1):** Room for the working store, **plus** an explicit JSON export/import path that speaks the desktop format (so a user can move their knowledge graph between desktop and Android). This is a strong differentiator and cheap once the record shapes are shared.

- Settings → DataStore. API keys → **Android Keystore** (never plaintext `auth.json` — the reference stores keys in a plaintext file by design; on mobile this must be hardened, see §12).

---

## 9. Mobile-first UI/UX redesign

The desktop UX (movable floating windows, drag-and-drop, dense keyboard shortcuts, hover tooltips) does not translate 1:1. Suggested rework:

- **Side threads** → **bottom sheets** (docked) instead of floating windows.
- **Drag-and-drop files** → **Share sheet + camera + gallery + document picker (SAF)**.
- **Keyboard shortcuts** → **long-press + context menus + quick chips**.
- **Knowledge graph canvas** → touch pan/zoom/pinch; tap node to expand chains.
- **Mermaid plan** → interactive, tap-to-reveal steps.
- **Composer** → sticky bottom bar with dictation + attach; thinking field as an expandable second row.
- **Notifications** for background research/job completion.
- Full **Material You** dynamic color + dark/light; honor system font/display scaling; **TalkBack** accessibility.

---

## 10. Plugins

The reference's "trusted local plugins" (Node backends + React frontends) assume a local, trusted, same-machine model. On Android this is a poor fit (no arbitrary Node code execution on device, sandboxing, Play policy).

**Recommendation:** drop the plugin host for v1. If extensibility is needed later, offer a **narrow, safe alternative**: user-configurable prompt overrides + custom tools via a small, reviewed extension API (not arbitrary code). This preserves the "inspectable prompts" ethos without the arbitrary-code sandbox problem.

---

## 11. Additional features (Android-native advantages)

> **Confirmed for v1 (user-selected):** items marked ✅. The rest remain roadmap ideas.

1. ✅ **Spaced repetition / review scheduler** — SM-2/FSRS layer on top of graph nodes. The graph stores *what you know* but never schedules review; this closes the loop into a complete learning system.
2. ✅ **Share-sheet integration** — "Share to LearnHarness" from any app (articles, PDFs, images) into notes/graph.
3. ✅ **Camera → OCR → notes import** — ML Kit extracts text from a photographed page, fed into the extraction pipeline.
4. ✅ **Notifications + home-screen widget** — job-completion notifications (v1) and a daily-practice/review widget (v1.1).
5. ✅ **Biometric lock** — fingerprint/face over API keys, notes, and records.
6. ✅ **Cross-device backup / sync** — Android Auto Backup + desktop-format JSON export/import so the knowledge graph moves between desktop and phone.
7. **Offline / on-device mode** — local model + cached graph (deferred to v1.1).
8. **System dictation + TTS** — free, offline-capable (confirmed in the v1 feature list; replaces Deepgram).
9. **Background research with battery awareness** — WorkManager (already in the architecture).
10. **Interactive demos adapted to touch** — the reference builds interactive demonstrations; on Android these could be touch-first mini-apps (deferred).

---

## 12. Security & privacy (changes vs desktop)

The reference's "your keys, your data" model is good, but two desktop choices must change on mobile:

1. **API keys:** desktop stores them in a plaintext `auth.json` (mode 0600). On Android, store in **Keystore-backed encrypted storage**; never log; never persist in backups by default.
2. **File access scope:** the reference defaults read tools to the server user's home dir. On Android, scope to **app-private storage + user-selected SAF trees** only (no broad storage permission).
3. **Sensitive-path guard:** port the equivalent (block `.env`, credential files) but it's less relevant on a sandboxed device.
4. **Traffic:** all model traffic over HTTPS; optional cert pinning for provider endpoints.

---

## 13. Distribution & licensing (AGPL-3.0)

**Locked:** **F-Droid + Play Store**.

- **F-Droid first** — FOSS-friendly, no fees, the best AGPL fit; ships the FOSS audience immediately.
- **Play Store** after — largest audience; AGPL apps are allowed but review precedent varies; factor extra review time.
- AGPL-3.0 requires **offering the source** to anyone who receives the app. Publishing the full source (this repo/fork) satisfies this. Do **not** silently relicense upstream work; coordinate with the maintainer (Amos Blomqvist) on naming/branding if shipping a derivative under the same name.
- Note: Google's Play policies and AGPL have known friction points (e.g., source-offer obligations vs. store distribution). Mitigate by publishing source on a public repo and documenting it in the app's "About/License" screen.

---

## 14. Risks & mitigations

| Risk | Impact | Mitigation |
|---|---|---|
| Subtle behavioral divergence from the reference turn/recovery semantics | High | Port the `tests/*` suite 1:1 to Kotlin as the executable spec; golden fixtures |
| Agent-loop reimplementation bugs (steering/abort) | High | Build the loop against a fake engine first; differential-test against live reference where feasible |
| UI scope explosion | High | Ship chat + plan + graph first; defer visuals/demos/plugins |
| Provider API drift | Medium | Thin provider adapters; pin SDK versions |
| AGPL/app-store friction | Medium | F-Droid first; explicit attribution; consider license conversation |
| Background work killed by Android | Medium | WorkManager + foreground service for long research; checkpoint/resume |
| On-device model size/memory | Medium | Make local model opt-in with clear constraints |

---

## 15. Rough timeline (native path + Compose Multiplatform, one experienced dev)

Adds web research, OCR, spaced repetition, share sheet, biometric, and backup to v1 (vs. the earlier baseline).

| Milestone | Cumulative |
|---|---|
| Phases 0–2 (scaffold + core + storage) | ~1.5 mo |
| Phases 3–6 (providers + loop + agents + turns) | ~3 mo → **headless MVP** |
| Phase 7–8 (graph + spaced repetition + background) | ~4.5 mo |
| Phase 9 (Compose UI) | ~6.5–7 mo |
| Phase 10–11 (integrations + release) | ~8 mo |

Headless teaching/practice/graph is reachable around month 3; a polished, shippable app around month 8 given the expanded v1 scope (web research, OCR, spaced repetition, biometric, backup).

---

## 16. Locked decisions (from user)

| # | Decision | Choice |
|---|---|---|
| 1 | Port strategy | **Full native Kotlin** |
| 2 | UI framework | **Compose Multiplatform** |
| 3 | v1 scope | Teaching + Practice + Graph, Notes import (text+PDF), File/image attachments, Dictation+TTS, Web research |
| 4 | Providers | OpenAI-compatible, `opencode-go`, Google Gemini |
| 5 | Distribution | F-Droid + Play Store |
| 6 | Additions | Spaced repetition, Share-sheet import, Camera→OCR, Notifications+widget, Biometric lock, Cross-device backup/sync |

**Open items to confirm before Phase 0 coding:**
- ~~Exact `opencode-go` base URL + auth/token format~~ — **resolved:** base URL and API key are user input (settings + Keystore-backed auth store); `opencode-go` uses the OpenAI-compatible adapter.
- Minimum Android API level (recommend **API 26+** for modern crypto/BiometricPrompt; API 24 if a broader F-Droid reach matters).
- Package/applicationId and whether it ships under the "LearnHarness" name or a clearly-attributed fork name.
- Spaced-repetition algorithm choice: **FSRS** (recommended, modern) vs SM-2 (simpler, well-known).

---

*This plan reflects the repository as of main @ v0.6.1. Estimates assume a faithful port of the reference semantics; they should be re-baselined after Phase 1's test port.*
