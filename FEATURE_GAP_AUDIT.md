# Feature gap audit — Android vs the desktop reference

Generated from a file-by-file comparison of the local reference clone
(`reference/`, upstream `9f15f73e`, v0.7.0) against `android/`.
Legend: **✅ present · 🟡 partial · ❌ missing · ⚪ not applicable on Android**.
"Core ported" means the pure logic exists in `:core` and the gap is UI/seam only.

Scale of the diff: the reference exposes **46 API route groups** and ~**180
components**; the Android `HarnessService` exposes **7 methods** (list, create,
read, view, send, abort, rename, delete). Everything below is the distance
between those two numbers.

---

## 0. New finding — content rendering is missing entirely

This is the single most visible gap and it was under-stated in
`UI_AND_FEATURE_PLAN.md`: the transcript renders `part.text` as **plain
`Text()`**. There is no markdown, math or code rendering anywhere in
`composeApp` (verified: no `Markdown`/`MathDelims`/LaTeX reference in the UI).

| Capability | Reference | Android |
|---|---|---|
| Inline markdown (bold/italic/inline code/links) | `components/md-blocks.tsx`, `host-markdown.tsx` | ❌ |
| Block markdown (headings, lists, quotes, rules, tables) | same | ❌ |
| Fenced code blocks (language label, copy) | `md-blocks.tsx` + `rich-code-blocks` plugin | ❌ |
| LaTeX math, inline + display | `components/transcript-math.ts`, `latex-glyph.tsx`, `export/MathDelims.kt` ported | ❌ |
| Mermaid diagrams | `mermaid-render.ts` | ❌ |
| Learner/assistant images | `submitted-images.tsx`, `image-card.tsx`, `svg-image.tsx` | 🟡 placeholder card only (`part.image` is base64 on the view) |
| "Answer presentation" normalisation | `answer-presentation.ts` ported | ❌ unused by UI |
| Copy/select text, code copy | `selection-actions.ts`, `selection-toolbar.tsx` | 🟡 platform selection only |

Consequence: a lesson that is written as structured markdown reads as one
paragraph wall. Fix this before adding more chrome.

---

## 1. Transcript & message surfaces

| Capability | Reference | Android |
|---|---|---|
| Thinking block (collapsible reasoning) | `thinking-block.tsx`, `ai-elements/reasoning.tsx` | ✅ collapsible text |
| Tool call cards (live + finished) | `artifacts/tool-call-card.tsx`, `live-tool-card.tsx` | ❌ one-line pill |
| Tool failure card with retry/details | `tool-call-card.tsx` | ❌ |
| Demo / visual / image artifacts | `artifacts/demo-card.tsx`, `visual-card.tsx`, `invert-disc.tsx` | ❌ |
| Subagent dispatch + worker result cards | `artifacts/dispatch-card.tsx`, `worker-result-presentation.ts` | ❌ |
| Background job card | `artifacts/job-card.tsx` | ❌ |
| Steer card (queued/steered message) | `steer-card.tsx`, `queued-steers.tsx` | ❌ |
| Probe-done card | `probe-done-card.tsx` | ❌ |
| Answered question card (collapsed after answer) | `answered-card.tsx` | ❌ (docks vanish) |
| Practice problem card + conclude card | `practice-cards.tsx` | 🟡 dock only |
| Plan block inline + plan window | `plan-block.tsx`, `plan-window.tsx` | 🟡 bottom sheet |
| Phase divider | `phase-divider.tsx` | ❌ |
| Compaction divider (with summary details) | `compaction-divider.tsx` | ❌ |
| Citations (chip, source card, comment) | `citation-chip.tsx`, `citation-source.ts`, `citation-comment-*.tsx` | ❌ (core `citations` ported) |
| Stats bar (tokens, cost, cache hit) | `stats-bar.tsx` | ❌ (core `costs` ported) |
| Reading/thinking pair view | `reading-thinking.tsx` | ❌ |
| "Send to user" narration blocking | core `NarrationGuard` ported | ✅ core |
| Malformed question recovery | `malformed-question.tsx` | ❌ (core ported) |
| Question preview while composing | `question-preview.tsx` | ❌ |

## 2. Session management & navigation

| Capability | Reference | Android |
|---|---|---|
| Flat session list, rename, delete | `sidebar.tsx`, `delete-session-dialog.tsx` | ✅ |
| Folders: create, rename, nest, delete | `sidebar-folders.tsx` | ❌ (`SessionFolders` core model **also missing**) |
| Drag a session into a folder | `useSidebarDrop` | ❌ |
| Session type filter (teach/practice) | `sidebar.tsx` | ❌ |
| Session title search | same | ✅ |
| Quick switcher / session overlay | `session-overlay.tsx`, `session-navigation.tsx` | ❌ |
| In-session find | `session-find.tsx` (core port missing) | ❌ |
| Session export to Markdown | `session-markdown.ts` ported | ❌ unused |
| Session settings (model/thinking per chat) | `chats/[id]/settings` route | ❌ |
| Side thread (clarification chat) | `side-thread.tsx` (core `sidechat` ported) | ❌ |
| Steering while a turn runs | `chats/[id]/steer` | ❌ |
| Attach images/PDF from composer | `attach-files-button.tsx` | ❌ (share-intent import only) |
| Dismiss pending question | `chats/[id]/dismiss` | ❌ |
| Abort confirmation dialog | `abort-turn-dialog.tsx` | ❌ (stops immediately) |
| Completion notification | Electron/desktop | ✅ (better than desktop) |
| Share text/PDF/photo into app | — | ✅ |
| Startup message / update banner | `startup-message.tsx`, `update-banner.tsx` | ⚪ (Play/GitHub updates) |

## 3. Providers, keys, models

The catalog is **already ported** — `core/service/Keys.kt` holds
`AUTH_PROVIDER_KEYS` (37 providers) and `AUTH_KEYS` (Deepgram, Tavily, Brave,
Exa, Firecrawl, Ollama) plus `keyStatuses()`, `keyValue()`, save/delete with
env-shadow semantics. Only the surface is missing.

| Capability | Reference | Android |
|---|---|---|
| Provider key table (masked, add picker, delete) | `settings/keys-section.tsx` | ❌ (catalog + store ready) |
| Env-owned rows read-only / shadow warning | same | ❌ (status model ready) |
| Tool keys (search + dictation) | same | ❌ |
| Custom OpenAI-compatible endpoint | custom-provider route | 🟡 basic (no discovery/overrides) |
| Model slots Strong / Cheap / Vision | `agent-section.tsx` §Models | ❌ (settings + catalog ported) |
| 13 background roles + per-role overrides | same | ❌ (`ROLE_SLOT` ported) |
| Thinking level per slot/session | `thinking-default.ts` | ❌ (defaults only) |
| Cache retention per slot | `cache-retention-menu.tsx` | ❌ |
| Model catalog + refresh | `/api/models` | ❌ (catalog functions ported) |
| Model picker (cost/context/modality) | `model-picker.tsx` | ❌ |
| Refusal cards: no model / no key | `modelsNotConfigured`, `providerKeyMissing` | ❌ (pure functions ported) |
| Subscriptions (ChatGPT, Claude Code, Copilot, Grok) | `subscription-connections.tsx`, `chatgpt-connection.tsx` | ⚪/❌ (stubs) |
| Setup wizard / zero-key CTA | `setup-cta.tsx`, `setup-dialog.tsx` | ❌ (tour only) |

## 4. Agent settings

| Capability | Reference | Android |
|---|---|---|
| Tool toggles | `agent-section.tsx` §Tools | ✅ |
| Graph tools switch | same | ❌ |
| Quizzing mechanics | same | ❌ |
| File-access restriction + folder list | same | ❌ (policy core ported; needs SAF picker) |
| Worker concurrency | same | ❌ |
| Prompt overrides: list, switches, editor, delete | `prompt-segment-*.tsx` (store + segments ported) | ❌ |
| Search engine preference | `search-menu-list.tsx` (resolver ported) | ❌ |
| Dictation language | `dictation-language.tsx` | ❌ |
| Compaction threshold / include reasoning | `agent-section.tsx` | ❌ |
| Graph extraction chunk budget | `agent-section.tsx` | ❌ |
| Cache retention / data retention | `cache-retention-menu.tsx` | ❌ |
| Plugin settings pages | `plugin-settings-page.tsx` | ❌ |

## 5. Knowledge graph

| Capability | Reference | Android |
|---|---|---|
| Canvas with pan/zoom | `graph-canvas.ts`, `graph-view.tsx` | ✅ (double-tap fit added) |
| Node selection + context card | `graph-context-card.tsx` | ❌ |
| Chain table + chain navigation | `chain-table.tsx`, `chain-navigation.ts` | ❌ (core `chains` ported) |
| Coverage / extraction coverage view | `extraction-coverage.tsx` (core ported) | ❌ |
| Folder filter | `graph-folder-filter.tsx` | ❌ |
| Source directory (add/remove sources, folders) | `source-directory.tsx`, `source-folder-tree.tsx` | ❌ (`SourceOrganizationStore` is a `JsonElement` placeholder) |
| Notes/PDF import | `notes-import.tsx`, queue | ✅ one-at-a-time dialog |
| Graph import/export | `/api/graph/import` | 🟡 import only |
| Graph costs view | `/api/graph/costs` | ❌ (pricing ported) |
| Node/source deletion | `delete-node-dialog.tsx`, `delete-source-dialog.tsx` | ❌ (core `graphdel` ported) |
| Graph render settings | `/api/graph/render-settings` | ❌ |

## 6. Practice, questions, review

| Capability | Reference | Android |
|---|---|---|
| Native practice (thinking-first) | `practice-dock.tsx` | ✅ |
| Practice history + records | `practice-cards.tsx` (core `PracticeRecord` ported) | ❌ |
| Conclude / reveal model solution card | `ConcludeCard` | ❌ |
| Confidence slider (rail) | `confidence-rail.tsx` | ❌ |
| Adaptive question layout | `adaptiveQuestions` setting | ❌ |
| Question editor (teacher tools) | `question-editor.ts` | ⚪ (agent-side; core ported) |
| Plugin practice problems (flashcards, coding, drawing) | `plugin-problem-*.tsx` | ❌ (stubs) |
| FSRS review queue | `review.tsx`/plugin | ✅ native |
| Quiz / explain / ask docks | `question-dock.tsx` | ✅ |

## 7. Plugins

Reference: `docs/plugin-architecture.md`, 4 core plugins (`flashcards`,
`coding-questions`, `drawing-pad`, `rich-code-blocks`) + community packages,
manifest API v1, JS backend + frontend, per-plugin settings, surfaces, worker
cards, shortcuts.

Android: `core/plugins/PluginStubs.kt` only (absent behavior). **No host, no
packages, no settings, no surfaces.** Blocked on the SPI-vs-JS decision.

## 8. Dictation & speech

| Capability | Reference | Android |
|---|---|---|
| On-device STT | — (browser/Electron) | ✅ `SpeechRecognizer` |
| Deepgram Nova-3 streaming | `dictation.tsx` + `/api/stt/token` | ❌ |
| Dictation language | `dictation-language.tsx` (canonical table not ported) | ❌ |
| Mic in answer docks | `plugin-dictation.tsx` | ❌ |
| TTS read-aloud | `reading-thinking.tsx` | ✅ basic (no voice/rate picker) |

## 9. Search

| Capability | Reference | Android |
|---|---|---|
| Engine resolution (key → live engine) | `search.ts` + `SearchService.kt` | ✅ core |
| Search tool for the agent | `SafeFetch`/`Web.kt` | ✅ core |
| Key entry + engine preference + status UI | `search-menu-list.tsx` | ❌ |
| Citation chips from search results | `citation-chip.tsx` | ❌ |

## 10. Desktop-only (not ported, by design)

Electron auto-update, local-font enumeration, Claude Code CLI bridge, ChatGPT
OAuth browser flow, AWS/Vertex/Azure credential chains, keyboard shortcut
registry (⌘-based), file drag-and-drop, window chrome.

---

## 11. Top 10 by user-visible impact

1. **Markdown / math / code rendering** — the lesson body is the product.
2. **Providers & keys table** — one screen unlocks models, search, dictation;
   the catalog is already in `:core`, so this is UI + a small controller.
3. **Images in the transcript** (learner photos, generated figures) — base64 is
   already on the view model; needs a decode + zoom surface.
4. **Model slots + catalog** — "strong/cheap/vision" is the reference's model UX.
5. **Tool call cards** (progress, failure, retry) — today a turn that fails
   mid-tool looks like a stall.
6. **Folders + in-session find + quick switcher** — session management at scale.
7. **Prompt overrides** — power feature, store and segments already ported.
8. **Practice depth** (history, conclude card, confidence) — the app's identity.
9. **Citations + stats bar** — makes the teacher's claims checkable.
10. **Error/refusal surfaces** — every failure state exists in core; none is
    shown as a fixable card.

## 12. Corrections to the earlier plan

- `UI_AND_FEATURE_PLAN.md` Phase 1 said the provider catalog needed a port. It
  does not — `Keys.kt` already carries 37 provider rows + 6 tool keys with
  status/save/delete semantics. Phase 1 is **UI + controller only**.
- Content rendering was missing from that plan's phase list; it is now Phase 0
  (before providers), because no amount of chrome fixes a paragraph wall.
- Plugins affect more surfaces than listed: settings pages, dock variants,
  worker cards and shortcuts all hang off the host.

## 13. Suggested next slice

1. `ui/Markdown.kt` — a small CommonMark subset renderer (paragraphs, headings,
   lists, quotes, emphasis, inline code, fenced code, rules, links) +
   `MathDelims` inline/display + a mono code block with copy. Test with the
   reference's own lesson fixtures.
2. `ui/KeysScreen.kt` + `core/app/KeysController.kt` — the 37-row table, add
   sheet, masked statuses, delete, search/dictation groups with live availability.
3. Image parts: decode `part.image` → `Image` with pinch-to-zoom sheet.

Those three turn the app from "shell" into "usable".
