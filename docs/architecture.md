# Architecture

LearnHarness Compact mirrors the reference's hexagonal split: pure, framework-free
domain logic in `:core`, Android-bound adapters in `:data`, and the Compose
Multiplatform UI in `:composeApp`. `:core` has **zero Android imports**, so its
logic is unit-tested on the JVM without an emulator.

## Modules

| Module | Contents | Targets |
|---|---|---|
| `:core` | domain contracts, input taxonomy, message projection, graph, plan, question/practice, agent loop (`PiAgent`), tools, LLM providers, subagents, turn orchestration (`core/service`), prompts (assets) | `android` + `jvm` |
| `:data` | Room persistence, Keystore-backed auth, JSON stores, desktop-format export/import (`DesktopTransfer`) | `android` + `jvm` |
| `:composeApp` | Compose UI + Android platform services (WorkManager, biometrics, speech, OCR, notifications) | `android` |

## The agent loop

The reference rides on `pi-agent-core`'s `Agent`; this port reimplements it as
`core/agent/loop/PiAgent` — a state machine that builds an agent from a system
prompt + model + tools, streams deltas, parses tool calls, executes them, and
feeds results back until a stop rule fires. LearnHarness's turn lifecycle sits
on top: **input event → write-ahead save → rebuild agent from record → run →
settle → stream**.

The persisted record is the source of truth; the agent is rebuilt from it each
turn and discarded at turn end (a stateless per-turn engine).

## Turn orchestration

`core/service/` ports `src/server/**`: `ChatHandler` (validation, liveness/409,
retry/compaction recovery), `TurnService`/`TurnRuns` (run + settle + stream via
Flow), `JobDelivery` (background jobs), `SideChatService`, `ModelCatalog`,
`SearchService`, `SettingsService`. One writer per store, same as the reference.

## Persistence

`:data` implements the `core.ports` store interfaces on Room. Contract-shaped
payloads are stored as `CoreJson` TEXT (wire parity with the desktop JSON
format); identity/ordering/query keys stay relational. See
[`../data/README.md`](../data/README.md) for the full schema and the
JSON-column rationale.

`DesktopTransfer` reads/writes the desktop `data/` layout for cross-device
export/import.

## Platform layer (Android)

- **Durable jobs** — WorkManager vehicle (`BackgroundJobs.kt`): unique work per
  job id, `CONNECTED` constraint, foreground promotion for long runs, completion
  notification, startup re-enqueue of unfinished records.
- **Biometrics** — BiometricPrompt + Keystore-backed auth-required key.
- **Speech** — `SpeechRecognizer` (dictation) + `TextToSpeech` (read-aloud).
- **Import** — share-sheet OCR (`ShareIntentImporter` + ML Kit) and PDF text
  (PDFBox-Android).
- **Notifications** — runtime `POST_NOTIFICATIONS` request + channel.

## Process root

`LearnHarnessApplication` owns the `AndroidPlatform`, the `HarnessRuntime`, and
the single turn dispatcher for the process lifetime; `MainActivity` reads them
instead of building its own. WorkManager can start `JobWorker` with no activity
on screen, so a second runtime would mean a second liveness registry and two
loops on one job record.

## Prompt composition

The ported loader reproduces the reference's exact rules
(`core/src/commonMain/kotlin/ai/learnharness/core/agent/prompts/Prompts.kt`):

- **Prober**: `system-prompt.md` → sorted `prober/*` → sorted `shared/*`
- **Teacher**: `system-prompt.md` → sorted `teacher/*` → sorted `shared/*`
- **Practice**: sorted `practice/*` → curated shared appendix (no base)
- **Side**: `side-chat/00-base.md` → shared voice/accuracy/formatting → `side-chat/90-style.md`

Fragments match `^\d+-[\w.-]+\.md$`, sort lexicographically, are trimmed,
empty ones dropped, and are joined with `\n\n---\n\n`.
