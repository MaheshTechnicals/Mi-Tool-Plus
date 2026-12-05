<p align="center">
  <img src="logo/Readme%20Banner.png" alt="Mi Tool Plus" width="220" />
</p>

# Mi Tool Plus

Modern, native Material 3 Android utility suite (`com.maheshtechnicals.mitoolplus`) combining USB OTG Fastboot / Mi-Assistant tools with precision HyperOS Community Bootloader Application automation.

## Modules Included

| Module | Screen | Key Capabilities |
| :--- | :--- | :--- |
| `miunlock` | **Mi Unlock** | 3-step visual wizard, Xiaomi Account WebView login & Data Center region selector, native USB OTG Fastboot token reader |
| `miflash` | **Mi Flash** | Android Storage Access Framework `.tgz` picker, Clean All / Save Data / Clean & Lock cards, per-partition progress |
| `miasst` | **Mi Assistant** | Sideload official Xiaomi Recovery `.zip` ROMs over USB OTG without unlocking the bootloader |
| `miapply` | **Mi Apply** | Live Beijing Time (UTC+8) `.ms` clock, UDP SNTP sync, TCP+HTTPS latency probe, regional/custom trigger planner, pre-warmed multi-shot burst engine, 2-min practice dry run, execution log, and run history |
| `fcetool` | **Firmware Extractor** | Native Kotlin HTTP Range-request ZIP directory parser & selective image extractor (`boot.img`, `init_boot.img`, `vbmeta.img`) |

## Build & Toolchain

- **Package / Application ID**: `com.maheshtechnicals.mitoolplus`
- **Compile SDK**: Android 17 (`37.2`)
- **Target SDK**: `37` | **Min SDK**: `26`
- **Android Gradle Plugin**: `9.5.3` | **Gradle**: `9.9.3` | **JDK**: `17`

## License

Apache-2.0
