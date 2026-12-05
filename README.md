<p align="center">
  <img src="logo/Readme%20Banner.png" alt="Mi Tool Plus" width="220" />
</p>

# Mi Tool Plus

Modern, native Material 3 Android utility suite (`com.maheshtechnicals.mitoolplus`) combining Xiaomi Fastboot / Unlock / Mi-Assistant / Mi Apply tools with a full Universal Android Fastboot, FastbootD, Payload Extractor & ADB Sideload workspace.

## Modules Included

| Module | Screen | Key Capabilities |
| :--- | :--- | :--- |
| `miunlock` | **Mi Unlock** | 3-step visual wizard, Xiaomi Account WebView login & Data Center region selector, native USB OTG Fastboot token reader |
| `miflash` | **Mi Flash** | `.tgz` / `.tar` / `.zip` / folder / `.img` flasher, Clean All / Save Data / Clean & Lock cards, ARB & codename safety checks |
| `universal` | **Universal Flasher** | Guided A/B Fastboot & FastbootD ROM wizard, single-partition `.img` flasher, on-device `payload.bin` & ZIP extractor, universal ADB Sideload, custom Fastboot/ADB runner & diagnostic log grabber |
| `miasst` | **Mi Assistant** | Sideload official Xiaomi Recovery `.zip` ROMs over USB OTG without unlocking the bootloader |
| `miapply` | **Mi Apply** | Live Beijing Time (UTC+8) `.ms` clock, UDP SNTP sync, TCP+HTTPS latency probe, regional/custom trigger planner, pre-warmed multi-shot burst engine, execution log, and run history |
| `fcetool` | **Firmware Extractor** | Native Kotlin HTTP Range-request ZIP directory parser & selective image extractor (`boot.img`, `init_boot.img`, `vbmeta.img`) |

## Build & Toolchain

- **Package / Application ID**: `com.maheshtechnicals.mitoolplus`
- **Version**: `2.1.0` (`versionCode 3`)
- **Compile SDK**: Android 17 (`37.2`)
- **Target SDK**: `37` | **Min SDK**: `26`
- **Android Gradle Plugin**: `9.5.3` | **Gradle**: `9.9.3` | **JDK**: `17`

## Credits & License

Apache-2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).

Universal Fastboot, FastbootD, `payload.bin` extraction, ADB Sideload & flash-script orchestration incorporate components from [Leaf Flasher](https://github.com/devvsid/LeafFlasher) (`Portions Copyright 2026 sid_imp`, Apache-2.0).
