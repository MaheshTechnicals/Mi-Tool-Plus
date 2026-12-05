# MiTool Android (Native Material 3 UI)

Modern, full-GUI Android Studio project (Kotlin + Jetpack Compose + Material 3) converting all 5 CLI modules of [MiForge/MiTool](https://github.com/MiForge/MiTool) into a zero-terminal Android app.

## Modules Included

| MiForge/MiTool CLI Module | Android GUI Screen | Key Capabilities |
| :--- | :--- | :--- |
| `miunlock` | **Mi Unlock** | 3-step visual wizard, Mi Account session & Data Center region selector, native USB OTG Fastboot token reader |
| `miflash` | **Mi Flash** | Android Storage Access Framework `.tgz` picker, Clean All / Save Data / Clean & Lock cards, per-partition visual progress |
| `miasst` | **Mi Assistant** | Sideload official Xiaomi Recovery `.zip` ROMs without unlocking the bootloader |
| `miapply` | **Mi Apply** | Live Beijing Time (UTC+8) countdown clock to 00:00 CST quota reset, latency offset slider, auto-submit toggle |
| `fcetool` | **Firmware Extractor** | Native Kotlin HTTP Range-request ZIP directory parser & selective file extractor (`boot.img`, `init_boot.img`, `vbmeta.img`) |

## Build & Run in Android Studio

1. Extract `MiTool-Android-App.zip`.
2. Open the extracted `MiToolAndroid` folder in **Android Studio (Ladybug / Meerkat or newer)** with JDK 17.
3. Let Gradle sync download AndroidX & Compose dependencies.
4. Connect your Android host phone and click **Run** (or build APK via **Build → Build Bundle(s) / APK(s) → Build APK(s)**).
5. Use a **USB-C to USB-C** or **USB OTG** cable to connect a target Xiaomi/Redmi/POCO device in Fastboot or Mi-Assistant mode.

## License

Apache-2.0 (aligned with MiForge/MiTool).
# Mi-Tool
