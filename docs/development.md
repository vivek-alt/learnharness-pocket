# Development

## Toolchain

| Component | Version |
|---|---|
| Gradle | 8.11.1 (wrapper committed) |
| JDK | 21 (target 17) |
| Kotlin | 2.1.0 |
| AGP | 8.7.3 |
| Compose Multiplatform | 1.7.3 |
| Android SDK | compileSdk 35, minSdk 26, targetSdk 35 |
| Room / KSP | 2.7.2 / 2.1.0-1.0.29 |

Versions are pinned in `gradle/libs.versions.toml`.

## Build & test

```bash
./gradlew :core:jvmTest                 # ported spec — 975 tests / 90 classes
./gradlew :composeApp:assembleDebug     # debug APK
./gradlew :composeApp:assembleRelease   # signed release APK (needs a keystore)
./gradlew :composeApp:bundleRelease     # signed release AAB
```

`./gradlew` uses the committed wrapper (Gradle 8.11.1); no system Gradle is
needed. A local `local.properties` with `sdk.dir=` (or the `ANDROID_HOME`
environment variable) points Gradle at the Android SDK.

### Test results

`:core:jvmTest` XML output is under `core/build/test-results/jvmTest/*.xml`.
The ported suite is **975 cases / 90 classes, 0 failures (4 documented skips)**.

## IDE

Open the repo root in **Android Studio** (bundled JDK + SDK) and run the
`composeApp` configuration on an API 26+ device/emulator. No wrapper download
is required — the wrapper JAR is committed.

## CI

`.github/workflows/ci.yml` runs on push to `main` and on pull requests:
JDK 21 + Android SDK 35, then `:core:jvmTest` and `:composeApp:assembleDebug`,
uploading the debug APK and test results as artifacts.
