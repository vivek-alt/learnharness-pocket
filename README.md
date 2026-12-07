# LearnHarness Compact

> ## ⚠️ Archived — the port was unsuccessful and is now abandoned
>
> This repository is kept as a record, **not as software to use**.
>
> The Android port never reached a usable state: on-device turns are too slow and
> the app feels unresponsive, where the desktop original is good. The Kotlin code
> below builds and its ported test suite passes, but parity in tests was never the
> hard part — what matters is how the thing feels in your hand, and it does not
> feel right.
>
> **Use the desktop app instead: [amosblomqvist/learnharness](https://github.com/amosblomqvist/learnharness).**
>
> Development stopped at `v0.2.5`. No further commits, issues, or pull requests.

A native Android port of [LearnHarness](https://github.com/amosblomqvist/learnharness) — an AI *agent harness for learning* that measures what you understand, plans a lesson, teaches it one reasoning step at a time, runs practice, and builds a persistent knowledge graph.

Built with **Kotlin** and **Compose Multiplatform**. No Node, no WebView: the pure domain and agent logic lives in a framework-free `:core` module, with Android persistence (`:data`) and UI (`:composeApp`) layered on top.

[![CI](https://github.com/vivek-alt/learnharness-pocket/actions/workflows/ci.yml/badge.svg)](https://github.com/vivek-alt/learnharness-pocket/actions/workflows/ci.yml)

## Status

Last state before the port was abandoned (`v0.2.5`): the pure domain layer
(`src/core/`) and the Kotlin agent loop are fully ported from the TypeScript
reference, with the ported test suite green —

- **1077 tests / 103 classes, 0 failures** (`:core:jvmTest`)
- `:composeApp:assembleDebug` → **BUILD SUCCESSFUL**
- Signed release pipeline builds `LearnHarnessCompact-<version>.apk` / `.aab`

## The app

<p align="center"><img src="docs/branding/icon-512.png" width="112" alt="LearnHarness icon"></p>

A phone-first Compose UI on top of that core:

- **Adaptive palette system** — Bloom (pink), Lavender, Ink, Paper plus the ten
  desktop presets, each with a tonally derived light/dark side and a
  System / Light / Dark preference.
- **Predictive back** through a real route stack (the gesture pops a screen
  instead of minimising the app), 44dp targets, edge-to-edge insets, IME-aware
  composer.
- **Rendered lessons**: markdown (headings, lists, quotes, tables, code fences with
  copy), inline/display math (Unicode fallback), images with pinch-zoom.
- **Home** with lesson search, long-press actions, review queue and graph tabs;
  **chat** with question/practice docks, plan sheet, read-aloud and turn abort;
  **settings** hub with appearance, agent/tools, providers, security, about; a
  three-page first-run tour.
- A launcher icon drawn from `docs/branding/icon.svg` (adaptive + monochrome).

Remaining UI and feature work is tracked in
[`UI_AND_FEATURE_PLAN.md`](UI_AND_FEATURE_PLAN.md): providers/keys table, model
slots, prompt overrides, practice depth, plugins, streamed dictation.


Full status table in [`docs/porting.md`](docs/porting.md); known deviations in [`RECONCILIATION.md`](RECONCILIATION.md).

## Quick start

```bash
./gradlew :core:jvmTest                 # 975 tests, 0 failures
./gradlew :composeApp:assembleDebug     # debug APK
./gradlew :composeApp:assembleRelease   # signed release APK (needs a keystore)
```

Or open the repo in **Android Studio** and run the `composeApp` configuration on an API 26+ device/emulator. Full toolchain in [`docs/development.md`](docs/development.md).

## Modules

```
├── core/          pure Kotlin — domain logic, agent loop, prompts (no Android imports)
├── data/          Room/Keystore/JSON persistence adapters (Android + JVM)
└── composeApp/    Compose Multiplatform app — UI + Android platform services
```

## Documentation

- [`docs/architecture.md`](docs/architecture.md) — modules, agent loop, turn lifecycle, persistence, platform layer
- [`docs/development.md`](docs/development.md) — toolchain, build, test, IDE, CI
- [`docs/releasing.md`](docs/releasing.md) — signing, secrets, cutting a release
- [`docs/porting.md`](docs/porting.md) — porting discipline + full status table
- [`UI_AND_FEATURE_PLAN.md`](UI_AND_FEATURE_PLAN.md) — UI/UX + feature-parity plan
- [`FEATURE_GAP_AUDIT.md`](FEATURE_GAP_AUDIT.md) — every capability vs the desktop reference
- [`ANDROID_PORT_PLAN.md`](ANDROID_PORT_PLAN.md) — the staged port plan

## Releases

Bump the version, tag, push — the `Release` workflow builds a **signed** APK + AAB and attaches them to the GitHub Release:

```bash
git tag v0.2.0 && git push origin v0.2.0
```

See [`docs/releasing.md`](docs/releasing.md).

## License

[AGPL-3.0](LICENSE) — same license as upstream. This is a derivative work of the AGPL-3.0 LearnHarness codebase; the full source is published here to satisfy the license's source-offer requirement.
