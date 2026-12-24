# Changelog

All notable changes to **Mi Tool Plus** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses [Semantic Versioning](https://semver.org/).
The release workflow publishes the section that matches `versionName` in `app/build.gradle.kts`, so add a new `## [x.y.z]` section here before every release.

## [Unreleased]

## [2.5.0] - 2026-12-25

### Added

- **Account card on the Unlock tab:** shows your Mi Account name; the account ID is hidden until you tap the eye, and can be copied. If Xiaomi does not give a name, it says "Xiaomi User".
- **Unlock permission and waiting time:** the Unlock tab shows your Mi Community unlock permission (approved until, blocked until, not applied yet, account too new). When Xiaomi asks you to wait, a countdown with the date is shown and kept.
- **Armed Mi Apply runs in the background:** a notification with Cancel keeps an armed burst alive with the screen off.

### Changed

- **Choose Target Partition:** every partition, including the full list and search results, now shows as a tile with an icon and a short description, not only the popular ones.
- **Home:** once signed in, only the profile icon is shown.
- **Mi Flash is stricter:** it stops instead of skipping when a ROM file is missing, when there is no script for the chosen strategy, or when the phone model or anti-rollback version cannot be checked. Full ROMs are refused in FastbootD.
- **Universal Flasher:** scripts that hide flash steps in functions, menus or `goto` are blocked instead of flashed partially; "Keep Data" never flashes userdata; the active slot is switched only when needed, after asking.
- **Updated:** Kotlin 2.5.0, core-ktx 1.20.0, activity-compose 1.13.1, xz 1.13, zstd-jni 1.6.0-3, Gradle 9.9.4.
- **`--slot=` in scripts** is expanded into explicit per-slot steps (see Security), so a plan can show more steps than before.
- **OTA payloads without a partition hash** are refused.
- **Foreground service type** for USB work is now `connectedDevice` (with `dataSync` as a fallback). The manifest gains `FOREGROUND_SERVICE_CONNECTED_DEVICE` and `CHANGE_NETWORK_STATE` (a normal permission that satisfies the type's start rule).

### Fixed

- **Mi Flash:** Cancel and Pause wait for the current write to finish; fixed relock commands, wipe-super, disable-verity, `.melf` firmware, and flashing after switching to FastbootD; truncated archives are detected before anything is written; recovery ZIPs are no longer treated as Fastboot ROMs; changing the strategy updates the status.
- **Universal Flasher:** images and settings from one ROM no longer carry over to the next; stock Xiaomi `.bat` ROMs load again; `boot_b` / `vbmeta_b` write that slot; format, `flashing` and `oem` script steps, zstd OTAs and super wipe work; loose `.img` files and `payload.bin` load; delete commands over ADB always ask first; the progress notification stays correct when you switch tabs.
- **USB and ADB:** a cancelled command can no longer pick up an old reply; stalled log grabs and sideloads fixed; a second phone can no longer take over a live session; a notification tap or Scan no longer drops a running operation; plugging a phone in no longer opens a second copy of the app.
- **Mi Apply:** bursts no longer stop before midnight or bunch up; "Arm for Tomorrow" no longer skips a day; an armed burst never fires hours late; results are shown; tokens ending in "=" work; the offsets sheet scrolls.
- **Mi Assistant:** the previous phone's details are never reused; cancelling a sideload asks first; "Verify & Flash" says why it cannot start.
- **Sign-in and unlock:** "Re-Sign In" shows the login form again; switching accounts keeps nothing from the old one; one unlock no longer marks every later phone as unlocked; "Clear Token" removes only the token and asks first.
- **Download Hub and updates:** fixed a crash for ROMs without a published MD5; updates work on Android 9 and 10; Resume no longer restarts from 0%; "Remove from list" stays; better ROM search; more recovery devices show by name.
- **Extractor:** every file is checked, failed downloads are removed, long extractions continue in the background.
- **Screens:** Back no longer leaves a blank app; "Home" no longer reopens the Download Hub; status bar icons are readable after rotation; settings, chips and dialogs fit small screens and large text.
- **Website:** timing and notification descriptions match the app.
- **Saving to Downloads:** an older copy of an extracted image is removed only after the new one has been written completely.
- **Storage:** unpacking always leaves some space free, selected-partition extraction checks the space first, and temporary size-check copies are deleted.
- **Format:** pressing Cancel in the notification no longer drops the protection of a running format, which cannot be interrupted.
- **Screens, last pass:** dialogs and the header scroll in landscape or with large text; the file picker asks before loading a tapped file; scroll position survives switching tabs; status colours are readable in the light theme; a message saying something did not connect no longer shows a success tick.
- A resize step is skipped when the phone says the partition is not a logical one, and partial OTA packages are reported in the log.
- **Cancel:** a running typed command can be cancelled; a slow image is no longer sent twice after a timeout; a sideload never starts from a partly buffered package and checks free space first.
- **Screen actions:** messages can be dismissed; buttons stay disabled while something else runs and grow with large text; every extracted image can be loaded; Back in the file picker goes up a folder; the device card no longer asks you to connect a phone that is connected; the log console keeps following new lines; the EDL warning says the screen will go black; you are told when notifications are off.
- **Back during an operation** no longer closes the Universal Flasher and cancels a running flash; a message explains how to stop it safely.
- **Foreground service:** it now starts only when an operation is really running (not on a button click that is then cancelled), stops when that operation ends, and is also used for ROM unpacking, extraction and format. Notification Cancel keeps the protection until the step has ended. The service no longer crashes if Android refuses `startForeground`, and the download service no longer restarts itself in a loop after its time budget. A false "interrupted operation" banner on the next launch is gone.
- **Enter sideload mode** now takes the USB lease and cannot reboot the phone between two commands of a flash. A single-partition flash can be cancelled (notification, time limit or the new Cancel button).
- **Single-partition flash** refuses to guess the slot (it used to fall back to slot a when the active slot could not be read).
- **After a successful ROM flash** the plan that pointed at the deleted unpacked files is cleared, so it cannot be started again half way.
- **Loading another ROM** is refused while a flash or unpack is running, and a second load cancels the first.
- **Crashes:** background USB / ROM / parser tasks no longer crash the app on an unexpected exception; the duplicate-key crash in the inspect list is gone; the all-files-access fallback no longer crashes on phones without that settings screen.
- **Heavy file deletes** (extracted ROM, temporary images) run off the main thread; several state races (sideload cancel, terminal output) were fixed.
- **Screens:** the progress card says "Failed at step 4 of 10", "Cancelled at step..." or "Completed" instead of a raw state name, and long partition names in the picker wrap to two lines.

### Security

- The Xiaomi `passToken` is only sent to `account.xiaomi.com`.
- Account ID, device token, unlock token and more serial number formats are kept out of shared logs and clipboard previews.
- **Flash scripts, last pass:** `-w` on the same line as another command no longer swallows it (`fastboot -w flash boot boot.img` used to keep only the data wipe); a value assigned inside a condition that cannot be evaluated is treated as unknown; a branch after such a condition is never chosen.
- **Mi Flash lock state:** a clean flash refuses a script that relocks the bootloader, "clean all and lock" refuses a script with no lock command, and commands that are not supported (`format`, `reboot-edl`) are listed as skipped instead of disappearing.
- **Before the first write:** a plan with `_a`/`_b` partitions is refused on a phone without A/B slots, and a changed image or a resize that needs an explicit slot is found before anything is erased or written.
- **One USB user at a time:** reboot and recovery queries on the Home and Mi Assistant screens wait their turn, the lock-state check no longer talks to the phone during a transfer, and the reconnect check also covers ADB mode.
- **USB and ADB checks:** a different phone seen while reconnecting is rejected before it is shown anywhere; erasing gets 15 minutes; an ADB command reports failure when it is rejected, cut off or times out; a read error no longer replaces the ADB key; you now have 45 seconds to tap "Allow USB debugging".
- **Flash plan checks:** a resize that would be refused after `wipe-super` is now refused before anything is written; a script's `set_active` follows the chosen slot; a file named for one slot replaces only that slot's step; unresolved slot variables are blocking; the confirmation also covers slot and dm-verity flags; `metadata`/`cache` may be missing during a wipe.
- **Extraction checks:** copies to a chosen folder are written under a temporary name and renamed; a failed check is no longer retried through slower paths; every selected image must be produced; `payload.bin` is matched by its exact name; ZIP files with long comments or Windows path separators open; incremental payload versions are refused.
- **Log bundle:** serial numbers, IMEI-like numbers and MAC addresses are masked in collected device logs.
- **USB / fastboot (Universal Flasher):** the fastboot wire protocol moved into its own tested layer (`FastbootWire`, 10 tests against a fake device).
  - A failed or timed-out USB write inside a download is never re-sent (Android cannot say how many bytes the phone already took, so a retry could duplicate bytes inside a flashed image).
  - The phone must answer `DATA` for exactly the requested size, and a download above 4 GiB is refused before anything is sent.
  - After a timeout, a cancel or an abandoned download the link is re-synchronised first, so a late reply can no longer be taken as the answer to the next command.
  - `download` and `flash` run under one lock, so nothing can touch the download buffer between them.
  - Cancelling now stops the transfer within one chunk and the USB handle is released only after the running transfer has left.
- **USB sessions:** a second phone plugged in no longer replaces the phone that is being flashed.
  - Placeholder serials (`Device`, `0123456789ABCDEF`, all-same-character) no longer count as an identity when the phone reconnects.
  - An unplugged fastboot phone is now noticed even if Android misses the detach broadcast.
  - One slow reply no longer disconnects a healthy phone.
  - Failed probes close their USB handles.
  - The USB receiver is no longer exported, and a denied USB permission is not asked again until you replug or scan.
- **Mi-Assistant sideload:** success is reported only for `DONEDONE` or a clean close after every block was read. A USB drop or an early close is a failure. A recovery that stays silent for 15 minutes is treated as gone. Non-numeric messages are not answered with block 0.
- **Sparse images:** only the exact libsparse header sizes are accepted, and the RAW-chunk size check can no longer overflow.
- **Flash plans:**
  - `--slot=a|b|all` is now real (it used to be ignored, so `--slot=all` wrote one slot). It expands to `<partition>_a` / `_b`, is shown in the plan, and `--slot=other|current` or a slot that contradicts the name is a blocking issue.
  - A partition no longer takes a look-alike file (`vendor` never gets `vendor_boot.img`, `system` never `system_ext.img`), and a task reviewed with a file never falls back to a different one.
  - The preloader "try other names" retry (`preloader1`, `preloader_raw`) is removed.
  - A generated plan switches the active slot once, after every image has been written, instead of first.
  - Lines the parser cannot understand (`flash:raw`, `flashall`, chains with `&&` / `||` / `;`) and loops over dynamic lists are reported as blocking issues instead of silently disappearing from the plan.
  - Loose images that exist once per phone (`userdata`, `persist`, `efs`...) keep their plain name, and Xiaomi `_ab` names are handled like the base partition.
  - The product guard is checked again right before the first write, and replacement files cannot be changed while a flash or unpack is running.
- **Firmware extraction:**
  - Images copied straight out of a ZIP are checked (size, CRC-32, encryption), written under a hidden name and only then renamed. A damaged or interrupted copy never appears under its real name, and a failed run keeps the earlier good file.
  - A missing selection is an error, not a silent skip.
  - OTA payloads must carry a size and a SHA-256 for every partition, and a truncated manifest field fails instead of silently turning checks off.
  - Operation data must lie inside the payload and stay under 512 MiB, and decompression stops at the size the operation may produce.
  - A failure leaves no half set of images (publish happens only after all passed), and an earlier good image is never deleted by a failed run.
  - Sibling workers stop at once when one fails, and the hash pass can be cancelled.
  - Stale `.staging_*.tmp`, `.part` and `uni_selective_tmp` leftovers of a killed run are removed at the next start.
  - Free space is checked before unpacking, and 7z archives with an oversized dictionary fail with a clear message instead of an out-of-memory crash.
- **Confirmations:**
  - Flashing radio and identity partitions (`efs`, `modemst*`, `fsg`, `nvram`, `nvdata`, `devinfo`, `frp`, `misc`, `seccfg`...) and the `vbmeta` family now needs confirmation, in the Partition tab and in the terminal.
  - The terminal also confirms `flash:raw`, `oem edl`, and `adb` commands that delete or overwrite (`rm`, `dd`, `mkfs`, `pm clear`, `recovery --wipe`, `reboot edl`, `root`, `remount`...).
  - Cancelling a ROM flash, a partition flash or a sideload asks first, starting an ADB sideload asks first, and the ROM review dialog shows the device, slot, step count and a data-erase warning.
- **Privacy:** "Share log" no longer writes a second copy into the public Downloads folder. Serial numbers, IMEI-like numbers, MAC addresses and tokens are masked in shared and copied logs, and the copied log is marked sensitive on Android 13+. The log file is capped across sessions and logging can no longer throw into a USB thread. The USB device filter no longer matches every Xiaomi phone in MTP or charging mode.

## [2.4.0] - 2026-12-21

### Added

- **Universal Flasher, unpack status:** unpacking a ROM shows every partition image with its own state (queued, unpacking with its own progress bar, done), plus overall percentage, size and speed. (#4)
- **Universal Flasher, cancel:** a Cancel button stops ROM extraction at any time and removes the partly unpacked files. (#3)
- **Universal Flasher, clean up:** an "Extracted files" row shows how much app storage the unpacked ROM uses, with a Clean up button; removing a ROM can delete its extracted files too. (#3)
- **Partition tab, save or use only:** a checkbox decides whether extracted images are saved to Downloads/a folder or only kept temporarily in app storage for flashing. (#3)
- **Universal Flasher:** open 7z, TAR, TAR.GZ/TGZ, TAR.XZ/TXZ, TAR.BZ2/TBZ2, TAR.ZST/TZST, and single-stream GZIP, XZ, BZIP2 and Zstandard packages, including nested ROM archives.
- **Flash plans:** View Steps shows the exact order, target and phase. Destructive operations require review and confirmation. The extracted image list supports per-partition Skip, and unfamiliar attached images prompt for a target.
- **Scripts:** expanded Windows batch and shell loops, variable wrappers, vendor logical-partition names, and explicit create, delete and resize commands. Packages with their own slot and wipe handling can use the provided script or built-in wizard.
- **Device logs:** improved logcat, recovery and dumpsys capture. Root probing is opt-in and off by default.
- **CI & regression tests:** added an unsigned PR/push workflow running `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleDebug`, and static site checks, backed by offline regression suites for scripts, payload extraction, USB reconnects, HTTP range extraction, downloads, and SNTP validation.

### Changed

- **Target partition picker:** redesigned as a grid. The most-used partitions (boot, init_boot, vendor_boot, recovery, vbmeta, dtbo, super, vbmeta_system, modem) are large tiles on top with a short description, followed by all other partitions. Search shows matches in the same grid and any valid name can still be typed as a custom target.
- Removing a loaded ROM, a replacement image file or the selected sideload ZIP now asks for confirmation first. (#3)
- **Website & diagnostics:** updated the static site fallback/metadata handling (eliminating stale `2.3.0` offline strings) and added focus trapping with background `inert` state to the screenshot lightbox; trimmed repository diagnostics to a redacted app-filtered logcat excerpt.

### Fixed

- **Home device card, bootloader lock state:** Locked / Unlocked was decided from a single `getvar unlocked` reply and anything other than the exact word "yes" ("true", "1", an echoed value) showed as Locked. The state is now read from `unlocked`, `device-state` and `oem device-info`, reported only when they agree (a majority; otherwise it stays on "Checking…"), re-checked in the background, kept across the Bootloader/FastbootD switch, refreshed by the scan button and after typed lock/unlock commands. Lock state and Anti-RB are no longer shown in modes that cannot read them.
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

[Unreleased]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/compare/v2.5.0...HEAD
[2.5.0]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/compare/v2.4.0...v2.5.0
[2.4.0]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/compare/v2.3.0...v2.4.0
[2.3.0]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/compare/v2.2.0...v2.3.0
[2.2.0]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/compare/v2.1.0...v2.2.0
[2.1.0]: https://github.com/MaheshTechnicals/Mi-Tool-Plus/releases/tag/v2.1.0
