package com.maheshtechnicals.mitoolplus.data.model

import com.maheshtechnicals.mitoolplus.universal.fastboot.ReconnectIdentityMatcher

enum class ConnectionMode(val label: String) {
    DISCONNECTED("Not Connected"),
    FASTBOOT("Fastboot Mode"),
    MI_ASSISTANT("Mi-Assistant Mode"),
    PERMISSION_REQUIRED("USB Permission Needed")
}

data class ConnectedDevice(
    val mode: ConnectionMode = ConnectionMode.DISCONNECTED,
    val usbDeviceName: String = "",
    val vendorId: Int = 0,
    val productId: Int = 0,
    val codename: String = "—",
    val serialNumber: String = "—",
    val bootloaderUnlocked: Boolean? = null,
    val antiRollbackVersion: String = "—",
    val boardVersion: String = "",
    val socId: String = "",
    val tokenAvailable: Boolean = false,
    val rawToken: String = "",
    val isUserspace: Boolean = false,
    val slotCount: Int = 0,
    val currentSlot: String = "",
    val maxDownloadSize: Long = 0L
) {
    /** Codename as Xiaomi's unlock server expects it, or null when the bootloader has not reported one. */
    val unlockProduct: String?
        get() = codename.trim().takeIf {
            // "Unknown" and "Fastboot Device" are the placeholders for a missing answer; codenames have no spaces.
            it.isNotEmpty() && it != "—" && !it.equals("unknown", ignoreCase = true) && it.none(Char::isWhitespace)
        }

    /** Why Mi Unlock cannot run against this device, or null when it can. */
    fun unlockBlocker(): String? = when {
        mode != ConnectionMode.FASTBOOT -> "Connect your Xiaomi phone in Fastboot mode via USB OTG cable first."
        isUserspace -> "The phone is in FastbootD. Reboot to Bootloader (not FastbootD) and try again."
        unlockProduct == null -> "Could not read the device codename from Fastboot. Replug the phone and tap Re-Scan."
        else -> null
    }
}

/** Tells when a phone has just appeared in Fastboot, and whether it is the one that was there before. */
class FastbootConnectionTracker {
    private var connected = false
    private var lastSerial = ""

    /** Null while nothing new has connected. A placeholder serial is never "the same phone". */
    fun onDevice(device: ConnectedDevice): Boolean? {
        if (device.mode != ConnectionMode.FASTBOOT) {
            connected = false
            return null
        }
        val serial = device.serialNumber
        if (connected && serial == lastSerial) return null
        val samePhone = serial == lastSerial && !ReconnectIdentityMatcher.isPlaceholderSerial(serial)
        connected = true
        lastSerial = serial
        return samePhone
    }
}

enum class DataCenterRegion(val displayName: String, val code: String, val host: String) {
    AUTO("Automatic", "auto", "unlock.update.intl.miui.com"),
    GLOBAL("Global (Singapore)", "global", "unlock.update.intl.miui.com"),
    INDIA("India", "india", "in-unlock.update.intl.miui.com"),
    EUROPE("Europe", "europe", "eu-unlock.update.intl.miui.com"),
    RUSSIA("Russia", "russia", "ru-unlock.update.intl.miui.com"),
    CHINA("China", "china", "unlock.update.miui.com");

    val unlockBaseUrl: String get() = "https://$host"

    companion object {
        fun fromCountryCode(countryCode: String?): DataCenterRegion? {
            return when (countryCode?.trim()?.uppercase()) {
                null, "" -> null
                "CN" -> CHINA
                "IN" -> INDIA
                "RU" -> RUSSIA
                "AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR", "DE",
                "EL", "GR", "HU", "IS", "IE", "IT", "LV", "LI", "LT", "LU", "MT",
                "NL", "NO", "PL", "PT", "RO", "SK", "SI", "ES", "SE", "UK", "GB" -> EUROPE
                else -> GLOBAL
            }
        }

        fun fromZoneName(zoneName: String?): DataCenterRegion? {
            return when (zoneName?.trim()?.lowercase()) {
                "china" -> CHINA
                "india" -> INDIA
                "russia" -> RUSSIA
                "europe" -> EUROPE
                "singapore", "global" -> GLOBAL
                else -> null
            }
        }
    }
}

/** Stands in for the account ID when a sign-in did not reveal it. */
const val UNKNOWN_USER_ID = "Xiaomi Account"

data class MiAccountSession(
    val isSignedIn: Boolean = false,
    val userId: String = "",
    /** The Mi Account's own name, when Xiaomi gave it to us. */
    val nickname: String = "",
    val region: DataCenterRegion = DataCenterRegion.AUTO,
    val detectedRegion: DataCenterRegion? = null,
    val verificationMethod: String = "Xiaomi WebView SSO",
    val communityToken: String = "",
    val passToken: String = "",
    val passportDeviceId: String = "",
    val unlockServiceToken: String = "",
    val unlockSsecurity: String = "",
    val unlockCookiesJson: String = "",
    val deviceId: String = ""
) {
    /** What the screens show for the account: its name, never the numeric ID. */
    val displayName: String get() = nickname.ifBlank { "Xiaomi User" }

    private val knownUserId: String? get() = userId.takeIf { it.isNotBlank() && it != UNKNOWN_USER_ID }

    /** True when this session belongs to a known account and [newUserId] is not it. */
    fun isDifferentAccount(newUserId: String?): Boolean = knownUserId != null && knownUserId != newUserId

    /**
     * Session after a WebView sign-in. What the sign-in did not issue is kept only for the same account, and the
     * unlock ticket secrets are always dropped so a fresh ticket is requested. A community token that was pasted
     * while signed out belongs to no known account and survives.
     */
    fun afterSignIn(
        userId: String?,
        passToken: String?,
        communityToken: String?,
        passportDeviceId: String?,
        unlockServiceToken: String?,
        deviceId: String
    ): MiAccountSession {
        val newUserId = userId?.trim().orEmpty().ifBlank { UNKNOWN_USER_ID }
        val different = isDifferentAccount(newUserId)
        val same = knownUserId != null && !different
        val newPass = passToken?.trim().orEmpty()
        val keptPass = if (newPass.isBlank() && same) this.passToken else ""
        return MiAccountSession(
            isSignedIn = true,
            userId = newUserId,
            nickname = if (same) nickname else "",
            region = region,
            detectedRegion = if (same) detectedRegion else null,
            communityToken = communityToken?.trim().orEmpty()
                .ifBlank { if (different) "" else this.communityToken.trim() },
            passToken = newPass.ifBlank { keptPass },
            // A kept passToken stays bound to the device id it was issued for.
            passportDeviceId = if (keptPass.isNotBlank()) this.passportDeviceId
                else passportDeviceId?.takeIf { it.isNotBlank() } ?: deviceId,
            unlockServiceToken = unlockServiceToken?.trim().orEmpty(),
            deviceId = deviceId
        )
    }

    val hasCommunityToken: Boolean get() = communityToken.isNotBlank()
    val hasPassportSession: Boolean get() = passToken.isNotBlank() && userId.isNotBlank()
    val hasUnlockServiceSession: Boolean get() = unlockServiceToken.isNotBlank() && unlockSsecurity.isNotBlank()
    val effectiveUnlockRegion: DataCenterRegion
        get() = if (region == DataCenterRegion.AUTO) (detectedRegion ?: DataCenterRegion.GLOBAL) else region
}

enum class FlashMode(
    val title: String,
    val subtitle: String,
    val scriptName: String,
    val isDestructive: Boolean
) {
    CLEAN_ALL(
        title = "Clean All",
        subtitle = "Wipes user data and keeps bootloader unlocked (Recommended)",
        scriptName = "flash_all.sh",
        isDestructive = true
    ),
    SAVE_USER_DATA(
        title = "Save User Data",
        subtitle = "Upgrades system partitions without wiping internal storage",
        scriptName = "flash_all_except_storage.sh",
        isDestructive = false
    ),
    CLEAN_ALL_AND_LOCK(
        title = "Clean All & Lock",
        subtitle = "Wipes data and re-locks bootloader (Match device region only!)",
        scriptName = "flash_all_lock.sh",
        isDestructive = true
    )
}

data class FastbootFlashStep(
    val partition: String,
    val imageFileName: String
)

enum class RomPackageType(val label: String) {
    UNKNOWN("Unselected"),
    TGZ_FASTBOOT("Fastboot Archive (.tgz / .tar.gz / .tar)"),
    ZIP_FASTBOOT("Fastboot ZIP Archive (.zip)"),
    FOLDER_FASTBOOT("Extracted Fastboot Folder"),
    SINGLE_IMAGE("Single Partition Image (.img / .bin)"),
    RECOVERY_OTA_ZIP("Recovery / OTA Package (.zip)"),
    PAYLOAD_OTA("A/B Payload OTA (payload.bin)")
}

sealed class FastbootAction {
    data class Flash(
        val partition: String,
        val imageFileName: String,
        val sizeBytes: Long = 0L,
        val disableVerity: Boolean = false,
        val disableVerification: Boolean = false
    ) : FastbootAction()
    data class Erase(val partition: String) : FastbootAction()
    data class SetActiveSlot(val slot: String) : FastbootAction()
    data class OemCommand(val command: String) : FastbootAction()
    data class RebootTarget(val target: String) : FastbootAction()
    data class DeleteLogical(val partition: String) : FastbootAction()
    data class CreateLogical(val partition: String, val sizeBytes: Long) : FastbootAction()
    data class ResizeLogical(val partition: String, val sizeBytes: Long) : FastbootAction()
    data class WipeSuper(val imageFileName: String, val sizeBytes: Long = 0L) : FastbootAction()
    data object SnapshotCancel : FastbootAction()
    data class SkippedNotice(val reason: String) : FastbootAction()

    fun summaryLabel(): String = when (this) {
        is Flash -> "flash $partition <- ${imageFileName.substringAfterLast('/')}"
        is Erase -> "erase $partition"
        is SetActiveSlot -> "set_active $slot"
        is OemCommand -> "oem $command"
        is RebootTarget -> if (target.isBlank()) "reboot" else "reboot-$target"
        is DeleteLogical -> "delete-logical $partition"
        is CreateLogical -> "create-logical $partition ($sizeBytes)"
        is ResizeLogical -> "resize-logical $partition ($sizeBytes)"
        is WipeSuper -> "wipe-super <- ${imageFileName.substringAfterLast('/')}"
        SnapshotCancel -> "snapshot-update cancel"
        is SkippedNotice -> "warning: $reason"
    }
}

data class FlashTaskState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val isInspecting: Boolean = false,
    val selectedFileName: String = "",
    val selectedFileUri: String = "",
    val romType: RomPackageType = RomPackageType.UNKNOWN,
    val romValid: Boolean = false,
    val isRecoveryOtaWarning: Boolean = false,
    val targetProductCodename: String = "",
    val antiRollbackRequired: String = "",
    val detectedScripts: List<String> = emptyList(),
    val detectedSteps: List<FastbootFlashStep> = emptyList(),
    val plannedActions: List<FastbootAction> = emptyList(),
    val flashMode: FlashMode = FlashMode.CLEAN_ALL,
    val autoReboot: Boolean = true,
    val singlePartitionName: String = "boot",
    val totalRomBytes: Long = 0L,
    val currentPartition: String = "",
    val completedPartitions: Int = 0,
    val totalPartitions: Int = 0,
    val progress: Float = 0f,
    val statusMessage: String = "Select a Xiaomi Fastboot ROM (.tgz, .zip, folder, or .img) to begin",
    val activityEvents: List<String> = emptyList(),
    val isComplete: Boolean = false,
    val errorMessage: String? = null
)

data class UnlockStepState(
    val currentStep: Int = 0, // 0: Account, 1: Device, 2: Signing, 3: Unlocked
    val isWorking: Boolean = false,
    val isCheckingAuth: Boolean = false,
    val activeStageLabel: String = "",
    val waitHoursRemaining: Int? = null,
    val deviceWillWipe: Boolean? = null,
    val serverNotice: String? = null,
    val statusMessage: String = "Sign in once with your Xiaomi Account (WebView) to begin bootloader unlock",
    val unlockLogs: List<String> = emptyList(),
    val isUnlockedSuccess: Boolean = false,
    val errorMessage: String? = null
) {
    /**
     * State after a phone appears in Fastboot. What was learned about the previous phone is not shown for this one.
     * For the same phone only the success mark is dropped: its own lock probe says whether it is still unlocked.
     */
    fun forNewConnection(samePhone: Boolean, signedIn: Boolean): UnlockStepState {
        if (samePhone && !isUnlockedSuccess) return this
        val hasResult = isUnlockedSuccess || errorMessage != null || waitHoursRemaining != null || serverNotice != null
        if (!hasResult) return this
        return copy(
            currentStep = if (signedIn) 1 else 0,
            activeStageLabel = "",
            waitHoursRemaining = null,
            deviceWillWipe = null,
            serverNotice = null,
            statusMessage = if (signedIn) "Phone connected. Tap Verify Server & Unlock Bootloader to continue."
                else UnlockStepState().statusMessage,
            isUnlockedSuccess = false,
            errorMessage = null
        )
    }
}

data class MiAssistantDeviceInfo(
    val isLoaded: Boolean = false,
    val model: String = "",
    val productDevice: String = "",
    val productName: String = "",
    val device: String = "",
    val version: String = "",
    val serialNumber: String = "",
    val codebase: String = "",
    val branch: String = "",
    val language: String = "",
    val region: String = "",
    val romZone: String = "2",
    val miToken: String = "",
    val carrier: String = "",
    val recoveryVersion: String = ""
)

data class FlashableRecoveryRom(
    val version: String,
    val filename: String,
    val md5: String,
    val downloadUrl: String,
    val eraseRequired: Boolean = false
)

enum class SideloadProtocolMode(val label: String, val subtitle: String) {
    OFFICIAL_VALIDATED(
        label = "Official Xiaomi (miotaV3 Verified)",
        subtitle = "Stock Mi-Recovery on locked/unlocked bootloader — validates MD5/SHA1 via Xiaomi OTA server"
    ),
    STANDARD_AOSP(
        label = "Standard ADB Sideload",
        subtitle = "Custom recoveries (TWRP / OrangeFox / Lineage / AOSP) — direct block sideload without server signature"
    )
}

/** The server said installing this package may erase data; the user must decide before any byte is sent. */
data class EraseConfirm(val deviceCodename: String, val romName: String, val eraseFlag: String)

data class AssistantTaskState(
    val eraseConfirm: EraseConfirm? = null,
    val isRunning: Boolean = false,
    val isInspecting: Boolean = false,
    val isLoadingInfo: Boolean = false,
    val isCheckingRoms: Boolean = false,
    val selectedRomName: String = "",
    val selectedRomUri: String = "",
    val romValid: Boolean = false,
    val romPackageInfo: String = "",
    val romMetadataSummary: String = "",
    val sideloadMode: SideloadProtocolMode = SideloadProtocolMode.OFFICIAL_VALIDATED,
    val sideloadPhaseLabel: String = "",
    val progress: Float = 0f,
    val statusMessage: String = "Connect phone in Mi-Assistant mode (Volume Up + Power -> Connect with MiAssistant)",
    val deviceMiuiVersion: String = "—",
    val deviceCodename: String = "—",
    val deviceInfo: MiAssistantDeviceInfo = MiAssistantDeviceInfo(),
    val allowedRoms: List<FlashableRecoveryRom> = emptyList(),
    val wipeWarningNeeded: Boolean = false,
    val pendingEraseNotice: String = "",
    val activityLogs: List<String> = emptyList(),
    val isComplete: Boolean = false,
    val errorMessage: String? = null
)

data class CommunityApplyState(
    val cookieToken: String = "",
    val isSubmitting: Boolean = false,
    val isArmed: Boolean = false,
    val armedCountdown: String = "",
    val lastResultTitle: String = "No request submitted yet",
    val lastResultDetail: String = "Quota resets daily at 00:00 Beijing Time (UTC+8)",
    val isApproved: Boolean = false,
    val errorMessage: String? = null,
    val accountState: AccountApplyState = AccountApplyState.NotChecked,
    val runState: ApplyRunState = ApplyRunState.Idle,
    val ntpSync: NtpSyncResult? = null,
    val ntpFailedNeedsConfirm: Boolean = false,
    val isSyncingNtp: Boolean = false,
    val latency: LatencyResult? = null,
    val isMeasuringLatency: Boolean = false,
    val latencyByTransport: Map<String, LatencyResult> = emptyMap(),
    val triggerPlan: TriggerPlan? = null,
    val applySettings: MiApplySettings = MiApplySettings(),
    val logs: List<ApplyLogEntry> = emptyList(),
    val historyRuns: List<ApplyHistoryRun> = emptyList(),
    val revealedToken: String? = null
)

enum class ExtractorFilter(val label: String) {
    ALL("All"),
    BOOT_ROOT("Boot & Root"),
    IMAGES("Images (.img)")
}

enum class ExtractorSourceTab {
    PAYLOAD_PARTITIONS,
    ZIP_ENTRIES
}

data class PayloadExtent(
    val startBlock: Long,
    val numBlocks: Long
)

data class PayloadInstallOp(
    val type: Int,
    val dataOffset: Long,
    val dataLength: Long,
    val dstExtents: List<PayloadExtent>,
    val dataSha256Hex: String = ""
)

data class RemotePayloadPartition(
    val partitionName: String,
    val sizeBytes: Long,
    val compressedSizeBytes: Long,
    val sha256Hex: String,
    val operationSummary: String,
    val isDeltaOnly: Boolean,
    val operations: List<PayloadInstallOp>,
    val isSelected: Boolean = false
)

data class RemoteArchiveInfo(
    val resolvedUrl: String,
    val archiveSizeBytes: Long,
    val isZip64: Boolean,
    val zipEntryCount: Int,
    val hasPayloadBin: Boolean,
    val payloadDataStartOffset: Long = 0L,
    val payloadBlobsOffset: Long = 0L,
    val payloadBlockSize: Int = 4096,
    val payloadMinorVersion: Int = 0,
    val securityPatchLevel: String = "",
    val partitionCount: Int = 0
)

data class RemoteZipEntry(
    val fileName: String,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val localHeaderOffset: Long,
    val compressionMethod: Int,
    val isSelected: Boolean = false
)

data class ExtractorState(
    val romUrl: String = "",
    val isInspecting: Boolean = false,
    val isExtracting: Boolean = false,
    val searchQuery: String = "",
    val quickFilter: ExtractorFilter = ExtractorFilter.ALL,
    val activeTab: ExtractorSourceTab = ExtractorSourceTab.ZIP_ENTRIES,
    val archiveInfo: RemoteArchiveInfo? = null,
    val entries: List<RemoteZipEntry> = emptyList(),
    val partitions: List<RemotePayloadPartition> = emptyList(),
    val lastExtractedSummary: String? = null,
    val extractProgress: Float = 0f,
    val statusMessage: String = "Paste a direct Xiaomi firmware .zip or payload.bin URL to extract boot.img & files via HTTP Range",
    val errorMessage: String? = null
)
