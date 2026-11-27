# LearnHarness Compact

A native Android port of [LearnHarness](https://github.com/amosblomqvist/learnharness) — an AI *agent harness for learning* that measures what you understand, plans a lesson, teaches it one reasoning step at a time, runs practice, and builds a persistent knowledge graph.

Built with **Kotlin** and **Compose Multiplatform**. No Node, no WebView: the pure domain and agent logic lives in a framework-free `:core` module, with Android persistence (`:data`) and UI (`:composeApp`) layered on top.

[![CI](https://github.com/vivek-alt/learnharness-pocket/actions/workflows/ci.yml/badge.svg)](https://github.com/vivek-alt/learnharness-pocket/actions/workflows/ci.yml)

## Status

The pure domain layer (`src/core/`) and the Kotlin agent loop are fully ported from the TypeScript reference, with the ported test suite green:

- **975 tests / 90 classes, 0 failures** (`:core:jvmTest`)
- `:composeApp:assembleDebug` → **BUILD SUCCESSFUL**
- Signed release pipeline builds `LearnHarnessCompact-<version>.apk` / `.aab`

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
- [`ANDROID_PORT_PLAN.md`](ANDROID_PORT_PLAN.md) — the staged port plan

## Releases

Bump the version, tag, push — the `Release` workflow builds a **signed** APK + AAB and attaches them to the GitHub Release:

```bash
git tag v0.2.0 && git push origin v0.2.0
```

See [`docs/releasing.md`](docs/releasing.md).

## License

[AGPL-3.0](LICENSE) — same license as upstream. This is a derivative work of the AGPL-3.0 LearnHarness codebase; the full source is published here to satisfy the license's source-offer requirement.
