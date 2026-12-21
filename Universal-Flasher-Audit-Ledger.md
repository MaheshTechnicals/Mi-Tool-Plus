# Universal Flasher audit - ledger (2.4.0 baseline, 22 Dec 2026)

Findings come from five read-only reviews (transport, plan engine, extraction, ViewModel/services, UI). Each fix was checked by reading the code and, where it can run on a JVM, by a unit test. Nothing here was run against a real phone: USB write/read behaviour, Mi-Assistant and recovery paths still need a real-device pass.

Status: **Fixed** = changed and tested or checked on the emulator, **Partial** = the main failure is closed, the note says what is left, **Open** = not touched.
Totals: **63 fixed, 19 partial, 49 open** of 131.

## A (USB / fastboot / ADB transport)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| A1 | Failed bulk write re-sent inside a download | Fixed | FastbootWire, FastbootWireTest |
| A2 | Second USB phone replaces the active session | Fixed | UsbAttachPolicy, TransportAuditTest |
| A3 | Reconnect identity: placeholder serials | Partial | serial sentinels fixed; checking identity BEFORE publishing the candidate is open |
| A4 | Late reply taken as the next command's answer | Fixed | resync, FastbootWireTest |
| A5 | Aborted download / DATA size not validated / >4 GiB | Fixed | FastbootWireTest |
| A6 | Cancellation not cooperative; close() during transfer | Fixed | sliced reads, lock-aware close |
| A7 | Mi-Assistant sideload reports success on disconnect | Fixed | AdbProtocol |
| A8 | Unplugged fastboot phone never detected | Fixed | poller liveness check |
| A9 | One slow getvar disconnects a healthy phone | Fixed | refreshDeviceInfo retries |
| A10 | download and flash under separate locks | Partial | flash paths fixed; UsbHub/UsbDeviceManager helpers still take no lease |
| A11 | Failed probes leak USB handles | Fixed | FastbootUsbManager |
| A12 | Permission receiver exported | Fixed | RECEIVER_NOT_EXPORTED |
| A13 | Timeouts too short / no deadline | Partial | overall deadline + INFO restart done; per-command timeouts (erase userdata) open |
| A14 | ADB executeCommand success on timeout | Open |  |
| A15 | ADB key regenerated on any read error | Open |  |
| A16 | ADB auth wait shorter than a human tap | Open |  |
| A17 | Permission dialog nags after Deny | Fixed | permissionDenied set |
| A18 | Sparse planner header sizes / overflow | Fixed | SparseChunkHelper |
| A19 | Raw resize span vs padded last slice (fix.md F08) | Open | needs hardware |
| A20 | DeviceLogCollector bundle not redacted | Partial | in-app share/copy redacted; the collector's own bundle is open |
| A21 | Lock-state cache keyed by shared serial | Fixed | UsbHub |
| A22 | sideloadZipStream copies whole ZIP | Open |  |
| A23 | Sideload success on bare CLSE | Open | needs hardware |
| A24 | ADB message size / checksum | Partial | payload cap 4 MiB; checksum verification open |
| A25 | USB state flows updated non-atomically | Open |  |

## B (flash plan engine)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| B1 | --slot= parsed but never applied | Fixed | normalizeFlashSlots, EngineAuditTest |
| B2 | Look-alike file fallback (vendor -> vendor_boot.img) | Fixed | extractedFileMatches |
| B3 | No whole-plan preflight before the first write | Open |  |
| B4 | Generated plan sets active slot first | Fixed | RomZipExtractor |
| B5 | Loose images always get _a/_b | Partial | phone-wide stems fixed; has-slot preflight for A-only phones open |
| B6 | Parser silently drops lines | Fixed | blocking issues |
| B7 | Dynamic loop lists silently shortened | Fixed | blocking issues |
| B8 | Preloader alternate-name retry | Fixed | removed |
| B9 | Xiaomi _ab names unknown to policy/stems | Fixed | CommandPolicy, normalizePartitionStem |
| B10 | Product guard only at plan rebuild | Fixed | re-checked at flash start |
| B11 | Slot B half applied in script mode | Open |  |
| B12 | Override changes during a flash | Fixed | overridesMayChange + mutex |
| B13 | Mi Flash lock/wipe intent checks | Open |  |
| B14 | Override with slot-suffixed target | Open |  |
| B15 | Variable corner cases in the parser | Open |  |
| B16 | Mi Flash --slot=all / _ab layout | Open |  |
| B17 | Staged resize copies never freed | Open |  |
| B18 | Logical detection by name, not is-logical | Open |  |
| B19 | fastboot -w emulation differs from AOSP | Open |  |
| B20 | Pause/cancel semantics, shared task objects | Open |  |
| B21 | Confirmation key omits slot / AVB flags | Open |  |
| B22 | Misc parser notes | Open |  |

## C (extraction)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| C1 | Direct .img entries without CRC/size/encryption check | Fixed | DirectEntryIntegrityTest |
| C2 | Direct entries written to final name | Partial | ZIP -> folder path fixed; SAF / MediaStore copies still replace before write |
| C3 | OTA partition size/hash optional, lenient decoder | Fixed | PayloadHardeningTest |
| C4 | Multi-extent decompression bomb | Fixed | PayloadHardeningTest |
| C5 | Operation offset/length not bounded | Fixed | PayloadHardeningTest |
| C6 | Siblings keep unpacking after a failure | Fixed |  |
| C7 | Stale staging / temp leftovers | Fixed |  |
| C8 | No free-space preflight | Partial | payload paths done; selective extraction to cacheDir double space open |
| C9 | Partial image set stays published | Fixed | all-or-nothing publish |
| C10 | Broad catch re-runs extraction via slower paths | Open |  |
| C11 | Missing selected entries skipped silently | Partial | ZIP channel path fixed; payload/stream paths open |
| C12 | 7z dictionary OOM | Fixed | setMaxMemoryLimitKiB |
| C13 | MediaStore replace-before-write | Open |  |
| C14 | Deprecated public Downloads API | Open | needs hardware |
| C15 | Cancel in selective save leaves files | Open |  |
| C16 | findZipEntry suffix match | Open |  |
| C17 | EOCD window / entry limits | Open |  |
| C18 | Large-input double copies | Open |  |
| C19 | Entry-name flattening | Open |  |
| C20 | Disk-fill limit 91% | Open |  |
| C21 | Manifest policy fields ignored | Open |  |
| C22 | Hash pass not cancellable | Fixed |  |
| C23 | FileMapIndex case variants | Open |  |
| C24 | Failed run deletes earlier good image | Fixed | PayloadHardeningTest |
| C25 | Multi-extent ordering assumption | Open | speculative |
| C26 | Storage volume label heuristics | Open |  |

## D (ViewModel / services)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| D1 | Enter sideload mode without USB lease | Fixed |  |
| D2 | Back pops the screen and cancels a flash | Fixed | BackHandler (checked on the emulator) |
| D3 | Single flash / typed flash / format cannot be cancelled | Partial | single flash done; typed flash and format open |
| D4 | Screen sends STOP to a service another tool owns | Fixed | serviceOwned |
| D5 | UPDATE without START leaves a stuck notification | Fixed | checked on the emulator |
| D6 | Service started before dialog / guard | Fixed |  |
| D7 | ROM loaders have no guard | Fixed |  |
| D8 | adb commands bypass CommandPolicy | Fixed | CommandPolicyTest |
| D9 | No exception handler in raw-lease coroutines | Fixed | vmHandler |
| D10 | Plan stays loaded after files are deleted | Fixed |  |
| D11 | Heavy file I/O on the main thread | Partial | deletes moved; ROM/file-name lookups still on main |
| D12 | startForeground unguarded | Fixed |  |
| D13 | Single flash falls back to slot a | Fixed |  |
| D14 | Wrong foreground service type | Fixed | connectedDevice, checked on the emulator |
| D15 | Long operations without foreground protection | Fixed | extraction / format covered |
| D16 | Sideload spool details | Open |  |
| D17 | Auto re-send after TIMEOUT | Partial | link re-syncs now; the retry itself remains |
| D18 | UniLogger thread safety | Fixed |  |
| D19 | Log never trimmed / leaks | Fixed |  |
| D20 | StateFlow read-modify-write | Partial | single-line copies converted |
| D21 | Triple-handled cancel events | Fixed |  |
| D22 | Notification permission / quality | Partial | asked once on first operation; no banner when denied |
| D23 | Persistable URI grants leak | Fixed |  |
| D24 | USB receiver exported | Fixed |  |
| D25 | Storage permission scope | Open | release-policy decision |
| D26 | device_filter matches every Xiaomi device | Fixed |  |
| D27 | Mutations lack ViewModel guards | Fixed | overrides; others open |
| D28 | Extracting flag stuck if cancelled early | Open | speculative |
| D29 | No ViewModel/service tests | Partial | wire, engine, extraction tests added; ViewModel still untested |
| D30 | Wake-lock budgets | Open |  |

## E (UI)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| E1 | Back mid-flash tears down the ViewModel | Fixed |  |
| E2 | Critical list incomplete (efs, modemst, vbmeta...) | Fixed | CommandPolicyTest |
| E3 | Service/marker started before the confirm dialog | Fixed |  |
| E4 | Cancel without confirmation | Fixed |  |
| E5 | ROM confirmation understates risk | Partial | device/slot/erase text added; token-based product match open |
| E6 | Sideload starts without confirmation | Fixed |  |
| E7 | Terminal policy only knows fastboot | Fixed |  |
| E8 | Share/copy log privacy | Fixed | LogRedactorTest |
| E9 | Header does not scroll / banner not dismissible | Open |  |
| E10 | Fixed-height dialogs clip buttons | Open |  |
| E11 | All-files fallback can crash | Fixed |  |
| E12 | Progress card shows state by colour only | Fixed |  |
| E13 | Device card subtitle contradicts state | Open |  |
| E14 | Buttons enabled while busy | Partial | sideload switch only |
| E15 | Terminal send while running | Open |  |
| E16 | Contrast in light theme | Open |  |
| E17 | Accessibility (targets, roles, live regions) | Open |  |
| E18 | Console log auto-scroll / colouring | Open |  |
| E19 | collectAsState vs lifecycle-aware | Open |  |
| E20 | No string resources / EDL wording | Open |  |
| E21 | Picker tiles truncate names | Fixed | 2 lines |
| E22 | State lost on tab switch | Open |  |
| E23 | Fixed 44 dp button height | Open |  |
| E24 | File picker single tap loads a file | Open |  |
| E25 | Notification permission flow | Partial | asked once; no denied banner |
| E26 | Extracted-image card shows only the first image | Open |  |
| E27 | Duplicate LazyColumn key crash | Fixed |  |
| E28 | Cosmetic quick wins | Partial | RTL icon, IME padding and others open |

