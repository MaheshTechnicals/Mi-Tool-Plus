# Changelog

All notable changes to **Mi Tool Plus** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses [Semantic Versioning](https://semver.org/).
The release workflow publishes the section that matches `versionName` in `app/build.gradle.kts`, so add a new `## [x.y.z]` section here before every release.

## [Unreleased]

### Added

- Release workflow automatically builds, verifies, and publishes signed APKs when a matching `vX.Y.Z` tag is pushed.
- **Universal Flasher:** open 7z, TAR, TAR.GZ/TGZ, TAR.XZ/TXZ, TAR.BZ2/TBZ2, TAR.ZST/TZST, and single-stream GZIP, XZ, BZIP2 and Zstandard packages, including nested ROM archives.
- **Flash plans:** View Steps shows the exact order, target and phase. Destructive operations require review and confirmation. The extracted image list supports per-partition Skip, and unfamiliar attached images prompt for a target.
- **Scripts:** expanded Windows batch and shell loops, variable wrappers, vendor logical-partition names, and explicit create, delete and resize commands. Packages with their own slot and wipe handling can use the provided script or built-in wizard.
- **Device logs:** improved logcat, recovery and dumpsys capture. Root probing is opt-in and off by default.
- **CI & regression tests:** added an unsigned PR/push workflow running `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleDebug`, and static site checks, backed by offline regression suites for scripts, payload extraction, USB reconnects, HTTP range extraction, downloads, and SNTP validation.

### Changed

- **Website & diagnostics:** updated the static site fallback/metadata handling (eliminating stale `2.3.0` offline strings) and added focus trapping with background `inert` state to the screenshot lightbox; trimmed repository diagnostics to a redacted app-filtered logcat excerpt.

### Fixed

- Updated the legacy Android CI workflow to use JDK 17, required by Gradle 9.
- **Universal Flasher:** Recovery after flash selects and sends the recovery reboot. Failed steps stop the flash and show the device error. Failure details can prompt a switch to FastbootD. Delayed loaded partition count logging until asynchronous plan verification completes.
- **USB & reconnect safety:** serialized Fastboot verification, suppressed duplicate permission requests, made USB cooldown maps thread-safe, ensured cancelled USB probes close open handles, and verified device serial continuity across Bootloader/FastbootD/ADB reconnects.
- **FastbootD & raw chunking:** ROM plans default to resizing the exact logical partition and slot immediately before flashing. Sparse images use their expanded size, and raw images use their exact file length (with bounded streaming fallback when provider metadata size is unavailable and preflight verification against `max-download-size` chunk padding). View Steps and confirmation show the resize. Image-only resizes use the confirmation button, while other destructive actions also require the acknowledgement checkbox.
- **Slot, script & flashing safety:** removed implicit partition deletion, creation and resizing from Universal Flasher image operations; enforced strict A/B slot matching without cross-slot fallback; evaluated script variables in source order and static batch/shell conditionals cleanly (while blocking dynamic conditionals containing Fastboot writes and fixing Android ICU brace regex syntax); selected scripts deterministically regardless of archive order; rejected invalid Mi Flash logical partition sizes and surfaced non-benign delete failures; reused active USB leases cleanly for terminal `adb sideload`; stopped transfers safely on foreground service timeouts.
- **OTA Payload & extraction:** enforced operation and partition SHA-256 verification, produced byte bounds, extent bounds/non-overlap checks, safe partition name/duplicate checks, and atomic staging before publishing extracted `payload.bin` images.
- **Downloads, Remote Extractor & timing:** validated HTTP 206 `Content-Range` intervals and HTTP 200 bounds in Remote Firmware Extractor; isolated per-item partial/state files, serialized download lifecycle operations, and enforced strong `ETag`/`Last-Modified` (`If-Range`) validation on chunked downloads; isolated in-app update attempts by generation; fell back to descriptor length when queried content size is non-positive; added strict SNTP source, mode, originate timestamp, RTT, and clock offset validation.
- **Updates & lint:** debug builds no longer offer the release update, which installed as a second app next to the debug app; fixed compiler and Android lint warnings/errors (`SuspiciousIndentation`, `LocalActivity`, deprecated `getExternalFilesDirs`).

## [2.3.0] - 2026-12-15

### Added
- **Modules** in the Download Hub: browse and download Magisk / KernelSU / APatch modules from the Magisk Modules Alt Repo (`modules.json` via jsDelivr). Search by name, author or category, sort by latest, popular or A–Z, filter verified modules, see size, stars, update date, supported Android API and features, pick any older version and open readme, support or donate links.


### Fixed
- **Downloads:** unfinished downloads are kept under a private `.part` name with a resume map written before the first byte, so a killed app can no longer show a half-downloaded file as Ready.
- **Downloads:** only a finished file whose checksum matches may be installed or handed to the flasher; a failed or unchecked file shows "Check failed / Not verified" and the Install/Use buttons are replaced. Restored files are re-verified automatically.
- **Downloads:** every byte range must match what was requested, corrupt resume maps are skipped instead of breaking the Hub, cancel/delete wait for the old writer, and running downloads can no longer be hidden from the list.
- **Root Managers:** x86 no longer picks the x86_64 APK; an unclear match asks you to choose a build, and Retry keeps the build you chose.
- **Modules / catalogs:** one malformed module no longer breaks the Hub; filenames keep a literal `+`; a broken server answer can no longer replace the last good cached catalog; links that cannot open show a message instead of failing silently.
- **App update:** the update is accepted only with a matching SHA256SUMS entry, exact size, same package, newer version and same signing key.
- **Mi Assistant:** if Xiaomi's server warns that a package may erase data, you must confirm before anything is sent.
- **Mi Flash:** "Save User Data" never falls back to a wipe script, and clean/lock modes no longer guess a plan from loose images.
- **Universal:** a `super_empty` file name can no longer turn a normal flash into a super wipe, a short source can no longer be zero-padded into a "complete" image, and extracted partitions reach their full declared length.
- **Website / release:** the download button no longer offers x86_64 for x86; release cleanup only touches this workflow's own old runs (off by default) and a release is never deleted and re-created.

- **Flashing safety:** the Universal flasher no longer deletes the other slot's partitions or resizes partitions to zero on its own, and a "no space" error stops instead of widening the change; every typed fastboot command goes through one destructive-command policy (confirm required, also checked right before sending); slot A/B images can no longer answer for each other; Mi Flash blocks when the phone's codename is unknown, and a relock when rollback values are unknown; a blank or malformed single-image target is refused.
- **USB:** reboot, slot switch and typed commands now respect the same lock as flashing, so they cannot interrupt a running transfer; invalid sparse images and phones that report a small download limit are handled instead of looping or being re-sliced as raw data; a failed `wipe` no longer says "wiped" when only cache was erased.
- **Firmware extraction:** incremental (delta) OTA payloads and undecodable data are refused instead of writing a corrupt image.
- **Privacy / timing:** credentials are never saved as plaintext if the Android Keystore fails; Mi Apply no longer arms on an unconfirmed device clock; background services stop cleanly when Android's time limit is reached; an old temporary sideload ZIP can no longer be reused.

## [2.2.0] - 2026-12-06

### Added
- **Download Hub**: a new page, opened from the cloud icon at the top right of Home, with cards for **Fastboot ROM**, **Recovery ROM**, **Custom Recovery** and **Root Managers**. It shows live totals for running downloads, recent downloads and a full **My Downloads** list.
- **ROM downloads** for Fastboot and Recovery ROMs, searchable by device name or codename (miui-updates-tracker feed via jsDelivr), with Fastboot / Recovery and Stable / Weekly filters. A **Download** button on the Mi Flash screen opens the Fastboot list and one on the Mi Assistant screen opens the Recovery list. A downloaded ROM goes straight to the flasher or to Mi Assistant.
- **Custom Recovery downloads** (TWRP, OrangeFox, PitchBlack) from the daily-updated Mi Tool Plus recoveries API. Filtered to Xiaomi, Redmi and POCO by default, with an "All brands" switch and per-recovery filters. Each device lists its builds with version, channel, size and date.
- **Root Manager downloads** (Magisk, KernelSU, KernelSU Next, APatch, SukiSU Ultra, ReSukiSU) from the daily-updated root managers API. Stable and pre-release channels, release notes, automatic selection of the APK that matches your phone's CPU, a manual "Choose build" list, SHA-256 verification and a one-tap **Install**.
- **Built-in fast downloader**: 16 parallel connections, pause and resume (even after the app restarts), automatic retries, free-space check, background notification and MD5 / SHA-256 verification.
- **Download management**: confirmation dialog before every download, file sizes shown in B / KB / MB / GB, redesigned file and download cards, a three-dot menu (properties, verify checksum, share, copy checksum or link, remove from list, delete) and **multi-select** with select all, remove from list and bulk delete.
- **In-app updater**: checks the latest GitHub release, downloads the APK for your device's architecture, verifies its SHA-256 checksum and opens the installer (Settings > App updates, plus an automatic prompt on launch).
- Responsive layouts for the new pages: two tabs on phones, side-by-side panes and a four-column hub on tablets.

### Changed
- The release workflow is manual only and no longer publishes the R8 `mapping.zip`.
- Download notifications and the foreground service now cover every kind of download, not only ROMs.

### Fixed
- The app could crash after deleting or cancelling a download because the download service was stopped before it finished starting.

## [2.1.0] - 2026-12-05

First public open-source release.

### Added
- **Universal Flasher** with guided A/B and FastbootD ROM wizard, single-partition flasher, `payload.bin` and ROM ZIP extractor, universal ADB sideload, custom Fastboot/ADB command runner, reboot modes, A/B slot switch and diagnostic log export (built on components from Leaf Flasher).
- **Mi Assistant** official-ROM check and verified Mi-Recovery sideload (MD5/SHA-1 validated by Xiaomi), plus standard ADB sideload for custom recoveries.
- **Mi Apply** Beijing-time clock with NTP sync, API latency probe, timing profiles, multi-shot burst engine, run history and a separate **Burst & Timing** settings page.
- **Remote Firmware Extractor** for pulling single images from remote ROM ZIP / `payload.bin` links using HTTP Range requests with SHA-256 verification.
- Signed release APKs for **arm64-v8a, armeabi-v7a, x86, x86_64 and universal**, published to GitHub Releases by the new release workflow together with the changelog and SHA-256 checksums.
- Project documentation: README with screenshots, contributing guide, code of conduct, security policy, issue and pull-request templates, CI workflow and Dependabot.
- Gradle wrapper committed so anyone can build with `./gradlew`.
- Animated splash screen and a modern exit-confirmation dialog on Home (warns when a USB job is running).

### Changed
- Complete UI redesign: compact Material 3 typography and spacing, responsive bottom bar / navigation rail, and modern dialogs, toasts and snackbars across every screen.
- Mi Unlock token reading now uses only `token:` lines (like the reference tool) and sends blank extra device info to the unlock server.
- Mi Apply layout is smaller; the Beijing telemetry card is compact and configuration moved to its own page.
- Dependencies updated: Compose BOM 2026.12.00, Navigation Compose 2.10.2, Activity Compose 1.13.0, Core KTX 1.19.1, DocumentFile 1.1.0, org.json 20260814.

### Fixed
- Mi Apply community token is now captured after Xiaomi sign-in (the login no longer finishes before the token arrives) and is kept when you sign in again.
- When Xiaomi does not issue a community token (for example some China-region accounts) the app now tries an alternate portal and clearly tells you to paste the token manually.

[Unreleased]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/compare/v2.3.0...HEAD
[2.3.0]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/compare/v2.2.0...v2.3.0
[2.2.0]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/compare/v2.1.0...v2.2.0
[2.1.0]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/releases/tag/v2.1.0
