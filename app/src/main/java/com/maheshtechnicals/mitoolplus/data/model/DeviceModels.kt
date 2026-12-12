package com.maheshtechnicals.mitoolplus.data.model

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
)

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

data class MiAccountSession(
    val isSignedIn: Boolean = false,
    val userId: String = "",
    val displayName: String = "",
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
)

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
