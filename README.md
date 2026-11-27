# LearnHarness — Android (native)

Compose Multiplatform port of [amosblomqvist/learnharness](https://github.com/amosblomqvist/learnharness).

Full plan: [`ANDROID_PORT_PLAN.md`](ANDROID_PORT_PLAN.md).

## Status

`src/core/` (the pure domain layer) is fully ported. See
[`RECONCILIATION.md`](RECONCILIATION.md) for the known-deviation punch list.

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
| Plugin contracts (`plugin-*.ts`) | ⏳ deferred (P3) — stubbed `plugins/PluginStubs.kt` |
| `src/core/ports.ts` (storage interfaces) | ✅ `ports` |
| **`src/agent/loop` (Kotlin agent loop)** | ✅ `PiAgent` + types |
| `src/agent/{tool-execute,heal,send-to-user,narration-guard,probe}` | ✅ `agent.tools` |
| `src/agent/{teacher-agent,tools.ts}` (construction + registry) | ✅ `agent/TeacherAgent.kt`, `agent/tools/Tools.kt` |
| `src/agent/tools/*` leaf tools | ✅ plan/jobs/practice/graph/show-image/web/pdf/file tools |
| **`src/agent/providers` (Phase 3)** | ✅ OpenAI-compatible + Gemini + `StreamingHttp` seam |
| `src/agent/subagents` (extraction/research/demo/visual/pdf workers) | ✅ |
| `src/server/**` orchestration (turn lifecycle, jobs delivery, catalogs) | ✅ `core/service` |
| Room persistence (`:data`) | ✅ adapters written (Gradle-only build) |
| App-facing service | ✅ `TurnHarnessService` + `HarnessRuntime`; Android `MainActivity` wires `AndroidPlatform` → `configuredEngineFactory` → `createRuntime` |
| Provider setup | ✅ `ProviderConnection` / `ProviderModel` / `openAiCompatibleConnection` / `geminiConnection` → `EngineFactory`; `configuredEngineFactory` follows user URL/key/model edits live |
| User-configured endpoint | ✅ URL in settings + key in `AuthStore` (`CUSTOM_OPENAI_API_KEY`), keyless mode, no baked presets |
| Room persistence bridge | ✅ `LearnHarnessStores.createRuntime(engineFactory, scope)` (Gradle-only build) |
| Compose UI | 🟡 session list + rename/delete + streaming chat + composer + provider setup + settings + question dock + practice dock + plan dialog + graph canvas (pan/zoom) + **spaced-repetition review queue** |
| Phase 10 platform integrations (batch A) | ✅ notification channel + backgrounded turn-complete notification (POST_NOTIFICATIONS runtime request); ✅ biometric app lock (platform BiometricPrompt + Keystore-backed auth-required key, settings switch, fails open without hardware); ✅ dictation (`SpeechRecognizer`) + read-aloud (`TextToSpeech`) in the chat composer/messages |
| Phase 10 batch B — durable background jobs | ✅ WorkManager vehicle for every sub-agent job (`platform/BackgroundJobs.kt`): unique work per job id, `CONNECTED` constraint, dataSync foreground promotion for long runs, completion notification with a chat deep-link, startup re-enqueue of unfinished records. Process-scoped composition root (`LearnHarnessApplication`) so a worker can run with no activity. `INTERNET` permission added (it was missing entirely). |
| Phase 10 batch B — import | ✅ share/OCR (`ShareIntentImporter` + ML Kit) and PDF text (`AndroidPdfExtractor`, PDFBox-Android) behind `ShareImport`; manifest share-target filters still to wire |
| Ported core test suites | ✅ **975 cases green** across 90 classes (Gradle `:core:jvmTest`, 0 failures) — full `commonTest` suite: core domain, graph, plan, question, practice, compaction, citations, export, themes, render, costs, settings, services, providers, tools, keys, search/web, call-ids, job vehicle, FSRS + review controller |

## Decisions (locked)

- Package / applicationId: **`ai.learnharness`**
- Minimum API: **26**
- UI: **Compose Multiplatform**
- Providers (v1): OpenAI-compatible, `opencode-go`, Google Gemini
- Provider configuration: **user input** — base URL in settings, API key in the Keystore-backed `AuthStore`; no baked-in preset URLs or keys (`opencode-go` is entered as an OpenAI-compatible endpoint)
- Spaced repetition: **FSRS**
- Distribution: F-Droid + Play Store

## Toolchain

This repo has no committed Gradle wrapper JAR (it is binary). Open the
`android/` folder in **Android Studio** (which bundles a JDK + the Android
SDK) — it will import the Gradle project and download the dependencies.
Versions are pinned in `gradle/libs.versions.toml` (Kotlin 2.1.0,
Compose Multiplatform 1.7.3, AGP 8.7.3, Gradle 8.11.1).

To generate the wrapper yourself (if you prefer CLI builds):

```bash
cd android
gradle wrapper --gradle-version 8.11.1
```

## Modules

```
android/
├── core/          pure Kotlin (no Android imports) — domain logic + prompts
├── data/          Room/Keystore/JSON adapters (Android + JVM)
└── composeApp/    Compose Multiplatform app shell
```

## Run

```bash
cd android
./gradlew :core:jvmTest                 # 975 tests, 0 failures
./gradlew :composeApp:assembleDebug     # builds the debug APK
```

Verified with Gradle 8.11.1, JDK 21 and Android SDK 35:
`:core:jvmTest` → **975 tests / 90 classes, 0 failures (4 documented skips)**;
`:composeApp:assembleDebug` → **BUILD SUCCESSFUL**, APK at
`composeApp/build/outputs/apk/debug/composeApp-debug.apk` (**73 MB universal
debug** — the bundled ML Kit OCR pipeline is ~11 MB per ABI plus PDFBox; per-ABI
APK splits are a Phase 11 trim item, not a debug-build concern).

Or run the `composeApp` configuration from Android Studio on an API 26+ device/emulator.

## Releases

Releases are built and signed automatically by the `Release` workflow
(`.github/workflows/release.yml`). To cut a release:

1. Bump `versionCode` / `versionName` in `composeApp/build.gradle.kts`.
2. Tag and push:
   ```bash
   git tag v0.1.0 && git push origin v0.1.0
   ```
3. The workflow builds a **signed** `LearnHarnessCompact-<version>.apk`
   (for sideloading) and `LearnHarnessCompact-<version>.aab` (for Play Store)
   and attaches both to a GitHub Release with auto-generated notes.

Signing uses a release keystore that is **never committed**. Four repository
secrets must be set (repo → Settings → Secrets and variables → Actions):

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | base64 of the release keystore (`.jks` / `.keystore`) |
| `KEYSTORE_PASSWORD` | keystore password |
| `KEY_ALIAS` | key alias |
| `KEY_PASSWORD` | key password |

For local signed builds, create a git-ignored `keystore.properties` with
`storeFile` / `storePassword` / `keyAlias` / `keyPassword`; the Gradle config
reads it, or falls back to the same `KEYSTORE_*` environment variables.

Back up the keystore and keep its passwords safe — losing the key means you
can never ship an update to Play under the same `applicationId`.

## Prompt composition (ported)

The ported loader reproduces the reference's exact rules (see
`core/src/commonMain/kotlin/ai/learnharness/core/agent/prompts/Prompts.kt`):

- **Prober**: `system-prompt.md` → sorted `prober/*` → sorted `shared/*`
- **Teacher**: `system-prompt.md` → sorted `teacher/*` → sorted `shared/*`
- **Practice**: sorted `practice/*` → curated shared appendix (no base)
- **Side**: `side-chat/00-base.md` → shared voice/accuracy/formatting → `side-chat/90-style.md`

Fragments match `^\d+-[\w.-]+\.md$`, sort lexicographically, are trimmed,
empty ones dropped, joined with `\n\n---\n\n`.

## Next steps

1. Compose UI screens (plan Phase 9): plan view, graph canvas, question docks,
   practice dock, full settings.
2. Platform integrations (Phase 10): remaining pieces are the share-target
   manifest filters (the importer itself is written), the camera/gallery picker
   entry point for OCR import, and the home-screen review widget (deferred to
   v1.1). Speech/TTS, notifications, biometric lock, and the WorkManager job
   vehicle landed in batches A and B.

## Process root

`LearnHarnessApplication` owns the `AndroidPlatform`, the `HarnessRuntime` and
the single turn dispatcher for the life of the process; `MainActivity` reads
them instead of building its own. WorkManager can start `JobWorker` with no
activity on screen, so a second runtime instance would mean a second liveness
registry and two loops on one job record.

The pure `commonTest` port is complete (**975 cases, 90 classes**, including
the Lacan call-id uniquifier, `sessionCoverage`, thinking blocks, the
side-chat/provider usage seams, the job-vehicle seam, and the FSRS-6 scheduler
and review controller). The
`chat-flow` scripted lesson groups and `question-core` schema pins remain
blocked on the provider tool-schema band (`AgentTool.parameters`); the pre-turn
gates and in-process practice/teach flows are ported. The Android app builds
with `:composeApp:assembleDebug`; remaining UI/platform work is tracked in the
plan and `RECONCILIATION.md`.

The prompt-asset loader decision (Android `assets/` vs classpath) is still open —
see plan §8.

## License

[AGPL-3.0](LICENSE) — same license as the upstream
[amosblomqvist/learnharness](https://github.com/amosblomqvist/learnharness)
project this port is derived from. This is a derivative work of that
AGPL-3.0 codebase; the full source of this port is published here to satisfy
the license's source-offer requirement.
