# Releasing

Releases are built and signed by `.github/workflows/release.yml`, triggered by
a `v*` tag. It builds the signed APK and AAB and attaches them to the GitHub
Release with auto-generated notes.

## Cutting a release

1. Bump `versionCode` / `versionName` in `composeApp/build.gradle.kts`.
2. Tag and push:

   ```bash
   git tag v0.1.0 && git push origin v0.1.0
   ```

3. The workflow builds a **signed** `LearnHarnessCompact-<version>.apk` (for
   sideloading) and `LearnHarnessCompact-<version>.aab` (for Play Store) and
   attaches both to the release.

## Signing

The release keystore is **never committed**. The Gradle signing config
(`composeApp/build.gradle.kts`) reads, in order:

1. `keystore.properties` (git-ignored) — `storeFile`, `storePassword`,
   `keyAlias`, `keyPassword`.
2. `KEYSTORE_*` environment variables (used by CI).

### Required secrets (CI)

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | base64 of the release keystore |
| `KEYSTORE_PASSWORD` | keystore password |
| `KEY_ALIAS` | key alias |
| `KEY_PASSWORD` | key password |

Set them at repo → **Settings → Secrets and variables → Actions**.

### Local signed build

Create a git-ignored `keystore.properties`:

```properties
storeFile=/absolute/path/to/release.keystore
storePassword=***
keyAlias=learnharness
keyPassword=***
```

Generate a keystore if you don't have one:

```bash
keytool -genkeypair -v -keystore release.keystore -alias learnharness \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -storepass <password> -keypass <password> \
  -dname "CN=LearnHarness Compact, O=LearnHarness, C=US"
```

**Back up the keystore and its passwords.** Losing the key means you can never
ship an update to Play under the same `applicationId` (`ai.learnharness`).
