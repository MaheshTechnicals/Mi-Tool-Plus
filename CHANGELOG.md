# Changelog

All notable changes to **Mi Tool Plus** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses [Semantic Versioning](https://semver.org/).
The release workflow publishes the section that matches `versionName` in `app/build.gradle.kts`, so add a new `## [x.y.z]` section here before every release.

## [Unreleased]

### Added
- **Download Hub**: new page (cloud icon at the top right of Home) with cards for Fastboot ROMs, Recovery ROMs, Custom Recovery and Root Managers, a live summary of running downloads and a "My Downloads" list.
- Custom Recovery downloads (TWRP, OrangeFox, PitchBlack) searchable by device name or codename, filtered to Xiaomi / Redmi / POCO by default. Data comes from the daily-updated Mi Tool Plus recoveries API.
- Root Manager downloads (Magisk, KernelSU, KernelSU Next, APatch, SukiSU Ultra, ReSukiSU) with stable / pre-release channels, automatic CPU-architecture build selection, release notes, SHA-256 verification and one-tap install.
- ROM Download Manager: new **Download** button on the Flash screen (Fastboot filter) and on the Mi Assistant screen (Recovery filter) opens a searchable list of Fastboot and Recovery ROMs (device name or codename, from the miui-updates-tracker feed via jsDelivr). Downloads use a built-in 16-connection segmented downloader with pause/resume, background notification and MD5 verification, then hand the ROM straight to the flasher.
- In-app updater: checks the latest GitHub release, downloads the APK for your device's architecture, verifies its SHA-256 checksum and opens the installer (Settings > App updates, plus an automatic prompt on launch).

### Changed
- The release workflow no longer publishes the R8 `mapping.zip`.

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

[Unreleased]: https://github.com/MaheshTechnicals/Mi-Tool/compare/v2.1.0...HEAD
[2.1.0]: https://github.com/MaheshTechnicals/Mi-Tool/releases/tag/v2.1.0
