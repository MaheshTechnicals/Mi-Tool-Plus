# Contributing to Mi Tool Plus

Thanks for helping! Bug reports, ideas, documentation fixes and pull requests are all welcome.

## Ways to help

- **Report a bug** - use the *Bug report* template and include your phone model, Android version, app version and the in-app log (Settings → Share Logs). Remove tokens and cookies first.
- **Suggest a feature** - use the *Feature request* template.
- **Send a pull request** - small, focused changes are the easiest to review. Open an issue first for large changes.

## Development setup

1. Install **JDK 17** and the **Android SDK** (compile SDK 37).
2. Clone and build:
   ```bash
   git clone https://github.com/MaheshTechnicals/Mi-Tool.git
   cd Mi-Tool
   ./gradlew :app:assembleDebug
   ./gradlew :app:testDebugUnitTest
   ```
3. Open the project in Android Studio (latest stable) and run the `app` configuration. The debug build uses the id `com.maheshtechnicals.mitoolplus.debug`.

A physical Android phone with USB OTG and a target device is needed to test flashing. Without hardware you can still work on the UI, parsers and unit tests.

## Code guidelines

- Kotlin official style, Jetpack Compose and Material 3. Reuse `Dimens`, `MiToolShapes` and the dialog components in `ui/components` instead of hard-coding sizes.
- Keep USB work behind `UsbHub.runExclusive` so two tools never talk to a device at once.
- Never log or display full tokens; use the masking helpers.
- Add or update unit tests (`app/src/test`) when you change parsing, token handling or timing code.
- Keep user-facing text short and in simple English.

## Pull request checklist

- [ ] `./gradlew :app:testDebugUnitTest` passes
- [ ] `./gradlew :app:lintVitalRelease` passes
- [ ] Screenshots attached for UI changes (dark and light if possible)
- [ ] `CHANGELOG.md` updated under **[Unreleased]**
- [ ] No secrets, keystores or personal data in the diff

Use clear commit messages, for example `fix: keep community token on re-login`.

## Releasing

Releases are created by the **Release** workflow (maintainers only).

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Add a `## [x.y.z] - YYYY-MM-DD` section to `CHANGELOG.md` (the workflow publishes this text as the release notes).
3. Merge to the default branch.
4. Create and push a matching version tag, for example `git tag vX.Y.Z && git push origin vX.Y.Z`. This automatically starts the **Release** workflow. You can still start it manually from **Actions → Release → Run workflow**.

The workflow runs tests and lint, builds signed APKs for `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` and `universal`, verifies the signatures, and publishes a GitHub Release with the changelog, auto-generated "What's changed" list, APKs, and `SHA256SUMS.txt`. The pushed tag must match `versionName`; the workflow will not overwrite an existing release.

### Required repository secrets

Add these in **Settings → Secrets and variables → Actions**:

| Secret | Value |
| :--- | :--- |
| `ANDROID_SIGNING_KEY` | Your keystore file encoded in Base64 (`base64 -w0 release.keystore`) |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_ALIAS` | Key alias |
| `ANDROID_KEY_PASSWORD` | Key password |

Keep the keystore backed up somewhere safe. If you lose it, users cannot update the app. Never commit it.

## License

By contributing you agree that your contributions are licensed under the [Apache License 2.0](LICENSE).
