# `android/data` — persistence layer

Kotlin Multiplatform storage for the LearnHarness Android port. Targets:
`androidTarget` and `jvm` (the JVM target exists so the whole layer is
testable without an emulator). The module depends on `:core` only; core never
sees an adapter.

## What is implemented

| Port (`core.ports`) | Adapter | Backing store |
|---|---|---|
| `ChatStore` | `RoomChatStore` | Room (`chats` + child tables) |
| `GraphStore` | `RoomGraphStore` | Room (append-order line tables) |
| `JobStore` | `RoomJobStore` | Room (`jobs`) |
| `ReviewStore` | `RoomReviewStore` | Room (`review_cards`) |
| `SettingsStore` | `JsonSettingsStore` | `settings.json` via `FileStore` |
| `ThemeStore` | `JsonThemeStore` | `themes/<id>.json` |
| `PromptOverrideStore` | `JsonPromptOverrideStore` | `prompts/**/*.md` |
| `AuthStore` | `AndroidAuthStore` (android) / `JvmAuthStore` (jvm) | Keystore-encrypted prefs / plaintext `auth.json` |
| `SourceOrganizationStore` | `JsonSourceOrganizationStore` | `graph/source-organization.json` |

Plus `RoomRenderSettingsStore` (not a core port in this tree) for the graph
render-settings blob, and `DesktopTransfer` for the v1 cross-device JSON
export/import.

`LearnHarnessStores` is the single composition root for the adapters. Platform
roots:

- `AndroidPlatform(context)` — `filesDir/learnharness` files, the app's
  databases dir for the Room file, `AndroidAuthStore`.
- `JvmPlatform(rootDir = ~/.learnharness)` — same layout with
  `JvmAuthStore` (plaintext; the JVM target has no OS keystore seam).

The ports are synchronous while Room DAOs are `suspend`; every adapter blocks
the caller on `Dispatchers.IO`. Call stores off the main thread and keep the
reference's **one writer per store** discipline. There is no cross-process
locking.

## Schema (Room, version 2)

- `chats` — id (PK), title, createdAt, updatedAt, kind, version,
  `messagesJson`, `treeJson`, `settingsJson`.
- `chat_images` — (chatId, snapshotId) PK, mimeType, base64 data, width,
  height. FK → chats, cascade.
- `chat_side_chats` — (chatId, threadId) PK, `position` for list order, JSON
  thread. FK → chats, cascade.
- `chat_turn_usage` — auto PK + UNIQUE(chatId, turnId), JSON `TurnUsage`.
  The unique key makes appends idempotent.
- `chat_extraction_usage` — auto PK + UNIQUE(chatId, startedAt), JSON
  `ExtractionRunUsage`.
- `jobs` — id PK, chatId, toolCallId, status, createdAt, updatedAt, full
  `JobRecord` JSON; indices on chatId and (chatId, toolCallId).
- `review_cards` — `nodeId` PK + every `ReviewCard` field (due, stability,
  difficulty, reps, lapses, lastReview, state); index on `due` for the queue.
- `graph_nodes`, `graph_chains`, `graph_checkpoints`, `graph_coverage` —
  `seq` auto PK = append order; JSON line + the few queryable columns
  (`nodeId`, `chainId`, `chatId`, `fp`). Duplicate node ids are intentional
  link-appends; duplicate chains are separate assertions.
- `graph_sources` — source id PK, JSON `NotesSource` (upsert keeps the
  existing usage log).
- `graph_positions` — nodeId PK, x, y.
- `render_settings` — single `current` row, JSON `GraphRenderSettings`.

Room schema snapshots are written to `android/data/schemas/` by the Room
Gradle plugin.

## The JSON-column decision

Contract-shaped payloads are stored as TEXT containing exactly the `CoreJson`
encoding of the core contract:

- `ChatRecord.messages` (`List<LhMessage>`), `PlanTree`, `ChatSettings`,
  `SideChatThread`, `TurnUsage`, `ExtractionRunUsage`;
- every graph ledger line (`GraphNode`, `GraphChain`, `SessionCheckpoint`,
  `CoverageEntry`), `NotesSource`, `JobRecord`, `GraphRenderSettings`.

`ImageSnapshot` is the exception: its fields are real columns (the base64
payload is large and the snapshot id is a queryable identity), not a blob.

Why:

1. **Wire parity.** The desktop app already persists these as JSON; the
   export/import seam must round-trip them without a second mapping that can
   drift. One serializer (`CoreJson`) is the single source of truth.
2. **Model-owned shapes.** `LhMessage` is a sealed, polymorphic record with
   arbitrary tool payloads (`JsonElement`); normalizing it relationally would
   invent a lossy schema core does not own.
3. **Forward compatibility.** `CoreJson` ignores unknown keys, and the
   contract types already tolerate optional additions. A newer record reads
   safely in an older build (the chat `version` guard still refuses a
   newer-stamped chat).

What stays relational: identity, ordering, and query keys (ids, timestamps,
kind/status, snapshot hashes, chatId, source id, positions). No query needs to
filter inside a contract blob.

Trade-off: SQL cannot index message fields, and a rewrite of one chat rewrites
its message JSON. Chats are small JSON records in the reference too, so this is
the same cost profile, with better isolation for images/usage.

## Faithful behaviours kept

- `saveMessages` bumps `updatedAt`; `saveTree`, `saveSettings`, `renameChat`,
  and side-chat updates do **not** (sidebar order must not churn).
- Turn usage is idempotent per `TurnUsage.id`; extraction usage per
  `startedAt`; source usage per `startedAt`.
- `saveImageSnapshot` validates `sha256(base64decode(data)) == snapshotId`
  (`^[a-f0-9]{64}$`) and never overwrites an existing snapshot.
- A chat row stamped newer than `CURRENT_CHAT_VERSION` reads as absent.
- Graph ledgers are append-only lines; `rewriteLedgers` replaces only the
  provided ledgers, atomically in one transaction.
- `upsertSource` preserves a re-imported source's existing usage log.
- Theme ids are slug-validated and may not shadow builtins; invalid theme
  files are skipped on list.
- Prompt override paths use core's `isValidSegmentPath`; invalid paths are a
  silent no-op.
- Settings unknown top-level keys are preserved (`UserSettings.extras`) and
  re-flattened on write.

## Deviations (deliberate)

1. **Auth is platform-split.** Android uses
   `EncryptedSharedPreferences` + Android Keystore (`AndroidAuthStore`); no
   plaintext key material on disk. The JVM actual (`JvmAuthStore`) is a plain
   `auth.json`, best-effort `0600` on POSIX, clearly marked. The desktop
   reference uses the plaintext file on every platform.
2. **JSON columns instead of a byte-for-byte file port.** See above.
3. **Settings uses a JSON file via `FileStore` rather than DataStore.**
   DataStore was explicitly allowed, but the settings record is replace-whole
   and already has an exact desktop JSON shape; a file keeps export/import
   trivial and avoids a second representation. No DataStore dependency is
   needed.
4. **`JsonSettingsStore` mirrors the strict `agent.fileAccess` side-read**
   because core's parser is private. It is conservative: a corrupt policy plus
   a write without a policy becomes `restricted = true, folders = []`.
5. **`JobPatch` cannot clear a nullable field.** Kotlin's `JobPatch` uses
   `null` = absent; the reference's object spread could overwrite a field with
   `null`. All normal patches merge correctly.
6. **Corrupt child JSON behaves like a corrupt record.** If a chat's message,
   side-thread, or usage JSON fails to decode, `getChat` returns null (the
   reference's whole-file parse failure). Graph ledger lines, by contrast, are
   skipped individually (the reference's line reader).
7. **No events bus.** The ports carry no `chats-changed` / `jobs-changed`
   channel; emitting is the composition root's concern.
8. **Image base64 decoding uses `java.util.Base64`** (standard decoder) via an
   `expect/actual`; the reference's `Buffer.from(..., "base64")` is more
   lenient about whitespace.

## Desktop-format export / import

`DesktopTransfer.exportTo(target: FileStore, ...)` writes:

```
chats/<id>.json          ChatRecord
graph/nodes.jsonl        append-order lines
graph/chains.jsonl
graph/sessions.jsonl     checkpoints
graph/coverage.jsonl
graph/sources.json       { srcId: NotesSource }
graph/positions.json     { positions, updatedAt }
graph/render-settings.json
graph/source-organization.json
graph/format.json        { version: 1 }
settings.json
themes/<id>.json         (optional)
prompts/**/*.md          (optional)
auth.json                (optional — SECRETS; opt-in only)
```

`importFrom(source, mode = MERGE | REPLACE)` reads the same layout. Chats
replace their whole local record; graph ledgers append in `MERGE` or replace
each present ledger atomically in `REPLACE`; settings/render settings are
applied; themes/prompts are written; credentials require
`includeCredentials = true`. A `graph/format.json` newer than
`CURRENT_GRAPH_FORMAT_VERSION` refuses the graph-family import as a whole.
Unreadable/newer/malformed inputs are reported in `ImportReport.skipped`. It
is an explicit user trigger, not a background sync.

## Migration notes

- Room schema version is **2** (`REVIEW_MIGRATION_1_2` adds `review_cards`
  and its `due` index). Add migrations here before changing entities; never
  rely on destructive fallback in a shipping app. The hand-written migration
  still needs a real Gradle/Room schema-validation run.
- JSON columns are governed by the core contract versions
  (`CURRENT_CHAT_VERSION = 2`, `CURRENT_GRAPH_FORMAT_VERSION = 1`), not by the
  Room version. Bump the contract when a shape breaks; the chat read guard and
  the graph format sidecar already express the honest-refusal rule.
- The desktop import guards chat records newer than `CURRENT_CHAT_VERSION` and
  skips them rather than rewriting.
- Deleting a chat removes its images/side threads/usage by FK cascade; jobs are
  deleted explicitly by the caller (`deleteJobsForChat`), matching the
  reference choreography.

## Versions

Room **2.7.2**, KSP **2.1.0-1.0.29** (must match Kotlin 2.1.0), SQLite bundled
**2.5.0**, security-crypto **1.1.0** (`MasterKey`/`EncryptedSharedPreferences`).
`androidx.sqlite:sqlite-bundled` is part of the Room KMP driver stack, not an
extra feature dependency. `room-ktx` is not a dependency: Room 2.7 merged the
KTX extensions into `room-runtime`, and transactions go through
`useWriterConnection { it.withTransaction(...) }`.
