<p align="center">
  <img src="logo/Readme%20Banner.png" alt="Mi Tool Plus - Android device toolkit for Xiaomi, Redmi and POCO phones" width="100%" />
</p>

<h1 align="center">Mi Tool Plus</h1>

<p align="center">
  <b>Unlock, flash and repair Xiaomi, Redmi and POCO phones - straight from another Android phone. No PC needed.</b><br/>
  Mi Unlock · Mi Flash · Mi Assistant · Mi Apply · Firmware Extractor · Universal Fastboot / FastbootD / ADB Flasher
</p>

<p align="center">
  <a href="https://github.com/MaheshTechnicals/Mi-Tool/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/MaheshTechnicals/Mi-Tool?style=for-the-badge&color=FF6A00&label=release" /></a>
  <a href="https://github.com/MaheshTechnicals/Mi-Tool/releases"><img alt="Downloads" src="https://img.shields.io/github/downloads/MaheshTechnicals/Mi-Tool/total?style=for-the-badge&color=22C55E" /></a>
  <a href="LICENSE"><img alt="License: Apache 2.0" src="https://img.shields.io/badge/license-Apache--2.0-blue?style=for-the-badge" /></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white" />
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" />
</p>

<p align="center">
  <a href="https://github.com/MaheshTechnicals/Mi-Tool/stargazers"><img alt="Stars" src="https://img.shields.io/github/stars/MaheshTechnicals/Mi-Tool?style=flat-square" /></a>
  <a href="https://github.com/MaheshTechnicals/Mi-Tool/issues"><img alt="Issues" src="https://img.shields.io/github/issues/MaheshTechnicals/Mi-Tool?style=flat-square" /></a>
  <a href="https://github.com/MaheshTechnicals/Mi-Tool/pulls"><img alt="PRs welcome" src="https://img.shields.io/badge/PRs-welcome-brightgreen?style=flat-square" /></a>
</p>

<p align="center">
  <a href="#-download">Download</a> ·
  <a href="#-screenshots">Screenshots</a> ·
  <a href="#-features">Features</a> ·
  <a href="#-how-to-use">How to use</a> ·
  <a href="#-build-from-source">Build</a> ·
  <a href="#-faq">FAQ</a> ·
  <a href="CONTRIBUTING.md">Contribute</a>
</p>

---

## What is Mi Tool Plus?

**Mi Tool Plus** is a free and open-source Android app that turns your phone into a complete service tool. Plug a second phone into it with a USB OTG cable and you can unlock the bootloader, flash a full ROM, sideload a recovery update, extract firmware images and run Fastboot or ADB commands. Everything runs on the phone itself, so you do not need a computer, drivers, or a terminal.

It is built for Xiaomi, Redmi and POCO devices, and it also includes a **Universal Flasher** that works with most other Android phones that support Fastboot.

> [!WARNING]
> Flashing and unlocking can erase data or, if done wrongly, damage a device. Back up first, use the right ROM for your exact model, and read the [disclaimer](#-disclaimer). You are responsible for what you flash.

## 📥 Download

Get the latest signed APK from the **[Releases page](https://github.com/MaheshTechnicals/Mi-Tool/releases/latest)**. Pick the file that matches your phone:

| File | Use it if you have |
| :--- | :--- |
| `MiToolPlus-vX.Y.Z-arm64-v8a.apk` | Almost every modern phone (**recommended**) |
| `MiToolPlus-vX.Y.Z-armeabi-v7a.apk` | An older 32-bit ARM phone |
| `MiToolPlus-vX.Y.Z-x86_64.apk` | An x86_64 emulator or Chromebook |
| `MiToolPlus-vX.Y.Z-x86.apk` | An old 32-bit x86 emulator |
| `MiToolPlus-vX.Y.Z-universal.apk` | Not sure? This one works everywhere (bigger file) |

Every release also contains `SHA256SUMS.txt` so you can check your download:

```bash
sha256sum -c SHA256SUMS.txt --ignore-missing
```

**Requirements**

- Android 8.0 (API 26) or newer on the phone that runs the app (the "host").
- A phone or tablet with **USB host (OTG) support**.
- A USB-C / OTG cable between the host phone and the target phone.
- Internet access for Xiaomi account login, unlock verification and remote extraction.

## 📸 Screenshots

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/home.png" width="220" alt="Home dashboard" /><br/><sub><b>Home</b></sub></td>
    <td align="center"><img src="docs/screenshots/mi-unlock.png" width="220" alt="Mi Unlock" /><br/><sub><b>Mi Unlock</b></sub></td>
    <td align="center"><img src="docs/screenshots/mi-flash.png" width="220" alt="Mi Flash" /><br/><sub><b>Mi Flash</b></sub></td>
    <td align="center"><img src="docs/screenshots/mi-assistant.png" width="220" alt="Mi Assistant" /><br/><sub><b>Mi Assistant</b></sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/mi-apply.png" width="220" alt="Mi Apply" /><br/><sub><b>Mi Apply</b></sub></td>
    <td align="center"><img src="docs/screenshots/mi-apply-settings.png" width="220" alt="Mi Apply timing settings" /><br/><sub><b>Apply settings</b></sub></td>
    <td align="center"><img src="docs/screenshots/firmware-extractor.png" width="220" alt="Remote Firmware Extractor" /><br/><sub><b>Firmware Extractor</b></sub></td>
    <td align="center"><img src="docs/screenshots/universal-flasher.png" width="220" alt="Universal Flasher" /><br/><sub><b>Universal Flasher</b></sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/partition-tools.png" width="220" alt="Partition tools" /><br/><sub><b>Partition tools</b></sub></td>
    <td align="center"><img src="docs/screenshots/adb-sideload.png" width="220" alt="ADB sideload" /><br/><sub><b>ADB Sideload</b></sub></td>
    <td align="center"><img src="docs/screenshots/device-tools.png" width="220" alt="Device tools" /><br/><sub><b>Device Tools</b></sub></td>
    <td align="center"><img src="docs/screenshots/settings.png" width="220" alt="Settings" /><br/><sub><b>Settings</b></sub></td>
  </tr>
</table>

<sub>Account IDs and tokens in the screenshots are blurred.</sub>

## ✨ Features

### 🔓 Mi Unlock - unlock the bootloader

- Sign in with your Xiaomi account inside the app. The login is saved safely on your phone, so you do not have to sign in again for every step.
- The **Unlock** tab shows your account name. The account ID stays hidden until you tap the eye, and you can copy it.
- See your **unlock permission** (approved, blocked, not applied yet, account too new) and, when Xiaomi asks you to wait, a **countdown** to the date you can unlock.
- Pick the Xiaomi server region (**Automatic**, Global, India, Europe, Russia or China). Automatic detects the right one for your account.
- Read the unlock token from the target phone over USB while it is in **Fastboot** mode.
- Ask Xiaomi's server for permission. If you must wait, the app keeps the countdown for you.
- Unlock the bootloader in a clear three-step flow: **Sign in → Connect in Fastboot → Verify & Unlock**.
- A confirmation dialog warns you that unlocking erases all data.

### ⚡ Mi Flash - flash a Fastboot ROM

- Works with the formats Xiaomi ships: **`.tgz`, `.tar.gz`, `.tar`, `.zip`, an extracted ROM folder, or a single `.img`**.
- Reads the ROM's own flash scripts, so the right partitions are flashed in the right order.
- Three flash modes:
  - **Clean All** - erase user data, keep the bootloader unlocked.
  - **Save User Data** - update the system without wiping storage.
  - **Clean All & Lock** - erase data and lock the bootloader again (only for the matching region ROM).
- **Safety checks before flashing:** the ROM must match the phone's codename, and the app blocks an update that would trigger **anti-rollback** (older firmware on a newer device).
- Handles large files with sparse-image splitting and streams archives to storage instead of loading them in memory, so it does not run out of RAM.
- Live progress, step list, pause, resume and cancel. A notification keeps the flash alive when the screen is off.

### 🛠 Mi Assistant - sideload official ROMs on a locked phone

- Talks to the phone's **Mi-Recovery** ("Connect with MiAssistant") mode. **No bootloader unlock needed.**
- Reads device info (model, version, region, serial).
- **Check Allowed Official ROMs** asks Xiaomi which Recovery ROMs your phone may install.
- Two sideload modes:
  - **Official Xiaomi (verified)** - checks your ZIP's MD5 and SHA-1 with Xiaomi's server, then sideloads it.
  - **Standard ADB Sideload** - for custom recoveries such as TWRP, OrangeFox or LineageOS Recovery.
- Validates the ZIP before sending it and shows clear progress and logs.

### 🕛 Mi Apply - HyperOS bootloader permission timer

- Shows a live **Beijing time (UTC+8)** clock with milliseconds, synced over NTP (Google, Android or Cloudflare).
- Counts down to Xiaomi's midnight quota reset.
- **Latency measurement** so the request leaves slightly early to arrive exactly on time.
- **Timing profiles** (Auto, Europe, Asia, USA/Africa, Custom), adjustable **burst size and interval**, and an option to keep the screen on while armed.
- **Arm Midnight Burst** to send the requests automatically, or **Apply Now** to try right away. An armed burst keeps running with the screen off; its notification has **Cancel**.
- Check your account status (ready, approved, blocked, too new).
- Execution log and **run history** you can review later.
- Your Community token is filled in automatically after you sign in. If Xiaomi does not issue one for your account (this can happen with some China-region accounts), you can paste it yourself.

### ☁️ Remote Firmware Extractor

- Paste a link to a ROM `.zip` or `payload.bin` and download **only the images you need** (for example `boot`, `init_boot` or `vbmeta`) instead of the whole ROM.
- Supports normal and **ZIP64** (over 4 GB) archives and OTA `payload.bin` compression types (replace, zstd, xz, bzip2, zero).
- Verifies the extracted data with **SHA-256**.

### 🧰 Universal Flasher - any Android with Fastboot

- **Flasher** - guided A/B and FastbootD ROM flashing. Open ZIP, 7z, TAR and compressed TAR packages, standalone compressed images or payloads, and unpacked ROM folders. View the ordered plan, review destructive steps, skip individual images, or choose a target for a custom image.
- **ROM scripts** - use included batch or shell scripts with supported loops and explicit logical partition operations. Creation, deletion and resizing require confirmation and run only for the commands shown in the plan.
- **Partition** - flash one partition, extract `.img` files from a ROM ZIP or `payload.bin`, and optionally disable AVB verification.
- **Sideload** - universal ADB sideload for recovery ZIPs.
- **Tools** - custom Fastboot / ADB command runner, reboot into System, Bootloader, FastbootD, Recovery or EDL, switch the active A/B slot, erase / format user data, and export diagnostic logs. Extra ADB diagnostics can request root access when you turn on the opt-in switch.

### ⬇️ Download Hub

- **Fastboot and Recovery ROMs** for Xiaomi, Redmi and POCO, with search by name or codename; send a finished ROM straight to Mi Flash or Mi Assistant.
- **Custom recoveries** (TWRP, OrangeFox, PitchBlack), **root managers** (Magisk, KernelSU, APatch and more) and **Magisk / KernelSU modules**.
- Fast multi-connection downloads with pause, resume and checksum checks.

### 🎨 App experience

- Modern **Material 3** design with **dark, light and system** themes.
- Responsive layout: bottom navigation on phones and a side rail on tablets.
- Friendly dialogs and messages, plus a clear exit warning when a USB job is running.
- **Private by design:** no ads and no analytics libraries. Account tokens are encrypted on the device with the Android Keystore. Network access is used for Xiaomi services, time servers (Mi Apply), the Download Hub catalogs and downloads, GitHub for app updates, and the links you give it.

## 🚀 How to use

**Unlock a bootloader**

1. Open **Unlock** and sign in with your Xiaomi account.
2. On the target phone, bind the same account in *Settings → Developer options → Mi Unlock status*.
3. Power off the target phone, hold **Volume Down + Power** to enter Fastboot, and connect it with a USB OTG cable.
4. Tap **Detect Fastboot Device**, then **Verify Server & Unlock Bootloader**.

**Flash a ROM**

1. Download the official **Fastboot ROM** for your exact model.
2. Open **Flash**, tap **Pick File** or **Pick Folder**, and choose a flash mode.
3. Connect the phone in Fastboot mode and tap **Start Flashing ROM**. Keep the cable connected until it finishes.

**Sideload a Recovery ROM on a locked phone**

1. Open **Mi Assistant**.
2. On the target phone, hold **Volume Up + Power**, open Mi Recovery and choose **Connect with MiAssistant**.
3. Connect the USB cable, tap **Read Info**, pick the official Recovery `.zip` and tap **Verify & Flash Recovery ROM**.

## 🧱 Build from source

You need **JDK 17** and the **Android SDK** (compile SDK 37). The Gradle wrapper is included.

```bash
git clone https://github.com/MaheshTechnicals/Mi-Tool.git
cd Mi-Tool

# Debug build (installs next to the release app)
./gradlew :app:assembleDebug

# Unit tests
./gradlew :app:testDebugUnitTest
```

The debug APK is created in `app/build/outputs/apk/debug/`.

**Release builds** produce one APK per architecture plus a universal APK. To sign them, set these environment variables first:

```bash
export ANDROID_KEYSTORE_PATH=/path/to/release.keystore
export ANDROID_KEYSTORE_PASSWORD=...
export ANDROID_KEY_PASSWORD=...
export ANDROID_ALIAS=...
./gradlew :app:assembleRelease
```

Publishing a GitHub release from CI is explained in [CONTRIBUTING.md](CONTRIBUTING.md#releasing).

| Item | Value |
| :--- | :--- |
| Application ID | `com.maheshtechnicals.mitoolplus` |
| Min / Target SDK | 26 / 37 |
| Language / UI | Kotlin / Jetpack Compose (Material 3) |
| Build | Android Gradle Plugin 9.5.3, Gradle 9.9.4, Kotlin 2.5.0, JDK 17 |

## 🗂 Project structure

```
app/src/main/java/com/maheshtechnicals/mitoolplus/
├── core/        Xiaomi clients (unlock, community, assistant), ROM parsers, NTP timing
├── usb/         USB host manager and the USB lock used by every tool
├── universal/   Fastboot / FastbootD / ADB engine, flash scripts, payload.bin extractor
├── viewmodel/   App state and tool workflows
├── data/        Models and encrypted settings storage
└── ui/          Compose screens, theme and shared components
```

## ❓ FAQ

**Do I need a computer?** No. You need a second Android phone (the host) with USB OTG and a cable.

**Will this work on non-Xiaomi phones?** Mi Unlock, Mi Assistant and Mi Apply are Xiaomi-specific. The **Universal Flasher** works with other Android phones that support Fastboot or ADB sideload.

**Why does Mi Unlock make me wait?** Xiaomi enforces a waiting period on new unlock requests. The Unlock tab shows a countdown based on the hours Xiaomi returns.

**The Mi Apply token did not appear after signing in.** Open Mi Apply and tap **Link Token**. If your account region does not get a Community token, paste `new_bbs_serviceToken` manually.

**My phone is not detected.** Use a good data cable, enable OTG, accept the USB permission prompt, and make sure the target phone is in the right mode (Fastboot or Mi-Assistant).

**Is it safe to flash with this app?** It adds safety checks (codename and anti-rollback) but cannot protect against every wrong choice. Always use the official ROM for your exact device.

**Is my Xiaomi account safe?** Your login stays on your device and is encrypted with the Android Keystore. The app sends it only to Xiaomi's own servers. You can inspect the code, and you can sign out at any time in Settings.

## 🤝 Contributing

Contributions are welcome - bug reports, ideas, translations and pull requests. Please read [CONTRIBUTING.md](CONTRIBUTING.md) and the [Code of Conduct](CODE_OF_CONDUCT.md) first. Found a security problem? See [SECURITY.md](SECURITY.md).

If Mi Tool Plus helps you, please **⭐ star the repository** - it helps other people find it.

## 📝 Changelog

See [CHANGELOG.md](CHANGELOG.md) and the [Releases page](https://github.com/MaheshTechnicals/Mi-Tool/releases).

## ⚠️ Disclaimer

Mi Tool Plus is provided **as is**, without any warranty. Unlocking a bootloader, flashing firmware and changing partitions can void your warranty, erase all data, or permanently damage a device. You use this software at your own risk. The authors are not responsible for any loss or damage.

This is an independent community project. It is **not affiliated with, endorsed by, or sponsored by Xiaomi Inc.** Xiaomi, MIUI, HyperOS, Redmi and POCO are trademarks of their respective owners. Use it only on devices you own or have permission to service.

## 📄 License and credits

Released under the **Apache License 2.0** - see [LICENSE](LICENSE) and [NOTICE](NOTICE).

The universal Fastboot, FastbootD, `payload.bin` and ADB sideload engine includes components from [Leaf Flasher](https://github.com/devvsid/LeafFlasher) (Apache-2.0, portions copyright 2026 sid_imp). See [NOTICE](NOTICE) for every third-party attribution.

<p align="center"><sub>Made with ❤️ by <a href="https://github.com/MaheshTechnicals">Mahesh Technicals</a></sub></p>
