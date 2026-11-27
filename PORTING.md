# Porting conventions — TypeScript (`reference/src/`) → Kotlin (`android/core/`)

Faithful 1:1 port of the reference implementation. **Behavior is the spec**:
preserve every branch, guard, and comment-worthy invariant. Do not "improve"
semantics. Bugs are fixed later, not invented here.

## Package mapping

| Reference module | Kotlin package | File(s) |
|---|---|---|
| `src/core/contracts/*.ts` | `ai.learnharness.core.contracts` | one file per domain |
| `src/core/serial` (new) | `ai.learnharness.core.serial` | `CoreJson.kt` |
| `phases.ts` | `ai.learnharness.core.phase` | `Phases.kt` |
| `pending.ts` | `ai.learnharness.core.pending` | `Pending.kt` |
| `question-core.ts` | `ai.learnharness.core.question` | `QuestionCore.kt` |
| `native-messages.ts` | `ai.learnharness.core.msg` | `NativeMessages.kt` |
| `input-events.ts` | `ai.learnharness.core.input` | `InputEvents.kt` |
| `compaction.ts` | `ai.learnharness.core.compaction` | `Compaction.kt` |
| `tool-parts.ts` | `ai.learnharness.core.toolparts` | `ToolParts.kt` |
| `citations.ts` | `ai.learnharness.core.citations` | `Citations.kt` |
| `settings.ts` / `settings-resolution.ts` | `ai.learnharness.core.settings` | `Settings.kt` / `SettingsResolution.kt` |
| `view.ts` | `ai.learnharness.core.view` | `View.kt` |
| `graph.ts` / `coverage.ts` | `ai.learnharness.core.graph` | `Graph.kt` / `Coverage.kt` |
| `layout.ts` / `layout-settle.ts` | `ai.learnharness.core.layout` | `Layout.kt` / `LayoutSettle.kt` |
| `graph-deletion.ts` | `ai.learnharness.core.graphdel` | `GraphDeletion.kt` |
| `side-chat.ts` | `ai.learnharness.core.sidechat` | `SideChat.kt` |
| `prices.ts` / `cost-summary.ts` / `context-usage.ts` | `ai.learnharness.core.costs` | `Prices.kt` / `CostSummary.kt` / `ContextUsage.kt` |
| `themes.ts` | `ai.learnharness.core.theme` | `Themes.kt` |
| `render-settings.ts` | `ai.learnharness.core.render` | `RenderSettings.kt` |
| `session-markdown.ts` / `content-reader.ts` / `math-delims.ts` | `ai.learnharness.core.export` | `SessionMarkdown.kt` / `ContentReader.kt` / `MathDelims.kt` |
| `value-debris.ts` / `fuzzy.ts` / `argument-heal.ts` / `immutable-data.ts` | `ai.learnharness.core.util` | `ValueDebris.kt` / `Fuzzy.kt` / `ArgumentHeal.kt` / `ImmutableData.kt` |
| plugin-*.ts (deferred, P3) | `ai.learnharness.core.plugins` | `PluginStubs.kt` (absent-behavior stubs) |

## Naming

- Exported TS functions/consts keep their exact names as top-level Kotlin
  functions/properties in the mapped package.
- TS interfaces/types keep their exact names as Kotlin data classes / sealed
  types / typealiases.
- Module-private TS helpers stay Kotlin `private`.

## Type mapping

| TS | Kotlin |
|---|---|
| `unknown` | `JsonElement` (kotlinx.serialization) |
| `string` / `number`(id) | `String` |
| `number` (ms timestamps, tokens) | `Long` |
| `number` (prices, ratios, layout coords) | `Double` |
| `boolean` | `Boolean` |
| `T[]` / `readonly T[]` | `List<T>` |
| `ReadonlySet<T>` | `Set<T>` |
| `Record<string, X>` | `Map<String, X>` |
| `x?: T` (optional field) | `val x: T? = null` |
| `x?: T[]` (optional array) | `val x: List<T>? = null` |
| `T \| null` / `T \| undefined` | `T?` |
| string-literal union used as enum | `@Serializable enum class` with `@SerialName` values |
| tagged union (discriminated by a literal field) | sealed interface + `@Serializable` subclasses + `@JsonClassDiscriminator("<field>")` + `@SerialName("<literal>")` |

## Serialization

- All persisted types are `@Serializable` with the exact TS field names
  (property name = JSON key). Optional fields default to `null`; lists
  default to `emptyList()`; booleans default as noted per field.
- `CoreJson.json` is the one configured `Json` instance
  (`ignoreUnknownKeys = true`, `explicitNulls = false`, `encodeDefaults = true`).
- Use `CoreJson` element helpers (`str`, `bool`, `arr`, `num`) instead of
  raw casts when reading `JsonElement` payloads.

## Notes

- Keep the reference's doc comments where they explain WHY (invariants,
  owner rulings). Trim prose-only comments when porting.
- `ImmutableReadCache` port: identity-keyed memoization over `List` identity;
  the TypeBox validation-epoch logic is dropped (no TypeBox in Kotlin).
- Plugin modules are P3/deferred: implement the "absent" behavior so core
  paths read as no-plugin. Mark stubs `// PLUGIN DEFERRED (plan P3)`.
- DO NOT edit `reference/`. Output goes only under `android/core/`.
- Kotlin files must compile eventually, but correctness of the port comes
  first; unresolved imports between modules being ported in parallel are
  expected and will be reconciled.
