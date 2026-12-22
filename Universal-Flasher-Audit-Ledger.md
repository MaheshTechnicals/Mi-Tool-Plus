# Universal Flasher audit - ledger (2.4.0 baseline, 22 Dec 2026)

Findings come from five read-only reviews (transport, plan engine, extraction, ViewModel/services, UI). Each fix was checked by reading the code and, where it can run on a JVM, by a unit test. Nothing here was run against a real phone: USB write/read behaviour, Mi-Assistant and recovery paths still need a real-device pass.

Status: **Fixed** = changed and tested or checked on the emulator, **Partial** = the main failure is closed, the note says what is left, **Open** = not touched.
Totals: **92 fixed, 24 partial, 15 open** of 131.

## A (USB / fastboot / ADB transport)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| A1 | Failed bulk write re-sent inside a download | Fixed | FastbootWire, FastbootWireTest |
| A2 | Second USB phone replaces the active session | Fixed | UsbAttachPolicy, TransportAuditTest |
| A3 | Reconnect identity: placeholder serials | Partial | fastboot path: placeholder serials and a different phone are rejected before publishing; ADB path still checks after |
| A4 | Late reply taken as the next command's answer | Fixed | resync, FastbootWireTest |
| A5 | Aborted download / DATA size not validated / >4 GiB | Fixed | FastbootWireTest |
| A6 | Cancellation not cooperative; close() during transfer | Fixed | sliced reads, lock-aware close |
| A7 | Mi-Assistant sideload reports success on disconnect | Fixed | AdbProtocol |
| A8 | Unplugged fastboot phone never detected | Fixed | poller liveness check |
| A9 | One slow getvar disconnects a healthy phone | Fixed | refreshDeviceInfo retries |
| A10 | download and flash under separate locks | Partial | flash paths fixed; UsbHub/UsbDeviceManager helpers still take no lease |
| A11 | Failed probes leak USB handles | Fixed | FastbootUsbManager |
| A12 | Permission receiver exported | Fixed | RECEIVER_NOT_EXPORTED |
| A13 | Timeouts too short / no deadline | Fixed | overall deadline, INFO restart, 15 min erase timeout |
| A14 | ADB executeCommand success on timeout | Fixed | success only for a completed command |
| A15 | ADB key regenerated on any read error | Fixed | key kept on read errors, atomic write |
| A16 | ADB auth wait shorter than a human tap | Fixed | 45 s to tap Allow (first connect) |
| A17 | Permission dialog nags after Deny | Fixed | permissionDenied set |
| A18 | Sparse planner header sizes / overflow | Fixed | SparseChunkHelper |
| A19 | Raw resize span vs padded last slice (fix.md F08) | Open | needs hardware |
| A20 | DeviceLogCollector bundle not redacted | Fixed | log bundle lines are redacted; LogRedactorTest |
| A21 | Lock-state cache keyed by shared serial | Fixed | UsbHub |
| A22 | sideloadZipStream copies whole ZIP | Fixed | free-space check and cancel while buffering |
| A23 | Sideload success on bare CLSE | Open | needs hardware |
| A24 | ADB message size / checksum | Partial | payload cap 4 MiB; checksum verification open |
| A25 | USB state flows updated non-atomically | Open |  |

## B (flash plan engine)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| B1 | --slot= parsed but never applied | Fixed | normalizeFlashSlots, EngineAuditTest |
| B2 | Look-alike file fallback (vendor -> vendor_boot.img) | Fixed | extractedFileMatches |
| B3 | No whole-plan preflight before the first write | Partial | late resize of an unsuffixed partition is checked before the first write; other checks still run per step |
| B4 | Generated plan sets active slot first | Fixed | RomZipExtractor |
| B5 | Loose images always get _a/_b | Partial | phone-wide stems fixed; has-slot preflight for A-only phones open |
| B6 | Parser silently drops lines | Fixed | blocking issues |
| B7 | Dynamic loop lists silently shortened | Fixed | blocking issues |
| B8 | Preloader alternate-name retry | Fixed | removed |
| B9 | Xiaomi _ab names unknown to policy/stems | Fixed | CommandPolicy, normalizePartitionStem |
| B10 | Product guard only at plan rebuild | Fixed | re-checked at flash start |
| B11 | Slot B half applied in script mode | Fixed | script set_active follows the chosen slot; EngineAuditTest |
| B12 | Override changes during a flash | Fixed | overridesMayChange + mutex |
| B13 | Mi Flash lock/wipe intent checks | Open |  |
| B14 | Override with slot-suffixed target | Fixed | slot-named override replaces only its slot |
| B15 | Variable corner cases in the parser | Partial | unresolved slot variables blocked; OTH/CUR defaults remain |
| B16 | Mi Flash --slot=all / _ab layout | Partial | --slot=all handled by the parser; _ab with unknown layout remains |
| B17 | Staged resize copies never freed | Open |  |
| B18 | Logical detection by name, not is-logical | Open |  |
| B19 | fastboot -w emulation differs from AOSP | Partial | metadata/cache tolerated when absent; no partition-type probe |
| B20 | Pause/cancel semantics, shared task objects | Partial | stale cancel ignored, honest pause text, task state reset; log list copying remains |
| B21 | Confirmation key omits slot / AVB flags | Fixed | slot and verity flags are part of the confirmation |
| B22 | Misc parser notes | Open |  |

## C (extraction)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| C1 | Direct .img entries without CRC/size/encryption check | Fixed | DirectEntryIntegrityTest |
| C2 | Direct entries written to final name | Fixed | ZIP and SAF copies are staged and renamed |
| C3 | OTA partition size/hash optional, lenient decoder | Fixed | PayloadHardeningTest |
| C4 | Multi-extent decompression bomb | Fixed | PayloadHardeningTest |
| C5 | Operation offset/length not bounded | Fixed | PayloadHardeningTest |
| C6 | Siblings keep unpacking after a failure | Fixed |  |
| C7 | Stale staging / temp leftovers | Fixed |  |
| C8 | No free-space preflight | Partial | payload paths done; selective extraction to cacheDir double space open |
| C9 | Partial image set stays published | Fixed | all-or-nothing publish |
| C10 | Broad catch re-runs extraction via slower paths | Fixed | failed checks are not retried through slower paths |
| C11 | Missing selected entries skipped silently | Fixed | all selections must be produced |
| C12 | 7z dictionary OOM | Fixed | setMaxMemoryLimitKiB |
| C13 | MediaStore replace-before-write | Partial | SAF staged; MediaStore still replaces before writing |
| C14 | Deprecated public Downloads API | Open | needs hardware |
| C15 | Cancel in selective save leaves files | Fixed | cancel/failure reports images already saved |
| C16 | findZipEntry suffix match | Fixed | payload.bin matched by base name |
| C17 | EOCD window / entry limits | Fixed | full EOCD window, comment length checked |
| C18 | Large-input double copies | Open |  |
| C19 | Entry-name flattening | Partial | backslash paths accepted; same-name files in two folders still abort |
| C20 | Disk-fill limit 91% | Open |  |
| C21 | Manifest policy fields ignored | Partial | incremental minor_version refused; partial_update / SPL not shown |
| C22 | Hash pass not cancellable | Fixed |  |
| C23 | FileMapIndex case variants | Fixed | FileMapIndexTest |
| C24 | Failed run deletes earlier good image | Fixed | PayloadHardeningTest |
| C25 | Multi-extent ordering assumption | Fixed |  |
| C26 | Storage volume label heuristics | Open |  |

## D (ViewModel / services)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| D1 | Enter sideload mode without USB lease | Fixed |  |
| D2 | Back pops the screen and cancels a flash | Fixed | BackHandler (checked on the emulator) |
| D3 | Single flash / typed flash / format cannot be cancelled | Partial | typed commands and single flash can be cancelled; a userdata format cannot |
| D4 | Screen sends STOP to a service another tool owns | Fixed | serviceOwned |
| D5 | UPDATE without START leaves a stuck notification | Fixed | checked on the emulator |
| D6 | Service started before dialog / guard | Fixed |  |
| D7 | ROM loaders have no guard | Fixed |  |
| D8 | adb commands bypass CommandPolicy | Fixed | CommandPolicyTest |
| D9 | No exception handler in raw-lease coroutines | Fixed | vmHandler |
| D10 | Plan stays loaded after files are deleted | Fixed |  |
| D11 | Heavy file I/O on the main thread | Partial | deletes, file select and attach are off the main thread; some name lookups remain |
| D12 | startForeground unguarded | Fixed |  |
| D13 | Single flash falls back to slot a | Fixed |  |
| D14 | Wrong foreground service type | Fixed | connectedDevice, checked on the emulator |
| D15 | Long operations without foreground protection | Fixed | extraction / format covered |
| D16 | Sideload spool details | Fixed | never starts on a short spool, free-space check |
| D17 | Auto re-send after TIMEOUT | Fixed | no automatic re-send after TIMEOUT |
| D18 | UniLogger thread safety | Fixed |  |
| D19 | Log never trimmed / leaks | Fixed |  |
| D20 | StateFlow read-modify-write | Partial | single-line copies converted |
| D21 | Triple-handled cancel events | Fixed |  |
| D22 | Notification permission / quality | Fixed | banner when notifications are denied |
| D23 | Persistable URI grants leak | Fixed |  |
| D24 | USB receiver exported | Fixed |  |
| D25 | Storage permission scope | Open | release-policy decision |
| D26 | device_filter matches every Xiaomi device | Fixed |  |
| D27 | Mutations lack ViewModel guards | Fixed | overrides; others open |
| D28 | Extracting flag stuck if cancelled early | Fixed |  |
| D29 | No ViewModel/service tests | Partial | wire, engine, extraction tests added; ViewModel still untested |
| D30 | Wake-lock budgets | Open |  |

## E (UI)

| ID | Finding | Status | Notes |
| --- | --- | --- | --- |
| E1 | Back mid-flash tears down the ViewModel | Fixed |  |
| E2 | Critical list incomplete (efs, modemst, vbmeta...) | Fixed | CommandPolicyTest |
| E3 | Service/marker started before the confirm dialog | Fixed |  |
| E4 | Cancel without confirmation | Fixed |  |
| E5 | ROM confirmation understates risk | Fixed | device/slot/erase text, whole-word product match |
| E6 | Sideload starts without confirmation | Fixed |  |
| E7 | Terminal policy only knows fastboot | Fixed |  |
| E8 | Share/copy log privacy | Fixed | LogRedactorTest |
| E9 | Header does not scroll / banner not dismissible | Partial | banner can be dismissed; header still does not scroll |
| E10 | Fixed-height dialogs clip buttons | Partial | full height in short windows; fixed rows still do not scroll |
| E11 | All-files fallback can crash | Fixed |  |
| E12 | Progress card shows state by colour only | Fixed |  |
| E13 | Device card subtitle contradicts state | Fixed |  |
| E14 | Buttons enabled while busy | Fixed | partition flash and Tools actions disabled while busy |
| E15 | Terminal send while running | Fixed | no second command; progress and Cancel shown |
| E16 | Contrast in light theme | Open |  |
| E17 | Accessibility (targets, roles, live regions) | Partial | live region, radio roles in the picker, full-size help button; override chip icon remains |
| E18 | Console log auto-scroll / colouring | Fixed |  |
| E19 | collectAsState vs lifecycle-aware | Open |  |
| E20 | No string resources / EDL wording | Partial | EDL warning rewritten; strings still hard-coded |
| E21 | Picker tiles truncate names | Fixed | 2 lines |
| E22 | State lost on tab switch | Partial | selected tab and typed command survive; scroll does not |
| E23 | Fixed 44 dp button height | Fixed |  |
| E24 | File picker single tap loads a file | Partial | Back goes up a folder; a single tap still loads |
| E25 | Notification permission flow | Fixed |  |
| E26 | Extracted-image card shows only the first image | Fixed |  |
| E27 | Duplicate LazyColumn key crash | Fixed |  |
| E28 | Cosmetic quick wins | Partial | mirrored chevron; other polish open |

