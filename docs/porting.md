# Porting

This is a faithful 1:1 port of
[amosblomqvist/learnharness](https://github.com/amosblomqvist/learnharness)
(TypeScript/Next.js) to Kotlin + Compose Multiplatform.

## Discipline

**Behavior is the spec.** Port, don't redesign. When the reference does
something odd, reproduce it and log the deviation in
[`../RECONCILIATION.md`](../RECONCILIATION.md) instead of silently improving
it. Full conventions in [`../PORTING.md`](../PORTING.md); the staged plan in
[`../ANDROID_PORT_PLAN.md`](../ANDROID_PORT_PLAN.md).

## Locked decisions

- Port strategy: **full native Kotlin** (no Node, no WebView)
- UI: **Compose Multiplatform**
- Package / applicationId: **`ai.learnharness`**
- Minimum API: **26**
- Providers (v1): OpenAI-compatible, `opencode-go`, Google Gemini
- Provider configuration: **user input** — base URL in settings, key in the
  Keystore-backed `AuthStore`; no baked-in preset URLs or keys
- Spaced repetition: **FSRS**
- Distribution: **F-Droid + Play Store**

## Status

`src/core/` (the pure domain layer) is fully ported.

| Area | State |
|---|---|
| Reference repo analysis | ✅ done (see plan §2) |
| Prompt assets + composition | ✅ ported + unit tests |
| Gradle scaffold (KMP + CMP) | ✅ `core` + `composeApp` modules |
| `src/core/contracts/*` | ✅ `ai.learnharness.core.contracts` |
| `src/core/{native-messages,input-events}` | ✅ `msg` + `input` |
| `src/core/{question-core,pending,tool-parts,citations}` | ✅ |
| `src/core/{compaction,view,phases}` | ✅ |
| `src/core/{graph,coverage,session-clusters}` | ✅ + pure SHA-256 |
| `src/core/{layout,layout-settle}` | ✅ |
| `src/core/{settings,settings-resolution}` | ✅ |
| `src/core/{themes,render-settings}` | ✅ |
| `src/core/{side-chat,prices,cost-summary,context-usage}` | ✅ |
| `src/core/{graph-deletion,fuzzy,argument-heal,value-debris,immutable-data}` | ✅ |
| `src/core/session-markdown + content-reader + math-delims` | ✅ (display-recovery seams noted) |
| Plugin contracts (`plugin-*.ts`) | ⏳ deferred (P3) — stubbed |
| `src/core/ports.ts` (storage interfaces) | ✅ `ports` |
| `src/agent/loop` (Kotlin agent loop) | ✅ `PiAgent` + types |
| `src/agent/{tool-execute,heal,send-to-user,narration-guard,probe}` | ✅ `agent.tools` |
| `src/agent/{teacher-agent,tools.ts}` (construction + registry) | ✅ `TeacherAgent.kt`, `tools/Tools.kt` |
| `src/agent/tools/*` leaf tools | ✅ plan/jobs/practice/graph/web/pdf/file tools |
| `src/agent/providers` | ✅ OpenAI-compatible + Gemini + `StreamingHttp` |
| `src/agent/subagents` | ✅ extraction/research/demo/visual/pdf workers |
| `src/server/**` orchestration | ✅ `core/service` |
| Room persistence (`:data`) | ✅ adapters written |
| App-facing service | ✅ `TurnHarnessService` + `HarnessRuntime` |
| Provider setup | ✅ `ProviderConnection` / `ProviderModel` — follows user edits live |
| User-configured endpoint | ✅ keyless mode, no baked presets |
| Compose UI | 🟡 session list, streaming chat, composer, settings, question/practice docks, plan dialog, graph canvas, review queue |
| Phase 10 platform (batch A) | ✅ notifications, biometric lock, dictation + read-aloud |
| Phase 10 platform (batch B) | ✅ WorkManager jobs, share/OCR/PDF import |
| Ported core test suites | ✅ **975 cases / 90 classes green** |

## Remaining

- Compose UI screens (Phase 9): plan view, graph canvas polish, question docks.
- Platform (Phase 10): share-target manifest filters, camera/gallery OCR entry
  point, home-screen review widget (v1.1).
- The provider tool-schema band (`AgentTool.parameters`) still blocks the
  `chat-flow` scripted lesson groups and `question-core` schema pins.

Open seams are tracked in [`../RECONCILIATION.md`](../RECONCILIATION.md).
