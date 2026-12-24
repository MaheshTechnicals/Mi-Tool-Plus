/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.vm

import android.app.Application
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.maheshtechnicals.mitoolplus.universal.fastboot.AdbSideloadProgress
import com.maheshtechnicals.mitoolplus.universal.fastboot.CommandPolicy
import com.maheshtechnicals.mitoolplus.universal.script.FileMapIndex
import com.maheshtechnicals.mitoolplus.universal.fastboot.AdbSideloadState
import com.maheshtechnicals.mitoolplus.universal.fastboot.AdbUsbDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.DeviceInfo
import com.maheshtechnicals.mitoolplus.universal.fastboot.DeviceLogCollector
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootCapabilities
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootMode
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootResponse
import com.maheshtechnicals.mitoolplus.universal.fastboot.ResponseType
import com.maheshtechnicals.mitoolplus.universal.script.ExecutionProgress
import com.maheshtechnicals.mitoolplus.universal.script.ExtractedPartitionItem
import com.maheshtechnicals.mitoolplus.universal.script.FlashExecutionState
import com.maheshtechnicals.mitoolplus.universal.script.FlashExecutor
import com.maheshtechnicals.mitoolplus.universal.script.FlashScriptParser
import com.maheshtechnicals.mitoolplus.universal.script.FlashTask
import com.maheshtechnicals.mitoolplus.universal.script.FlashingPhase
import com.maheshtechnicals.mitoolplus.universal.script.PartitionImageSource
import com.maheshtechnicals.mitoolplus.universal.script.RomArchiveExtractor
import com.maheshtechnicals.mitoolplus.universal.script.RomZipExtractor
import com.maheshtechnicals.mitoolplus.universal.script.SavedExtractedFile
import com.maheshtechnicals.mitoolplus.universal.script.SelectiveExtractionResult
import com.maheshtechnicals.mitoolplus.universal.script.TaskStatus
import com.maheshtechnicals.mitoolplus.universal.script.TaskType
import com.maheshtechnicals.mitoolplus.universal.script.ZipExtractionProgress
import com.maheshtechnicals.mitoolplus.universal.script.ZipPartitionEntry
import com.maheshtechnicals.mitoolplus.universal.script.buildPostFlashRebootTask
import com.maheshtechnicals.mitoolplus.universal.script.ScannedRomFile
import com.maheshtechnicals.mitoolplus.universal.script.findConflictingFiles
import com.maheshtechnicals.mitoolplus.universal.script.sameStreamContent
import com.maheshtechnicals.mitoolplus.universal.script.confirmationKey
import com.maheshtechnicals.mitoolplus.universal.script.partitionSlot
import com.maheshtechnicals.mitoolplus.universal.script.reviewedImageResize
import com.maheshtechnicals.mitoolplus.universal.service.FlashForegroundService
import com.maheshtechnicals.mitoolplus.universal.script.imageResizeTarget
import com.maheshtechnicals.mitoolplus.universal.script.partitionSlot
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class FlashPlanSummary(val steps: Int = 0, val destructive: Int = 0, val needsFastbootd: Boolean = false)

enum class RomWizardStep {
    BOOT_SELECTION,
    WIPE_DATA,
    CUSTOM_PARTITIONS,
    VBMETA_VERITY,
    SUMMARY
}

data class PendingPartitionImage(val uri: Uri, val fileName: String, val suggestedStem: String)

data class PartitionFileOverride(
    val id: String,
    val targetStem: String,
    val fileName: String,
    val fileSize: Long,
    val cachedFile: File,
    val uri: Uri,
    /** "a" or "b" when the file replaces only that slot's image. */
    val slot: String? = null
) {
    val targetLabel: String get() = if (slot == null) targetStem else "${targetStem}_$slot"
}

/** One line of the notification that keeps a running operation alive. */
private data class ServiceNotice(val title: String, val detail: String, val percent: Int)

private const val SERVICE_OWNER = "universal"
private val IMAGE_EXTENSIONS = setOf("img", "bin", "raw", "elf", "mbn", "melf")

private fun extensionOf(name: String) = name.substringAfterLast('.', "").lowercase()
private fun isImageName(name: String) = extensionOf(name) in IMAGE_EXTENSIONS
private fun isScriptName(name: String) = extensionOf(name).let { it == "bat" || it == "sh" }
/** A file that belongs to an unpacked ROM, as opposed to an archive that holds one. */
private fun isLooseRomFile(name: String) =
    !name.equals("payload.bin", true) && (isImageName(name) || isScriptName(name) || name.endsWith("crclist.txt", true))

enum class CommandRunStatus { IDLE, RUNNING, SUCCESS, FAILED }

data class WorkspaceBannerState(
    val visible: Boolean = false,
    val isSuccess: Boolean = true,
    val text: String = ""
)

data class CommandRunnerState(
    val status: CommandRunStatus = CommandRunStatus.IDLE,
    val statusText: String = "",
    val lastCommand: String = "",
    val terminalLines: List<String> = emptyList(),
    val attachedUri: Uri? = null,
    val attachedName: String = "",
    val attachedSizeBytes: Long = 0L
)

class UniversalViewModel(application: Application) : AndroidViewModel(application) {

    private val context = application.applicationContext
    val usbManager = UsbHub.init(context)
    val flashExecutor = FlashExecutor(context, usbManager)

    val fastbootMode: StateFlow<FastbootMode> = usbManager.modeFlow
    val deviceInfo: StateFlow<DeviceInfo?> = usbManager.deviceInfoFlow
    val adbDevice: StateFlow<AdbUsbDevice?> = usbManager.adbDeviceFlow
    val adbAwaitingAuth: StateFlow<Boolean> = usbManager.adbAwaitingAuthFlow
    val isGlobalBusy: StateFlow<Boolean> = UsbHub.isBusy
    val globalBusyReason: StateFlow<String?> = UsbHub.busyReason

    val failureDiagnostic = flashExecutor.lastFailureDiagnostic
    val executionProgress: StateFlow<ExecutionProgress> = flashExecutor.progressFlow
    val flashExecutionState: StateFlow<FlashExecutionState> = flashExecutor.progressFlow
        .map { it.state }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, FlashExecutionState.IDLE)
    val isFlashingActive: StateFlow<Boolean> = flashExecutor.progressFlow
        .map {
            it.state == FlashExecutionState.RUNNING ||
                it.state == FlashExecutionState.WAITING_FOR_RECONNECT ||
                it.state == FlashExecutionState.PAUSED
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val logs: StateFlow<List<String>> = flashExecutor.logFlow

    private val _commandRunnerState = MutableStateFlow(CommandRunnerState())
    val commandRunnerState: StateFlow<CommandRunnerState> = _commandRunnerState.asStateFlow()

    private val _parsedTasks = MutableStateFlow<List<FlashTask>>(emptyList())
    val parsedTasks: StateFlow<List<FlashTask>> = _parsedTasks.asStateFlow()

    private val _planSummary = MutableStateFlow(FlashPlanSummary())
    val planSummary = _planSummary.asStateFlow()
    private val _resizeRomImages = MutableStateFlow(true)
    private val _preparingResizePlan = MutableStateFlow(false)
    val preparingResizePlan = _preparingResizePlan.asStateFlow()
    private val _resizePlanError = MutableStateFlow<String?>(null)
    val resizePlanError = _resizePlanError.asStateFlow()
    private val resizePlanLock = Any()
    private var resizePlanRevision = 0L
    private var resizePlanJob: Job? = null
    val resizeRomImages = _resizeRomImages.asStateFlow()

    fun setResizeRomImages(enabled: Boolean) {
        if (isFlashingActive.value || UsbHub.isBusy.value) return
        _resizeRomImages.value = enabled
        rebuildActiveTasks()
    }

    private val _useProvidedScript = MutableStateFlow(true)
    val useProvidedScript = _useProvidedScript.asStateFlow()

    fun chooseFlashMethod(useScript: Boolean) {
        if (isFlashingActive.value || _useProvidedScript.value == useScript) return
        _useProvidedScript.value = useScript
        _romWizardStep.value = if (useScript) RomWizardStep.SUMMARY else RomWizardStep.BOOT_SELECTION
        slotChosenByUser = false   // each method has its own default slot
        applyDefaultSlot()
        rebuildActiveTasks()
    }

    private val _extractedPartitions = MutableStateFlow<List<ExtractedPartitionItem>>(emptyList())
    val extractedPartitions: StateFlow<List<ExtractedPartitionItem>> = _extractedPartitions.asStateFlow()

    private val _uniquePartitionCount = MutableStateFlow(0)
    val uniquePartitionCount: StateFlow<Int> = _uniquePartitionCount.asStateFlow()

    private val _loadedScriptName = MutableStateFlow("")
    val loadedScriptName: StateFlow<String> = _loadedScriptName.asStateFlow()

    private val _loadedSourceKind = MutableStateFlow("")
    val loadedSourceKind: StateFlow<String> = _loadedSourceKind.asStateFlow()

    private val _selectedRomSlot = MutableStateFlow("a")
    val selectedRomSlot: StateFlow<String> = _selectedRomSlot.asStateFlow()

    private val _romWizardStep = MutableStateFlow(RomWizardStep.BOOT_SELECTION)
    val romWizardStep: StateFlow<RomWizardStep> = _romWizardStep.asStateFlow()

    private val _wipeDataEnabled = MutableStateFlow(false)
    val wipeDataEnabled: StateFlow<Boolean> = _wipeDataEnabled.asStateFlow()

    private val _disableVbmetaVerity = MutableStateFlow(false)
    val disableVbmetaVerity: StateFlow<Boolean> = _disableVbmetaVerity.asStateFlow()

    private val _hasVbmetaPartition = MutableStateFlow(false)
    val hasVbmetaPartition: StateFlow<Boolean> = _hasVbmetaPartition.asStateFlow()

    private val _rebootAfterFlash = MutableStateFlow(true)
    val rebootAfterFlash: StateFlow<Boolean> = _rebootAfterFlash.asStateFlow()

    private val _postFlashRebootTarget = MutableStateFlow("system")
    val postFlashRebootTarget: StateFlow<String> = _postFlashRebootTarget.asStateFlow()

    private val unknownPartitionImages = MutableStateFlow<List<PendingPartitionImage>>(emptyList())
    val pendingUnknownOverride = unknownPartitionImages.map { it.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val excludedPartitionStems = MutableStateFlow<Set<String>>(emptySet())
    private val overrideMutex = kotlinx.coroutines.sync.Mutex()

    fun needsPartitionSkipWarning(stem: String): Boolean =
        stem.startsWith("vbmeta") || stem in setOf("boot", "init_boot", "vendor_boot", "dtbo", "recovery") ||
            stem in CommandPolicy.CRITICAL_PARTITIONS || FlashExecutor.isLogicalPartitionTarget(stem)

    fun togglePartitionExclusion(stem: String, warningAccepted: Boolean = false) {
        if (isFlashingActive.value || UsbHub.isBusy.value || stem == "super_empty") return
        val excluded = excludedPartitionStems.value
        if (stem !in excluded && needsPartitionSkipWarning(stem) && !warningAccepted) return
        excludedPartitionStems.value = if (stem in excluded) excluded - stem else excluded + stem
        rebuildActiveTasks()
    }

    private val _partitionOverrides = MutableStateFlow<List<PartitionFileOverride>>(emptyList())
    val partitionOverrides: StateFlow<List<PartitionFileOverride>> = _partitionOverrides.asStateFlow()

    private val _zipProgress = MutableStateFlow(ZipExtractionProgress())
    val zipProgress: StateFlow<ZipExtractionProgress> = _zipProgress.asStateFlow()
    val isZipExtracting: StateFlow<Boolean> = _zipProgress
        .map { it.isExtracting }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _isLogExpanded = MutableStateFlow(false)
    val isLogExpanded: StateFlow<Boolean> = _isLogExpanded.asStateFlow()

    private val _singlePartitionName = MutableStateFlow("")
    val singlePartitionName: StateFlow<String> = _singlePartitionName.asStateFlow()

    private val _singleSelectedFileUri = MutableStateFlow<Uri?>(null)
    val singleSelectedFileUri: StateFlow<Uri?> = _singleSelectedFileUri.asStateFlow()

    private val _singleSelectedFileName = MutableStateFlow("")
    val singleSelectedFileName: StateFlow<String> = _singleSelectedFileName.asStateFlow()

    private val _singleSelectedFileSize = MutableStateFlow(0L)
    val singleSelectedFileSize: StateFlow<Long> = _singleSelectedFileSize.asStateFlow()

    private val _singleDisableVerity = MutableStateFlow(false)
    val singleDisableVerity: StateFlow<Boolean> = _singleDisableVerity.asStateFlow()

    private val _isSinglePartitionFlashing = MutableStateFlow(false)
    val isSinglePartitionFlashing: StateFlow<Boolean> = _isSinglePartitionFlashing.asStateFlow()

    private val _singlePartitionProgressPercent = MutableStateFlow(0)
    val singlePartitionProgressPercent: StateFlow<Int> = _singlePartitionProgressPercent.asStateFlow()

    private val _singlePartitionStatusText = MutableStateFlow("")
    val singlePartitionStatusText: StateFlow<String> = _singlePartitionStatusText.asStateFlow()

    private val _singlePartitionSpeedMb = MutableStateFlow(0.0)
    val singlePartitionSpeedMb: StateFlow<Double> = _singlePartitionSpeedMb.asStateFlow()

    private val _isFormattingData = MutableStateFlow(false)
    val isFormattingData: StateFlow<Boolean> = _isFormattingData.asStateFlow()

    private val _workspaceBanner = MutableStateFlow(WorkspaceBannerState())
    val workspaceBanner: StateFlow<WorkspaceBannerState> = _workspaceBanner.asStateFlow()

    private val _isGrabbingLogs = MutableStateFlow(false)
    val isGrabbingLogs: StateFlow<Boolean> = _isGrabbingLogs.asStateFlow()

    private val _grabLogsProgressPercent = MutableStateFlow(0)
    val grabLogsProgressPercent: StateFlow<Int> = _grabLogsProgressPercent.asStateFlow()

    private val _grabLogsStatusText = MutableStateFlow("")
    val grabLogsStatusText: StateFlow<String> = _grabLogsStatusText.asStateFlow()

    private val _lastGrabbedLogName = MutableStateFlow("")
    val lastGrabbedLogName: StateFlow<String> = _lastGrabbedLogName.asStateFlow()

    private var lastGrabbedLogShareUri: Uri? = null
    private var grabLogsJob: Job? = null
    @Volatile private var isGrabLogsCancelled = false

    private val _showZipPartitionExtractDialog = MutableStateFlow(false)
    val showZipPartitionExtractDialog: StateFlow<Boolean> = _showZipPartitionExtractDialog.asStateFlow()

    private val _isInspectingZipPartitions = MutableStateFlow(false)
    val isInspectingZipPartitions: StateFlow<Boolean> = _isInspectingZipPartitions.asStateFlow()

    private val _inspectedZipName = MutableStateFlow("")
    val inspectedZipName: StateFlow<String> = _inspectedZipName.asStateFlow()

    private val _inspectedZipPartitions = MutableStateFlow<List<ZipPartitionEntry>>(emptyList())
    val inspectedZipPartitions: StateFlow<List<ZipPartitionEntry>> = _inspectedZipPartitions.asStateFlow()

    private val _zipInspectionError = MutableStateFlow<String?>(null)
    val zipInspectionError: StateFlow<String?> = _zipInspectionError.asStateFlow()

    private val _selectiveOutputTreeUri = MutableStateFlow<Uri?>(null)
    val selectiveOutputTreeUri: StateFlow<Uri?> = _selectiveOutputTreeUri.asStateFlow()

    private val _selectiveOutputFolderLabel = MutableStateFlow("Downloads/MiToolPlus")
    val selectiveOutputFolderLabel: StateFlow<String> = _selectiveOutputFolderLabel.asStateFlow()

    private val _selectiveExtractProgress = MutableStateFlow(ZipExtractionProgress())
    val selectiveExtractProgress: StateFlow<ZipExtractionProgress> = _selectiveExtractProgress.asStateFlow()

    val isSelectiveExtracting: StateFlow<Boolean> = _selectiveExtractProgress
        .map { it.isExtracting }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _lastSelectiveExtractResult = MutableStateFlow<SelectiveExtractionResult?>(null)
    val lastSelectiveExtractResult: StateFlow<SelectiveExtractionResult?> = _lastSelectiveExtractResult.asStateFlow()

    private var inspectedZipUri: Uri? = null
    private var inspectZipJob: Job? = null
    private val inspectRequestToken = AtomicLong(0L)
    private var selectiveExtractJob: Job? = null

    // Issue #3: "save to Downloads" vs "use only for flashing" for single-image extraction.
    private val _selectiveSaveToStorage = MutableStateFlow(true)
    val selectiveSaveToStorage: StateFlow<Boolean> = _selectiveSaveToStorage.asStateFlow()
    fun setSelectiveSaveToStorage(save: Boolean) { _selectiveSaveToStorage.value = save }

    // Issue #3: size of the extracted ROM + temporary images kept in Android/data/<app>/files.
    private val _extractedStorageBytes = MutableStateFlow(0L)
    val extractedStorageBytes: StateFlow<Long> = _extractedStorageBytes.asStateFlow()

    fun refreshExtractedStorage() {
        viewModelScope.launch(Dispatchers.IO) {
            _extractedStorageBytes.value = RomZipExtractor.extractedStorageBytes(context)
        }
    }

    private var romExtractJob: Job? = null
    private var commandJob: Job? = null
    private var romLoadJob: Job? = null
    private var singleFlashJob: Job? = null
    private var cleanupJob: Job? = null
    private var rebootJob: Job? = null
    private var serviceOwned = false

    /** Counts ROM loads and unloads, so work that finishes late cannot write into another ROM. Main thread. */
    private var romGeneration = 0
    private val _isLoadingRom = MutableStateFlow(false)
    val isLoadingRom: StateFlow<Boolean> = _isLoadingRom.asStateFlow()

    /** True once the user tapped the slot toggle; until then the slot follows the script or the phone (G-04/G-05). */
    private var slotChosenByUser = false
    private val _slotOptions = MutableStateFlow(listOf("a", "b", "both"))
    val slotOptions: StateFlow<List<String>> = _slotOptions.asStateFlow()

    /** True when a flash script came with the loaded ROM, so the two flash methods can be offered. */
    private val _hasProvidedScript = MutableStateFlow(false)
    val hasProvidedScript: StateFlow<Boolean> = _hasProvidedScript.asStateFlow()

    /** What the plan deliberately leaves out or leaves empty (G-06/G-26). */
    private val _planNotes = MutableStateFlow<List<String>>(emptyList())
    val planNotes: StateFlow<List<String>> = _planNotes.asStateFlow()

    /** The mode being waited for after a reboot; null when nothing is waited for (G-34). */
    private val _rebootWaitLabel = MutableStateFlow<String?>(null)
    val rebootWaitLabel: StateFlow<String?> = _rebootWaitLabel.asStateFlow()

    private var targetChosenByUser = false

    /** A ROM may only be swapped while nothing reads from the current one (audit D7). */
    private fun canStartRomLoad(): Boolean {
        if (isFlashingActive.value || UsbHub.isBusy.value || _zipProgress.value.isExtracting || _isSinglePartitionFlashing.value) {
            showWorkspaceBanner(false, "Wait for the running operation to finish before loading another ROM.")
            return false
        }
        return true
    }
    @Volatile private var isSelectiveCancelled = false

    private val _sideloadZipUri = MutableStateFlow<Uri?>(null)
    val sideloadZipUri: StateFlow<Uri?> = _sideloadZipUri.asStateFlow()

    private val _sideloadZipName = MutableStateFlow("")
    val sideloadZipName: StateFlow<String> = _sideloadZipName.asStateFlow()

    private val _sideloadZipSize = MutableStateFlow(0L)
    val sideloadZipSize: StateFlow<Long> = _sideloadZipSize.asStateFlow()

    private val _sideloadProgress = MutableStateFlow(AdbSideloadProgress())
    val sideloadProgress: StateFlow<AdbSideloadProgress> = _sideloadProgress.asStateFlow()

    val isSideloading: StateFlow<Boolean> = _sideloadProgress
        .map { it.state == AdbSideloadState.SENDING || it.state == AdbSideloadState.INSTALLING_ON_DEVICE }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    @Volatile private var isSideloadCancelled = false
    private var sideloadJob: Job? = null

    private val baseFileMap = mutableMapOf<String, Uri>()
    private val activeFileMap = mutableMapOf<String, Uri>()
    private var basePartitionImages: List<PartitionImageSource> = emptyList()
    private var baseScriptTasks: List<FlashTask>? = null
    private var rawRomScript = ""
    private var scriptBlockingIssues: List<String> = emptyList()
    private var scriptExpectedProduct: String? = null
    private val _scriptCapabilities = MutableStateFlow(FlashScriptParser.ScriptCapabilities())
    val scriptCapabilities = _scriptCapabilities.asStateFlow()

    /**
     * Last line of defence for every background task: an exception from the device layer, a ContentResolver or a parser
     * becomes a log line and a banner instead of killing the app in the middle of an operation (audit D9).
     */
    private val vmHandler = CoroutineExceptionHandler { _, t ->
        UniLogger.logError("Unhandled error in a background task", t)
        flashExecutor.addLog("✗ Unexpected error: ${t.message ?: t.javaClass.simpleName}")
        showWorkspaceBanner(false, t.message ?: "Unexpected error")
    }

    init {
        UsbHub.start(context)
        flashExecutor.addLog("Universal Flasher ready")
        // Size-probe copies (audit B17) and replacement images left by a killed run; no plan can refer to them (G-01).
        viewModelScope.launch(Dispatchers.IO) {
            if (UsbHub.isBusy.value) return@launch
            flashExecutor.clearStagedResizeFiles()
            File(context.cacheDir, "custom_overrides").deleteRecursively()
            File(context.cacheDir, "custom_overrides_backup").deleteRecursively()
        }
        // Driven from here, not from the screen: switching tabs must not strand the notification or the wake lock (G-15).
        viewModelScope.launch {
            merge(
                flashExecutor.progressFlow, _isSinglePartitionFlashing, _singlePartitionProgressPercent, _sideloadProgress,
                _isGrabbingLogs, _grabLogsProgressPercent, _grabLogsStatusText, _zipProgress, _selectiveExtractProgress,
                _isFormattingData, _commandRunnerState, UsbHub.busyReason
            ).map { serviceNotice() }.distinctUntilChanged().collect(::syncForegroundService)
        }
        viewModelScope.launch {
            FlashForegroundService.serviceFailures.collect { showWorkspaceBanner(false, it) }
        }
        viewModelScope.launch {
            // Not while something runs: "interrupted" next to a live flash invites pulling the cable.
            UsbHub.isBusy.first { !it }
            FlashForegroundService.takeInterruptedLabel(context)?.let {
                showWorkspaceBanner(false, "Previous operation '$it' was interrupted before completion. Check slot/partition health before rebooting.")
            }
        }
        viewModelScope.launch {
            usbManager.deviceInfoFlow.filterNotNull()
                .map { it.currentSlot.lowercase() to it.productName }
                .distinctUntilChanged()
                .collect { onDeviceIdentityChanged() }
        }
        viewModelScope.launch {
            FlashForegroundService.timeoutRequests.collect {
                handleForegroundServiceTermination(isTimeout = true)
            }
        }
        viewModelScope.launch {
            FlashForegroundService.cancelRequests.collect {
                handleForegroundServiceTermination(isTimeout = false)
            }
        }
    }

    private fun serviceNotice(): ServiceNotice? {
        val run = flashExecutor.progressFlow.value
        val flashing = run.state == FlashExecutionState.RUNNING || run.state == FlashExecutionState.PAUSED ||
            run.state == FlashExecutionState.WAITING_FOR_RECONNECT
        val single = _isSinglePartitionFlashing.value
        val sideload = _sideloadProgress.value
        val sideloading = sideload.state == AdbSideloadState.SENDING || sideload.state == AdbSideloadState.INSTALLING_ON_DEVICE
        val grabbing = _isGrabbingLogs.value
        val unpacking = _zipProgress.value.isExtracting
        val extracting = _selectiveExtractProgress.value.isExtracting
        val formatting = _isFormattingData.value
        val terminal = _commandRunnerState.value.status == CommandRunStatus.RUNNING
        if (!(flashing || single || sideloading || grabbing || unpacking || extracting || formatting || terminal)) return null
        val percent = when {
            flashing -> run.overallPercent
            single -> _singlePartitionProgressPercent.value
            sideloading -> if (sideload.state == AdbSideloadState.INSTALLING_ON_DEVICE) -1 else sideload.percent
            grabbing -> _grabLogsProgressPercent.value
            unpacking -> _zipProgress.value.percent
            extracting -> _selectiveExtractProgress.value.percent
            else -> -1
        }
        val title = when {
            unpacking -> "Unpacking ROM"
            extracting -> "Extracting images"
            else -> UsbHub.busyReason.value ?: if (formatting) "Formatting data" else "USB Operation Running"
        }
        val detail = when {
            flashing -> run.currentTaskName.ifBlank { "Step ${run.currentStep}/${run.totalSteps}" }
            sideloading -> sideload.statusMessage
            grabbing -> _grabLogsStatusText.value.ifBlank { "Collecting diagnostic logs..." }
            unpacking || extracting -> "Do not close the app"
            else -> "Do not unplug the USB cable"
        }
        return ServiceNotice(title, detail, percent)
    }

    private fun syncForegroundService(notice: ServiceNotice?) {
        if (notice == null) {
            if (serviceOwned) FlashForegroundService.stop(context, SERVICE_OWNER)
            serviceOwned = false
        } else if (serviceOwned) {
            FlashForegroundService.update(context, notice.title, notice.detail, notice.percent, SERVICE_OWNER)
        } else {
            serviceOwned = true
            FlashForegroundService.start(context, notice.title, notice.detail, notice.percent, SERVICE_OWNER)
        }
    }

    override fun onCleared() {
        // Leaving for good cancels whatever still runs, so keep the "interrupted" marker for the next start in that case.
        if (serviceOwned) FlashForegroundService.stop(context, SERVICE_OWNER, keepMarker = serviceNotice() != null)
        serviceOwned = false
        super.onCleared()
    }

    internal fun handleForegroundServiceTermination(isTimeout: Boolean) {
        if (_isFormattingData.value) {
            // An erase cannot be interrupted over fastboot: keep the protection on and say so (audit D3).
            if (!isTimeout) {
                serviceOwned = true
                FlashForegroundService.start(
                    context, "Formatting data", "Cannot be cancelled. Keep the cable attached.", -1, SERVICE_OWNER
                )
                showWorkspaceBanner(false, "Formatting cannot be cancelled. Keep the cable attached until it finishes.")
            }
            return
        }
        val anythingRunning = isFlashingActive.value || isSideloading.value || _isGrabbingLogs.value ||
            _isSinglePartitionFlashing.value || _zipProgress.value.isExtracting || isSelectiveExtracting.value ||
            _commandRunnerState.value.status == CommandRunStatus.RUNNING
        if (!anythingRunning) return          // a stale notification must not rewrite the state of a finished run (audit D21)
        if (isFlashingActive.value) flashExecutor.cancel()
        if (isSideloading.value) cancelAdbSideload()
        if (_isGrabbingLogs.value) cancelGrabDeviceLogs()
        if (_zipProgress.value.isExtracting) cancelRomExtraction()
        if (isSelectiveExtracting.value) cancelSelectiveZipExtraction()
        cancelTerminalCommand()
        if (_isSinglePartitionFlashing.value) {
            // Cancel the job that owns the USB write. The flag is cleared by that job when the write has really ended;
            // clearing it here would claim "Cancelled" while bytes are still being written (audit D3).
            singleFlashJob?.cancel()
            _singlePartitionStatusText.value = if (isTimeout) "Stopping: service time limit reached" else "Cancelling..."
        }
        if (isTimeout) {
            flashExecutor.addLog("✗ Stopped: foreground service time budget reached")
            showWorkspaceBanner(false, "Foreground service time limit reached — transfer stopped safely.")
        }
    }

    /** Cancel for a single-partition flash (the Partition tab asks for confirmation first). */
    fun cancelSingleFlash() {
        if (!_isSinglePartitionFlashing.value) return
        // Resize & Flash runs in the executor's own job; cancelling an outer job would not stop it (G-13).
        if (flashExecutor.isExecuting) flashExecutor.cancel() else singleFlashJob?.cancel()
        _singlePartitionStatusText.value = "Cancelling..."
        flashExecutor.addLog("Cancelling the partition flash...")
    }

    fun shareLogFile() = UniLogger.shareLogFile(context)

    fun showWorkspaceBanner(isSuccess: Boolean, text: String) {
        _workspaceBanner.value = WorkspaceBannerState(
            visible = true,
            isSuccess = isSuccess,
            text = text.ifBlank { if (isSuccess) "Completed" else "Operation failed" }
        )
    }

    fun dismissWorkspaceBanner() {
        _workspaceBanner.update { it.copy(visible = false) }
    }

    fun scanDevices(force: Boolean = false) {
        usbManager.scanForConnectedDevices(userTriggered = force)
        if (force) UsbHub.refreshLockState()
    }

    fun handleUsbDeviceAttached(device: UsbDevice) {
        usbManager.onDeviceAttached(device)
    }

    fun toggleLogExpanded() {
        _isLogExpanded.value = !_isLogExpanded.value
    }

    fun setRomWizardStep(step: RomWizardStep) {
        _romWizardStep.value = step
    }

    fun setWipeDataEnabled(enabled: Boolean) {
        _wipeDataEnabled.value = enabled
        rebuildActiveTasks()
    }

    fun setDisableVbmetaVerity(disabled: Boolean) {
        _disableVbmetaVerity.value = disabled
        if (basePartitionImages.isNotEmpty() || baseScriptTasks != null) rebuildActiveTasks()
    }

    fun resetFlashStateToWizard() {
        flashExecutor.resetProgress()
        _romWizardStep.value = RomWizardStep.SUMMARY
        onDeviceIdentityChanged()   // a change seen while the result was on screen is applied now
    }

    private fun resetWizardForNewRom() {
        _resizeRomImages.value = true
        excludedPartitionStems.value = emptySet()
        unknownPartitionImages.value = emptyList()
        _useProvidedScript.value = true
        _romWizardStep.value = RomWizardStep.BOOT_SELECTION
        slotChosenByUser = false
        _selectedRomSlot.value = deviceSlot() ?: "a"
        _rebootAfterFlash.value = true
        _postFlashRebootTarget.value = "system"
        _wipeDataEnabled.value = false
        _disableVbmetaVerity.value = false
    }

    fun setPostFlashRebootOption(enabled: Boolean, target: String = _postFlashRebootTarget.value) {
        _rebootAfterFlash.value = enabled
        _postFlashRebootTarget.value = when (target) {
            "system", "recovery", "bootloader" -> target
            else -> "system"
        }
        if (basePartitionImages.isNotEmpty() || baseScriptTasks != null) rebuildActiveTasks()
    }

    private fun deviceSlot(): String? = deviceInfo.value?.currentSlot?.trim()?.lowercase()?.removePrefix("_")
        ?.takeIf { it == "a" || it == "b" }

    private fun scriptSlot(): String? = baseScriptTasks?.takeIf { _useProvidedScript.value }
        ?.lastOrNull { it.type == TaskType.SET_ACTIVE }?.slot?.takeIf { it == "a" || it == "b" }

    /** Until the user picks one, the slot is the script's own, or else the phone's current slot (G-04/G-05). */
    private fun applyDefaultSlot() {
        if (!slotChosenByUser) _selectedRomSlot.value = scriptSlot() ?: deviceSlot() ?: "a"
    }

    /** A connected or swapped phone changes the default slot and the product check. Never under a running operation. */
    private fun onDeviceIdentityChanged() {
        if (UsbHub.isBusy.value || _isLoadingRom.value || flashExecutor.progressFlow.value.state != FlashExecutionState.IDLE) return
        applyDefaultSlot()
        if (basePartitionImages.isNotEmpty() || baseScriptTasks != null) rebuildActiveTasks()
    }

    /** The slot the plan would activate when that is not the slot the phone runs from now; needs a confirmation. */
    fun slotSwitchTarget(tasks: List<FlashTask>): String? {
        val current = deviceSlot() ?: return null
        return tasks.lastOrNull { it.type == TaskType.SET_ACTIVE }?.slot?.lowercase()?.takeIf { it != current }
    }

    fun setSelectedRomSlot(slot: String) {
        slotChosenByUser = true
        _selectedRomSlot.value = slot
        if (basePartitionImages.isNotEmpty() || baseScriptTasks != null) rebuildActiveTasks()
    }

    fun isXiaomiTargetConnected(): Boolean = UsbHub.miDeviceState.value.vendorId == UsbHub.XIAOMI_VENDOR_ID

    fun getSuggestedPartitionTargets(): List<String> {
        val defaults = listOf(
            "super_empty", "lk", "boot", "init_boot", "vendor_boot", "dtbo",
            "vbmeta", "vbmeta_system", "vbmeta_vendor", "preloader", "logo",
            "modem", "tee", "scp", "sspm", "spmfw", "gz", "dpm", "mcupm",
            "mcf_ota", "apusys", "ccu", "gpueb", "vcp", "pi_img",
            "connsys_bt", "connsys_gnss", "connsys_wifi",
            "odm_dlkm", "odm", "vendor_dlkm", "product", "vendor",
            "system_dlkm", "system_ext", "system", "super", "recovery"
        )
        val loadedStems = mutableListOf<String>()
        for (img in basePartitionImages) {
            if (img.stem.isNotBlank()) loadedStems.add(img.stem)
        }
        for (task in _parsedTasks.value) {
            if (task.type == TaskType.FLASH && !FlashScriptParser.isWipeSuperTask(task)) {
                val stem = FlashScriptParser.normalizePartitionStem(task.partition)
                if (stem.isNotBlank() && ':' !in stem) loadedStems.add(stem)
            }
        }
        return (loadedStems + defaults).distinct()
    }

    // ---- ROM Overrides & Task Builder ----

    fun addOrReplacePartitionFiles(uris: List<Uri>) {
        if (uris.isEmpty() || !overridesMayChange()) return
        val generation = romGeneration
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            overrideMutex.withLock {
                val selected = uris.map { uri ->
                    val name = resolveFileNameAndSize(uri).first.substringAfterLast('/').substringAfterLast('\\')
                    val safeName = name.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "unknown.img"
                    PendingPartitionImage(uri, safeName, FlashScriptParser.normalizePartitionStem(safeName))
                }
                val (images, others) = selected.partition { isImageName(it.fileName) }
                if (others.isNotEmpty()) {
                    showWorkspaceBanner(false, "Not an image file, not added: ${others.joinToString { it.fileName }}")
                }
                val (known, unknown) = images.partition { isKnownPartitionStem(it.suggestedStem) }
                installOverrides(known.map { Triple(it, it.suggestedStem, partitionSlot(it.fileName.substringBeforeLast('.'))) }, generation)
                withContext(Dispatchers.Main) {
                    if (generation == romGeneration) unknownPartitionImages.update { it + unknown }
                }
            }
        }
    }

    /** "boot_b" replaces slot B's image only; "xbl_ab" means both slots, like no suffix. */
    private fun targetOf(chosen: String): Pair<String, String?> =
        FlashScriptParser.normalizePartitionStem(chosen) to partitionSlot(chosen.trim())

    fun finishUnknownPartitionOverride(candidate: PendingPartitionImage, newTarget: String?) {
        if (isFlashingActive.value || UsbHub.isBusy.value) return
        val chosen = newTarget?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_]+")) }?.lowercase()
        if (newTarget != null && chosen == null) return
        val generation = romGeneration
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            overrideMutex.withLock {
                if (unknownPartitionImages.value.firstOrNull() != candidate) return@withLock
                unknownPartitionImages.update { it.drop(1) }
                if (chosen != null) {
                    val (stem, slot) = targetOf(chosen)
                    installOverrides(listOf(Triple(candidate, stem, slot)), generation)
                }
            }
        }
    }

    private fun isKnownPartitionStem(stem: String): Boolean =
        FlashScriptParser.isKnownLogicalName(stem) || stem.startsWith("vbmeta_") ||
            stem in getSuggestedPartitionTargets() || stem in CommandPolicy.CRITICAL_PARTITIONS ||
            stem in setOf("xbl_ramdump", "aop", "aop_config", "cam_vpu1", "cam_vpu2", "cam_vpu3",
                "multiimgoem", "spunvm", "storsec", "cpucp", "audio_dsp", "md1img", "shrm",
                "imagefv", "featenabler", "uefisecapp", "qupfw", "hyp", "tz", "devcfg")

    /** Copies the chosen files on the calling IO thread, then publishes them on Main if the ROM is still the same. */
    private suspend fun installOverrides(selected: List<Triple<PendingPartitionImage, String, String?>>, generation: Int) {
        if (selected.isEmpty()) return
        val overrideDir = File(context.cacheDir, "custom_overrides").apply { mkdirs() }
        val copied = mutableListOf<PartitionFileOverride>()
        for ((candidate, targetStem, slot) in selected) {
            if (!targetStem.matches(Regex("[A-Za-z0-9_]+"))) continue
            val id = UUID.randomUUID().toString()
            val destination = File(overrideDir, "${id.take(8)}_${candidate.fileName}")
            try {
                context.contentResolver.openInputStream(candidate.uri)?.use { input ->
                    destination.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
                }
                require(destination.length() > 0L) { "Cannot read ${candidate.fileName}" }
                copied.add(PartitionFileOverride(id, targetStem, candidate.fileName,
                    destination.length(), destination, Uri.fromFile(destination), slot))
            } catch (e: Exception) {
                destination.delete()
                flashExecutor.addLog("✗ File override error: ${e.message}")
            }
        }
        if (copied.isEmpty()) return
        withContext(Dispatchers.Main) {
            if (generation != romGeneration) {
                copied.forEach { it.cachedFile.delete() }   // the ROM these were picked for is gone (G-01)
                return@withContext
            }
            val current = _partitionOverrides.value.toMutableList()
            for (item in copied) {
                // A new file for a partition replaces the old one; one slot's file leaves the other slot's alone.
                val replaced = current.filter { it.targetStem == item.targetStem && (item.slot == null || it.slot == item.slot) }
                replaced.forEach { it.cachedFile.delete() }
                current.removeAll(replaced.toSet())
                current.add(item)
            }
            _partitionOverrides.value = current
            syncOverridesToMap()
            rebuildActiveTasks()
        }
    }

    /** Replacement files may only change while nothing reads them: a flash resolves its images from these (audit B12/D27). */
    private fun overridesMayChange(): Boolean {
        if (isFlashingActive.value || UsbHub.isBusy.value || _isSinglePartitionFlashing.value ||
            _zipProgress.value.isExtracting || _isLoadingRom.value
        ) {
            showWorkspaceBanner(false, "Wait for the running operation to finish before changing replacement files.")
            return false
        }
        return true
    }

    fun remapPartitionOverride(overrideId: String, newTargetStem: String) {
        val (cleanStem, slot) = targetOf(newTargetStem)
        if (cleanStem.isBlank() || !overridesMayChange()) return
        val current = _partitionOverrides.value.toMutableList()
        val target = current.firstOrNull { it.id == overrideId } ?: return
        val replaced = current.filter { it.id != overrideId && it.targetStem == cleanStem && (slot == null || it.slot == slot) }
        replaced.forEach { runCatching { it.cachedFile.delete() } }
        current.removeAll(replaced.toSet())
        current[current.indexOf(target)] = target.copy(targetStem = cleanStem, slot = slot)
        publishOverrides(current)
    }

    fun removePartitionOverride(overrideId: String) {
        if (!overridesMayChange()) return
        val removed = _partitionOverrides.value.firstOrNull { it.id == overrideId } ?: return
        runCatching { removed.cachedFile.delete() }
        publishOverrides(_partitionOverrides.value.filterNot { it.id == overrideId })
    }

    fun clearPartitionOverrides() {
        if (!overridesMayChange()) return
        _partitionOverrides.value.forEach { runCatching { it.cachedFile.delete() } }
        publishOverrides(emptyList())
    }

    private fun publishOverrides(overrides: List<PartitionFileOverride>) {
        _partitionOverrides.value = overrides
        syncOverridesToMap()
        rebuildActiveTasks()
    }

    /** The executor's name lookup: the ROM's own files, with the replacement files on top. No file is copied or moved. */
    private fun syncOverridesToMap() {
        activeFileMap.clear()
        activeFileMap.putAll(baseFileMap)

        for (ov in _partitionOverrides.value) {
            val stem = ov.targetStem
            val slot = ov.slot
            val keys = buildList {
                val names = if (slot == null) listOf(stem, "${stem}_a", "${stem}_b") else listOf("${stem}_$slot")
                for (name in names) {
                    add(name)
                    IMAGE_EXTENSIONS.forEach { add("$name.$it") }
                }
                // Its own file name too, unless that would also answer for the slot it does not replace.
                if (slot == null || partitionSlot(ov.fileName.substringBeforeLast('.')) == slot) {
                    add(ov.fileName); add(ov.fileName.lowercase())
                }
                if (stem == "preloader") { add("preloader_raw"); add("preloader_raw.img") }
            }
            keys.forEach { k -> activeFileMap[k] = ov.uri }
        }

        flashExecutor.setFileMap(activeFileMap)
    }

    private fun buildEffectiveImages(): Pair<List<PartitionImageSource>, Set<String>> {
        val overrides = _partitionOverrides.value
        val overrideStems = overrides.map { it.targetStem }.toSet()
        val filteredBase = basePartitionImages.filterNot { base ->
            val baseSlot = partitionSlot(base.name.substringBeforeLast('.'))
            overrides.any { it.targetStem == base.stem && (it.slot == null || it.slot == baseSlot) }
        }
        val overrideImages = overrides.map { ov ->
            PartitionImageSource(ov.fileName, ov.uri, ov.fileSize, stemOverride = ov.targetLabel)
        }
        return (filteredBase + overrideImages) to overrideStems
    }

    private fun rebuildActiveTasks(loadLogLabel: String? = null) {
        val (effectiveImages, overrideStems) = buildEffectiveImages()
        val excluded = excludedPartitionStems.value
        val scriptBase = baseScriptTasks
        _scriptCapabilities.value = if (scriptBase == null) FlashScriptParser.ScriptCapabilities()
            else FlashScriptParser.detectScriptCapabilities(scriptBase, rawRomScript)
        _hasProvidedScript.value = scriptBase != null
        _slotOptions.value = when {
            scriptBase == null || !_useProvidedScript.value -> listOf("a", "b", "both")
            FlashScriptParser.retargetSlot(scriptBase, "a") != null -> listOf("a", "b")
            else -> emptyList()   // the script decides the slot; the app cannot move it safely (G-04)
        }
        _planNotes.value = emptyList()

        fun publishInventory(planned: List<FlashTask>) {
            _extractedPartitions.value = RomZipExtractor.buildExtractedPartitionInventory(
                images = effectiveImages,
                plannedTasks = planned,
                customOverrideStems = overrideStems,
                excludedStems = excluded
            )
        }

        fun blocked(reason: String) {
            publishPlan(emptyList(), loadLogLabel)
            _resizePlanError.value = reason
            publishInventory(emptyList())
        }

        val expectedProduct = scriptExpectedProduct
        val connectedProduct = deviceInfo.value?.productName?.trim().orEmpty()
        if (!expectedProduct.isNullOrBlank() &&
            connectedProduct.isNotBlank() &&
            !connectedProduct.equals("Unknown", ignoreCase = true) &&
            !connectedProduct.equals(expectedProduct, ignoreCase = true)
        ) {
            blocked("Script requires device '$expectedProduct', connected device is '$connectedProduct'")
            return
        }

        if (scriptBase != null && _useProvidedScript.value) {
            if (scriptBlockingIssues.isNotEmpty()) {
                blocked(scriptBlockingIssues.first())
                return
            }
            val optionsApplied = applyUserOptionsToScriptTasks(scriptBase)
            val finalTasks = FlashScriptParser.applyVbmetaVerityOption(optionsApplied.filterNot {
                it.type == TaskType.FLASH && !FlashScriptParser.isWipeSuperTask(it) &&
                    FlashScriptParser.normalizePartitionStem(it.partition.ifBlank { it.fileName }) in excluded
            }, _disableVbmetaVerity.value)
            val slotMismatch = findScriptSlotMismatch(finalTasks)
            if (slotMismatch != null) {
                blocked(slotMismatch)
                return
            }
            _planNotes.value = superWipeNotes(finalTasks, excluded)
            publishPlan(finalTasks, loadLogLabel)
            _hasVbmetaPartition.value = computeHasVbmetaPartition(effectiveImages, finalTasks)
            publishInventory(finalTasks)
            return
        }

        if (basePartitionImages.isNotEmpty()) {
            val included = effectiveImages.filterNot { it.stem in excluded }
            val generated = try {
                RomZipExtractor.generateSequenceFromImages(
                    images = included,
                    targetSlot = _selectedRomSlot.value,
                    wipeSuper = effectiveImages.any { it.stem == "super_empty" },
                    wipeData = _wipeDataEnabled.value,
                    rebootAfterFlash = _rebootAfterFlash.value,
                    rebootTarget = _postFlashRebootTarget.value,
                    switchSlot = slotChosenByUser
                )
            } catch (e: IllegalArgumentException) {
                _hasVbmetaPartition.value = computeHasVbmetaPartition(effectiveImages, emptyList())
                blocked(e.message ?: "Slot mismatch in ROM images")
                return
            }
            val finalTasks = FlashScriptParser.applyVbmetaVerityOption(generated, _disableVbmetaVerity.value)
            _planNotes.value = skippedImageNotes(included, finalTasks) + superWipeNotes(finalTasks, excluded)
            publishPlan(finalTasks, loadLogLabel)
            _hasVbmetaPartition.value = computeHasVbmetaPartition(effectiveImages, finalTasks)
            publishInventory(finalTasks)
            return
        }

        publishPlan(emptyList(), loadLogLabel)
        _extractedPartitions.value = emptyList()
        _uniquePartitionCount.value = 0
        _hasVbmetaPartition.value = false
    }

    private fun skippedImageNotes(images: List<PartitionImageSource>, tasks: List<FlashTask>): List<String> {
        val skipped = images.mapNotNull { image ->
            RomZipExtractor.generationSkipReason(image.stem, image.stemOverride != null, _wipeDataEnabled.value)
                ?.let { reason -> reason to image.name }
        }.groupBy({ it.first }, { it.second })
            .map { (reason, names) -> "Not flashed: ${names.joinToString()} - $reason." }
        val unusedSuperEmpty = images.any { it.stem == "super_empty" } &&
            tasks.none { it.type == TaskType.FLASH && it.partition == "super" }
        return if (!unusedSuperEmpty) skipped
        else skipped + "super_empty is not used: there is no logical partition image to write after the wipe."
    }

    private fun superWipeNotes(tasks: List<FlashTask>, excluded: Set<String>): List<String> {
        val emptied = excluded.filter(FlashExecutor::isLogicalPartitionTarget)
        return if (emptied.isEmpty() || tasks.none { FlashScriptParser.isWipeSuperTask(it) }) emptyList()
        else listOf("The plan wipes super first, so the skipped ${emptied.sorted().joinToString()} will be left empty.")
    }

    private fun findScriptSlotMismatch(tasks: List<FlashTask>): String? = findScriptSlotMismatchError(tasks)

    private fun computeHasVbmetaPartition(images: List<PartitionImageSource>, tasks: List<FlashTask>): Boolean {
        return images.any { it.stem == "vbmeta" || it.stem.startsWith("vbmeta_") } ||
            tasks.any { t ->
                t.type == TaskType.FLASH &&
                    FlashScriptParser.normalizePartitionStem(t.partition.ifBlank { t.fileName }).let {
                        it == "vbmeta" || it.startsWith("vbmeta_")
                    }
            }
    }

    private fun applyUserOptionsToScriptTasks(baseTasks: List<FlashTask>): List<FlashTask> {
        val mutable = baseTasks.map {
            it.copy(status = TaskStatus.PENDING, errorMessage = null, durationMs = 0L)
        }.toMutableList()

        while (mutable.isNotEmpty()) {
            val last = mutable.last()
            val isTrailingReboot = when (last.type) {
                TaskType.REBOOT, TaskType.REBOOT_RECOVERY -> true
                TaskType.REBOOT_BOOTLOADER -> mutable.size > 1 && mutable.dropLast(1).any { prev ->
                    prev.type in setOf(TaskType.FLASH, TaskType.ERASE, TaskType.SET_ACTIVE, TaskType.WIPE)
                }
                else -> false
            }
            if (isTrailingReboot) mutable.removeAt(mutable.lastIndex) else break
        }

        val scriptOwnsSlot = _scriptCapabilities.value.hidesFourWayWizard
        // The script runs on its own slot unless the user tapped the toggle; then its writes move there too (G-04).
        val chosenSlot = _selectedRomSlot.value.takeIf { slotChosenByUser }
        val retargeted = chosenSlot?.let { FlashScriptParser.retargetSlot(mutable, it) }
        if (retargeted != null) {
            mutable.clear()
            mutable.addAll(retargeted)
        }
        val activeLogicalSlot = chosenSlot.takeIf { retargeted != null }
            ?: baseTasks.lastOrNull { it.type == TaskType.SET_ACTIVE }?.slot?.takeIf { it == "a" || it == "b" }
            ?: if (_selectedRomSlot.value.equals("b", true)) "b" else "a"
        val logicalSlotsByStem = mutableMapOf<String, MutableSet<String>>()
        for (t in mutable) {
            if (t.type == TaskType.FLASH && !FlashScriptParser.isWipeSuperTask(t) &&
                (t.phase == FlashingPhase.LOGICAL_DYNAMIC || FlashExecutor.isLogicalPartitionTarget(t.partition))
            ) {
                val pLow = t.partition.lowercase()
                val slotSuffix = when {
                    pLow.endsWith("_a") -> "a"
                    pLow.endsWith("_b") -> "b"
                    else -> null
                }
                if (slotSuffix != null) {
                    logicalSlotsByStem.getOrPut(pLow.removeSuffix("_a").removeSuffix("_b")) { mutableSetOf() }.add(slotSuffix)
                }
            }
        }
        mutable.removeAll { t ->
            if (t.type != TaskType.FLASH || FlashScriptParser.isWipeSuperTask(t)) return@removeAll false
            if (t.phase != FlashingPhase.LOGICAL_DYNAMIC && !FlashExecutor.isLogicalPartitionTarget(t.partition)) return@removeAll false
            val pLow = t.partition.lowercase()
            val stem = pLow.removeSuffix("_a").removeSuffix("_b")
            val present = logicalSlotsByStem[stem]
            !scriptOwnsSlot && present != null && present.size > 1 && !pLow.endsWith("_$activeLogicalSlot")
        }
        val overrides = _partitionOverrides.value
        val superOverride = overrides.firstOrNull { it.targetStem == "super_empty" }
        val superFromRom = basePartitionImages.firstOrNull { it.stem == "super_empty" }
        val superFromMap = baseFileMap["super_empty.img"] ?: baseFileMap["super_empty"]
        val hasSuperEmptyAvailable = superOverride != null || superFromRom != null || superFromMap != null
        val hasMonolithicSuperFlash = mutable.any {
            it.type == TaskType.FLASH && it.partition.equals("super", true) && !FlashScriptParser.isWipeSuperTask(it)
        }

        if (hasSuperEmptyAvailable && !hasMonolithicSuperFlash) {
            val effectiveFileName = superOverride?.fileName ?: superFromRom?.name ?: "super_empty.img"
            val effectiveUri = superOverride?.uri ?: superFromRom?.uri ?: superFromMap
            val effectiveSize = superOverride?.fileSize ?: superFromRom?.size ?: 0L
            var replacedSuperWipe = false
            for (i in mutable.indices) {
                if (FlashScriptParser.isWipeSuperTask(mutable[i])) {
                    replacedSuperWipe = true
                    mutable[i] = mutable[i].withImage(effectiveFileName, effectiveUri, effectiveSize)
                }
            }
            if (!replacedSuperWipe && superOverride != null) {
                val rfIdx = mutable.indexOfFirst { it.type == TaskType.REBOOT_FASTBOOT }
                val flIdx = mutable.indexOfFirst { it.type == TaskType.FLASH && FlashExecutor.isLogicalPartitionTarget(it.partition) }
                val insertIdx = if (rfIdx >= 0) rfIdx + 1 else if (flIdx >= 0) flIdx else mutable.size
                mutable.add(
                    insertIdx,
                    FlashTask(
                        id = 0,
                        type = TaskType.FLASH,
                        rawCommandLine = "fastboot wipe-super $effectiveFileName",
                        partition = "super",
                        fileName = effectiveFileName,
                        fileUri = effectiveUri,
                        fileSize = effectiveSize,
                        phase = FlashingPhase.LOGICAL_DYNAMIC,
                        isFilePresent = true
                    )
                )
            }
        }

        val slotsToFlash = when (_selectedRomSlot.value.lowercase()) {
            "both" -> listOf("a", "b")
            "b" -> listOf("b")
            else -> listOf("a")
        }
        for (ov in overrides) {
            if (ov.targetStem == "super_empty") continue
            val stem = ov.targetStem
            // A file named boot_b.img only replaces slot B's step; it must not overwrite slot A as well (audit B14).
            val overrideSlot = ov.slot
            var replacedExisting = false
            for (i in mutable.indices) {
                val t = mutable[i]
                val taskSlot = partitionSlot(t.partition)
                if (t.type == TaskType.FLASH && !FlashScriptParser.isWipeSuperTask(t) &&
                    FlashScriptParser.normalizePartitionStem(t.partition) == stem &&
                    (overrideSlot == null || taskSlot == null || taskSlot == overrideSlot)
                ) {
                    replacedExisting = true
                    mutable[i] = t.withImage(ov.fileName, ov.uri, ov.fileSize)
                }
            }
            if (!replacedExisting && mutable.any { it.type == TaskType.FLASH }) {
                val isLogical = FlashExecutor.isLogicalPartitionTarget(stem) || stem == "super"
                if (stem == "super") {
                    val pos = mutable.indexOfFirst { it.type == TaskType.REBOOT_FASTBOOT }.let { if (it >= 0) it + 1 else mutable.size }
                    mutable.add(
                        pos,
                        FlashTask(0, TaskType.FLASH, "fastboot flash super ${ov.fileName}", "super", ov.fileName, ov.uri, ov.fileSize, phase = FlashingPhase.LOGICAL_DYNAMIC, isFilePresent = true)
                    )
                } else if (isLogical) {
                    val targetPart = "${stem}_${overrideSlot ?: activeLogicalSlot}"
                    val pos = mutable.indexOfFirst { it.type == TaskType.SET_ACTIVE && it.phase == FlashingPhase.FINALIZATION }.let { if (it >= 0) it else mutable.size }
                    mutable.add(
                        pos,
                        FlashTask(0, TaskType.FLASH, "fastboot flash $targetPart ${ov.fileName}", targetPart, ov.fileName, ov.uri, ov.fileSize, phase = FlashingPhase.LOGICAL_DYNAMIC, isFilePresent = true)
                    )
                } else {
                    val targets = when {
                        stem in RomZipExtractor.UNSLOTTED_STEMS -> listOf(stem)   // `userdata_a` does not exist (G-25)
                        stem == "preloader" -> listOf("preloader_a")
                        overrideSlot != null -> listOf("${stem}_$overrideSlot")
                        else -> slotsToFlash.map { "${stem}_$it" }
                    }
                    val pos = mutable.indexOfFirst { it.type == TaskType.REBOOT_FASTBOOT }
                        .let { if (it >= 0) it else mutable.indexOfFirst { t -> t.type == TaskType.FLASH && t.phase != FlashingPhase.FIRMWARE_BOOTLOADER } }
                        .let { if (it >= 0) it else mutable.size }
                    val newTasks = targets.map { target ->
                        FlashTask(0, TaskType.FLASH, "fastboot flash $target ${ov.fileName}", target, ov.fileName, ov.uri, ov.fileSize, phase = FlashingPhase.FIRMWARE_BOOTLOADER, isFilePresent = true)
                    }
                    mutable.addAll(pos, newTasks)
                }
            }
        }

        if (_wipeDataEnabled.value && !_scriptCapabilities.value.hasFormatCommand) {
            mutable.add(FlashTask(0, TaskType.WIPE, "fastboot -w", phase = FlashingPhase.FINALIZATION))
        }
        if (_rebootAfterFlash.value) {
            mutable.add(buildPostFlashRebootTask(0, _postFlashRebootTarget.value))
        }

        return mutable.mapIndexed { idx, t -> t.copy(id = idx + 1) }
    }

    /** @param deleteExtractedFiles also removes the unpacked images from app storage (Android/data/.../uni_extracted_rom). */
    fun clearLoadedRom(deleteExtractedFiles: Boolean = false) {
        resetLoadedRom()
        _zipProgress.value = ZipExtractionProgress()
        // Deleting gigabytes must not block the UI thread; a following extraction waits for this job (audit D11).
        if (deleteExtractedFiles) {
            cleanupJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
                RomZipExtractor.cleanupExtractedDirectory(context)
                refreshExtractedStorage()
            }
        }
        refreshExtractedStorage()
    }

    /**
     * Drops everything that belongs to the loaded ROM, including its replacement files and script state. Unload and
     * every loader go through here, so nothing of one ROM can reach the next (G-01/G-10). Main thread.
     */
    private fun resetLoadedRom() {
        romGeneration++
        romLoadJob?.cancel()
        _isLoadingRom.value = false
        _loadedScriptName.value = ""
        _loadedSourceKind.value = ""
        basePartitionImages = emptyList()
        baseScriptTasks = null
        rawRomScript = ""
        scriptBlockingIssues = emptyList()
        scriptExpectedProduct = null
        _scriptCapabilities.value = FlashScriptParser.ScriptCapabilities()
        _hasProvidedScript.value = false
        _slotOptions.value = listOf("a", "b", "both")
        _planNotes.value = emptyList()
        baseFileMap.clear()
        _partitionOverrides.value = emptyList()
        File(context.cacheDir, "custom_overrides").deleteRecursively()
        flashExecutor.extractedImageDir = null
        syncOverridesToMap()
        resetWizardForNewRom()
        publishPlan(emptyList())
        _extractedPartitions.value = emptyList()
        _uniquePartitionCount.value = 0
        _hasVbmetaPartition.value = false
        flashExecutor.clearStagedResizeFiles()
        flashExecutor.resetProgress()
    }

    /**
     * "Clean up" button: frees the unpacked ROM and any temporary images. A ROM that was unpacked from an archive
     * is unloaded too, because its files are gone.
     */
    fun cleanExtractedFiles() {
        if (_zipProgress.value.isExtracting || isFlashingActive.value || isSelectiveExtracting.value || temporaryImagesInUse()) return
        if (_loadedSourceKind.value == "archive") clearLoadedRom(deleteExtractedFiles = true)
        deleteTemporaryImages()
        cleanupJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            RomZipExtractor.cleanupExtractedDirectory(context)
            flashExecutor.addLog("✓ Extracted files cleaned up")
            refreshExtractedStorage()
        }
    }

    /** Deletes images extracted with "save to storage" off, and unloads them from the single-image flasher. */
    /** A single-partition flash reads its image again for every slice, so nothing is deleted under it (G-27). */
    private fun temporaryImagesInUse(): Boolean {
        if (!UsbHub.isBusy.value && !_isSinglePartitionFlashing.value) return false
        showWorkspaceBanner(false, "Wait for the running operation to finish before deleting files.")
        return true
    }

    fun deleteTemporaryImages() {
        if (temporaryImagesInUse()) return
        val tempRoot = RomZipExtractor.temporaryImagesDir(context)
        val selected = _singleSelectedFileUri.value
        if (selected != null && selected.scheme == "file" &&
            selected.path?.let { File(it).canonicalPath.startsWith(tempRoot.canonicalPath + File.separator) } == true
        ) {
            _singleSelectedFileUri.value = null
            _singleSelectedFileName.value = ""
            _singleSelectedFileSize.value = 0L
        }
        if (_lastSelectiveExtractResult.value?.destinationDisplayPath == RomZipExtractor.TEMPORARY_DESTINATION_LABEL) {
            _lastSelectiveExtractResult.value = null
        }
        cleanupJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            RomZipExtractor.deleteTemporaryImages(context)
            refreshExtractedStorage()
        }
    }

    // ---- ROM Loaders ----

    /** Unloads the current ROM before another one is read. False (with a banner) while something still uses it. */
    private fun beginRomLoad(): Boolean {
        if (!canStartRomLoad()) return false
        resetLoadedRom()   // also cancels a folder load that is still running
        return true
    }

    fun extractAndFlashZip(zipUri: Uri) {
        if (!beginRomLoad()) return
        val generation = romGeneration
        _isLogExpanded.value = true
        _zipProgress.value = ZipExtractionProgress(isExtracting = true, statusMessage = "Reading ROM package...")
        romExtractJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
          try {
            cleanupJob?.join()
            val fileName = resolveFileNameAndSize(zipUri).first

            val result = RomZipExtractor.extractRomZip(
                context = context,
                zipUri = zipUri,
                archiveName = fileName,
                onLog = { line -> flashExecutor.addLog(line) }
            ) { progress ->
                _zipProgress.value = progress
            }

            if (result.success) {
                val script = result.detectedScriptFile
                val content = script?.readText().orEmpty()
                val parsed = script?.let { FlashScriptParser.parseScriptDetailed(content) }
                val images = result.extractedImages.map { PartitionImageSource(it.name, Uri.fromFile(it), it.length()) }
                withContext(Dispatchers.Main) {
                    ensureActive()
                    if (generation != romGeneration) return@withContext
                    applyLoadedRom(
                        sourceKind = "archive",
                        label = fileName,
                        title = if (script != null) "${script.name} (from $fileName)" else "ROM archive: $fileName",
                        fileMap = result.fileMap,
                        images = images,
                        script = parsed,
                        scriptText = content,
                        extractedDir = result.extractedDir
                    )
                    _zipProgress.value = ZipExtractionProgress()
                }
            } else {
                _zipProgress.value = ZipExtractionProgress()
                flashExecutor.addLog("✗ Extraction failed: ${result.errorMessage}")
                showWorkspaceBanner(false, result.errorMessage ?: "ROM extraction failed")
            }
          } catch (e: CancellationException) {
            // Cancel: whatever was unpacked so far is removed, so no half-extracted ROM is left behind.
            RomZipExtractor.cleanupExtractedDirectory(context)
            flashExecutor.addLog("✗ ROM extraction cancelled - partial files removed")
            showWorkspaceBanner(false, "ROM extraction cancelled")
            throw e
          } finally {
            if (_zipProgress.value.isExtracting) _zipProgress.value = ZipExtractionProgress()
            refreshExtractedStorage()
          }
        }
        // A cancel that lands before the coroutine starts skips its finally block; never leave the screen stuck (audit D28).
        romExtractJob?.invokeOnCompletion {
            if (_zipProgress.value.isExtracting) _zipProgress.value = ZipExtractionProgress()
        }
    }

    /** Cancel button of the ROM unpack panel. The job's cleanup runs before a new ROM can be picked. */
    fun cancelRomExtraction() {
        val job = romExtractJob ?: return
        if (!_zipProgress.value.isExtracting) return
        _zipProgress.update { it.copy(statusMessage = "Cancelling…") }
        job.cancel()
    }

    fun loadRomZipFile(file: File) {
        if (!file.exists() || !file.isFile) {
            flashExecutor.addLog("✗ Invalid ROM archive selected")
            return
        }
        extractAndFlashZip(Uri.fromFile(file))
    }

    /** A file picked in the built-in browser: an archive is unpacked, a loose image or script is loaded as it is (G-30). */
    fun openRomFile(file: File) {
        val parent = file.parentFile
        when {
            isScriptName(file.name) && parent != null -> loadRomFromDirectory(parent, preferredScript = file.name)
            isLooseRomFile(file.name) -> loadRomFromUris(listOf(Uri.fromFile(file)))
            else -> loadRomZipFile(file)
        }
    }

    /** What the system file picker returned: one ROM archive, or several images and scripts. */
    fun openRomDocuments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            val names = uris.map { resolveFileNameAndSize(it).first }
            withContext(Dispatchers.Main) {
                when {
                    uris.size == 1 && !isLooseRomFile(names.first()) -> extractAndFlashZip(uris.first())
                    names.all(::isLooseRomFile) -> loadRomFromUris(uris)
                    else -> showWorkspaceBanner(false, "Pick one ROM archive, or several .img files and flash scripts.")
                }
            }
        }
    }

    private class ScannedRom(val label: String, val files: List<ScannedRomFile<Uri>>)

    fun loadRomFolder(uri: Uri) {
        launchRomScan("Error indexing folder") {
            val folder = DocumentFile.fromTreeUri(context, uri)
            require(folder != null && folder.isDirectory) { "Invalid ROM folder selected" }
            val files = mutableListOf<ScannedRomFile<Uri>>()
            fun scanDir(dir: DocumentFile, prefix: String) {
                for (file in dir.listFiles()) {
                    ensureActive()
                    val name = file.name ?: continue
                    if (file.isDirectory) scanDir(file, "$prefix$name/")
                    else files.add(ScannedRomFile(prefix + name, name, file.length(), file.uri))
                }
            }
            scanDir(folder, "")
            ScannedRom(folder.name ?: "Extracted ROM", files)
        }
    }

    fun loadRomFromDirectory(dir: File, preferredScript: String? = null) {
        launchRomScan("Error reading folder", preferredScript) {
            require(dir.isDirectory) { "Invalid ROM folder path" }
            val files = mutableListOf<ScannedRomFile<Uri>>()
            for (file in dir.walkTopDown()) {
                ensureActive()
                if (!file.isFile) continue
                files.add(ScannedRomFile(file.relativeTo(dir).invariantSeparatorsPath, file.name, file.length(), Uri.fromFile(file)))
            }
            ScannedRom(dir.name, files)
        }
    }

    fun loadRomFromUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        launchRomScan("Error loading files") {
            ScannedRom("Selected Files", uris.map { uri ->
                ensureActive()
                val (name, size) = resolveFileNameAndSize(uri)
                ScannedRomFile(name, name, size, uri)
            })
        }
    }

    /**
     * Reads a ROM that is not an archive. The scan and the script parsing happen on IO into locals and are swapped in on
     * Main in one step, so a slow or cancelled scan never mixes into the ROM on screen (G-10/G-11).
     */
    private fun launchRomScan(errorPrefix: String, preferredScript: String? = null, scan: CoroutineScope.() -> ScannedRom) {
        if (!beginRomLoad()) return
        val generation = romGeneration
        _isLoadingRom.value = true
        romLoadJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            try {
                val rom = scan()
                val conflict = findConflictingFiles(rom.files, ::isImageName) { first, second ->
                    openScanned(first).use { a -> openScanned(second).use { b -> sameStreamContent(a, b) { ensureActive() } } }
                }
                if (conflict != null) {
                    error("Two different files are named ${conflict.first.name}: '${conflict.first.path}' and " +
                        "'${conflict.second.path}'. Keep one of them, or select a narrower folder.")
                }
                val scripts = rom.files.filter { isScriptName(it.name) }
                val chosen = preferredScript?.let { name -> scripts.firstOrNull { it.name == name } }
                    ?: RomZipExtractor.selectBestScriptName(scripts.map { it.path })?.let { path -> scripts.firstOrNull { it.path == path } }
                val content = chosen?.let { openScanned(it.source).use { stream -> stream.bufferedReader().readText() } }.orEmpty()
                val parsed = chosen?.let { FlashScriptParser.parseScriptDetailed(content) }
                val index = FileMapIndex<Uri>()
                rom.files.forEach { index.add(it.name, it.source) }
                val fileMap = index.build()
                val images = rom.files
                    .filter { extensionOf(it.name) in setOf("img", "bin", "raw") }
                    .map { PartitionImageSource(it.name, it.source, it.size) }
                withContext(Dispatchers.Main) {
                    ensureActive()
                    if (generation != romGeneration) return@withContext
                    _isLoadingRom.value = false
                    applyLoadedRom(
                        sourceKind = "folder",
                        label = rom.label,
                        title = if (chosen != null) "${chosen.name} (from ${rom.label})" else "${rom.label} (${images.size} images)",
                        fileMap = fileMap,
                        images = images,
                        script = parsed,
                        scriptText = content,
                        extractedDir = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                flashExecutor.addLog("✗ $errorPrefix: ${e.message}")
                showWorkspaceBanner(false, e.message ?: errorPrefix)
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (generation == romGeneration) _isLoadingRom.value = false
                }
            }
        }
    }

    private fun openScanned(uri: Uri): InputStream =
        if (uri.scheme == "file") FileInputStream(checkNotNull(uri.path))
        else checkNotNull(context.contentResolver.openInputStream(uri)) { "Cannot read the selected files" }

    private fun applyLoadedRom(
        sourceKind: String,
        label: String,
        title: String,
        fileMap: Map<String, Uri>,
        images: List<PartitionImageSource>,
        script: FlashScriptParser.ScriptParseResult?,
        scriptText: String,
        extractedDir: File?
    ) {
        baseFileMap.putAll(fileMap)
        basePartitionImages = images
        rawRomScript = scriptText
        scriptBlockingIssues = script?.blockingIssues.orEmpty()
        scriptExpectedProduct = script?.expectedProduct
        // A script whose every command is blocked still counts: it must be reported, not silently replaced.
        baseScriptTasks = script?.takeIf { it.tasks.isNotEmpty() || it.blockingIssues.isNotEmpty() }?.tasks
        flashExecutor.extractedImageDir = extractedDir
        syncOverridesToMap()
        _loadedSourceKind.value = sourceKind
        _loadedScriptName.value = title
        applyDefaultSlot()
        rebuildActiveTasks(loadLogLabel = label)
    }

    private fun publishPlan(tasks: List<FlashTask>, loadLogLabel: String? = null) {
        synchronized(resizePlanLock) {
            val revision = ++resizePlanRevision
            resizePlanJob?.cancel()
            _resizePlanError.value = null
            val resizeEnabled = _resizeRomImages.value && tasks.any { imageResizeTarget(it) != null }
            _preparingResizePlan.value = resizeEnabled
            if (!resizeEnabled) {
                updateReviewedPlan(buildReviewedPlan(tasks, emptyMap(), false))
                if (loadLogLabel != null) {
                    flashExecutor.addLog("✓ Loaded $loadLogLabel (${_uniquePartitionCount.value} partitions)")
                }
                return
            }

            val files = activeFileMap.toMap()
            resizePlanJob = viewModelScope.launch(vmHandler) {
                val result = try {
                    Result.success(withContext(Dispatchers.IO) {
                        val preparing = coroutineContext
                        buildReviewedPlan(tasks, files, true) { preparing.ensureActive() }
                    })
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.failure(error)
                }
                synchronized(resizePlanLock) publishResult@{
                    if (resizePlanRevision != revision) return@publishResult
                    val reviewed = result.getOrElse { error ->
                        _resizePlanError.value = error.message ?: "Cannot determine the image resize size"
                        buildReviewedPlan(tasks, emptyMap(), false)
                    }
                    updateReviewedPlan(reviewed)
                    if (!UsbHub.isBusy.value) {
                        flashExecutor.pruneStagedResizeFiles(
                            (reviewed + _singleImageResizeReview.value?.tasks.orEmpty()).mapNotNull { it.fileUri }
                        )
                    }
                    _preparingResizePlan.value = false
                    if (loadLogLabel != null) {
                        flashExecutor.addLog("✓ Loaded $loadLogLabel (${_uniquePartitionCount.value} partitions)")
                    }
                }
            }
        }
    }

    private fun buildReviewedPlan(
        tasks: List<FlashTask>,
        files: Map<String, Uri>,
        resizeEnabled: Boolean,
        checkActive: () -> Unit = {}
    ): List<FlashTask> {
        val sizes = mutableMapOf<Uri, FlashExecutor.ImageResizeSize>()
        var plannedSlot: String? = null
        return buildList {
            for (task in tasks) {
                checkActive()
                // Snapshot cancel is visible in the existing reviewed super-wipe plan.
                if (FlashScriptParser.isWipeSuperTask(task) && task.type == TaskType.FLASH &&
                    tasks.none { CommandPolicy.normalize(it.rawCommandLine) == "snapshot-update cancel" }
                ) {
                    add(FlashTask(0, TaskType.RAW, "fastboot snapshot-update cancel",
                        partition = "super", phase = FlashingPhase.LOGICAL_DYNAMIC))
                }
                if (task.type == TaskType.SET_ACTIVE) plannedSlot = task.slot
                val target = if (resizeEnabled) imageResizeTarget(task, plannedSlot) else null
                val hasScriptResize = target != null && tasks.any {
                    it.type == TaskType.RESIZE_LOGICAL &&
                        (it.partition.equals(target, true) || it.partition.equals(task.partition, true))
                }
                val uri = if (target != null && !hasScriptResize) {
                    task.fileUri ?: files[task.fileName] ?: files[task.fileName.lowercase()]
                } else null
                if (uri == null) {
                    add(task)
                } else {
                    val size = try {
                        sizes.getOrPut(uri) { flashExecutor.readImageResizeSize(uri) }
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        throw IllegalArgumentException("${task.fileName}: ${failure.message}", failure)
                    }
                    val image = task.copy(fileUri = size.resolvedUri, fileSize = size.fileBytes)
                    val (resize, flash) = checkNotNull(reviewedImageResize(image, size.expandedBytes, plannedSlot))
                    add(resize)
                    add(flash)
                }
            }
        }.mapIndexed { index, task -> task.copy(id = index + 1) }
    }

    private fun updateReviewedPlan(reviewed: List<FlashTask>) {
        updateAnalysis(reviewed)
        _parsedTasks.value = reviewed
        _planSummary.value = FlashPlanSummary(reviewed.size, reviewed.count { it.isDestructive },
            FlashExecutor.requiresFastbootd(reviewed))
    }

    private fun updateAnalysis(tasks: List<FlashTask>) {
        _uniquePartitionCount.value = if (tasks.isEmpty()) 0 else FlashScriptParser.analyzeScript(tasks, activeFileMap).uniquePartitionsCount
    }

    private fun requireFastbootDevice(actionLabel: String): FastbootDevice? {
        val dev = usbManager.deviceFlow.value
        val mode = usbManager.modeFlow.value
        if (dev == null || !dev.isConnected || !mode.isBootloaderOrFastbootd) {
            flashExecutor.addLog("✗ $actionLabel blocked: Bootloader or FastbootD not detected")
            return null
        }
        return dev
    }

    // ---- ROM Script Flash Execution ----

    fun startFlashingScript(reviewedTasks: List<FlashTask>? = null) {
        val tasks = _parsedTasks.value
        if (tasks.isEmpty() || _zipProgress.value.isExtracting || _isLoadingRom.value ||
            _preparingResizePlan.value || _resizePlanError.value != null
        ) return
        if (tasks.any { it.type == TaskType.FLASH && !it.isFilePresent }) {
            showWorkspaceBanner(false, "Attach the missing images or review the plan before flashing.")
            return
        }
        if ((tasks.any { it.isDestructive } || slotSwitchTarget(tasks) != null) && reviewedTasks !== tasks) {
            showWorkspaceBanner(false, "Review and confirm the current destructive steps before flashing.")
            return
        }
        val confirmed = if (reviewedTasks === tasks) tasks.filter { it.isDestructive }.map { it.confirmationKey() }.toSet()
            else emptySet()
        requireFastbootDevice("Flash") ?: run {
            showWorkspaceBanner(false, "Bootloader or FastbootD not detected")
            return
        }
        productMismatch(scriptExpectedProduct, deviceInfo.value?.productName)?.let {
            showWorkspaceBanner(false, it)
            return
        }
        if (UsbHub.isBusy.value) {
            showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"})")
            return
        }
        dismissWorkspaceBanner()
        _isLogExpanded.value = true
        if (isXiaomiTargetConnected()) {
            flashExecutor.addLog("Note: Xiaomi device detected — Universal Flasher does not verify Anti-Rollback (ARB). Use Mi Flash for official Xiaomi packages.")
        }
        val wipeLabel = if (_wipeDataEnabled.value) "Clean Flash (Wipe Data)" else "Dirty Flash (Keep Data)"
        val avbLabel = if (_disableVbmetaVerity.value) "Disabled (Port ROM)" else "Default (Verified)"
        val slotLabel = planSlotLabel()
        flashExecutor.addLog("Plan: $wipeLabel • $slotLabel • dm-verity: $avbLabel")

        viewModelScope.launch(vmHandler) {
            val res = UsbHub.runExclusive("Universal ROM Flash") {
                if (_parsedTasks.value !== tasks || _preparingResizePlan.value || _resizePlanError.value != null) {
                    return@runExclusive false
                }
                val done = CompletableDeferred<Boolean>()
                flashExecutor.executeTasks(tasks, viewModelScope, confirmed) { ok -> done.complete(ok) }
                done.await()
            }
            res.onFailure {
                showWorkspaceBanner(false, it.message ?: "Another operation is running")
            }.onSuccess { success ->
                if (success) {
                    val wasArchive = _loadedSourceKind.value == "archive"
                    withContext(Dispatchers.IO) {
                        RomZipExtractor.cleanupExtractedDirectory(context)
                        File(context.cacheDir, "custom_overrides_backup").deleteRecursively()
                    }
                    // The unpacked images are gone, so the plan that points at them must go too; otherwise a second
                    // "Start" would write the first reachable images and fail half way (audit D10).
                    if (wasArchive) clearLoadedRom()
                    refreshExtractedStorage()
                    showWorkspaceBanner(true, "ROM Flashing completed ($slotLabel)" +
                        if (wasArchive) ". The unpacked files were removed - choose the ROM again to flash it once more." else "")
                } else {
                    val errTxt = flashExecutor.progressFlow.value.statusMessage.ifBlank { "ROM Flashing failed" }
                    showWorkspaceBanner(false, errTxt)
                }
            }
        }
    }

    /** The slot as the plan uses it, for logs and confirmations. */
    fun planSlotLabel(): String =
        if (_slotOptions.value.isEmpty()) "Slot set by the script" else "Slot ${_selectedRomSlot.value.uppercase()}"

    /**
     * The device the script was written for must be the device that is connected, checked again right before the first
     * write: the phone can be connected after the ROM was loaded, or swapped (audit B10). Null means "fine".
     */
    internal fun productMismatch(expected: String?, connected: String?): String? {
        if (expected.isNullOrBlank()) return null
        val actual = connected?.trim().orEmpty()
        if (actual.isBlank() || actual.equals("Unknown", true)) {
            return "This ROM is for '$expected' but the phone's product name could not be read. Reconnect it and try again."
        }
        return if (actual.equals(expected, true)) null else "This ROM is for '$expected', but the connected phone is '$actual'. Nothing was flashed."
    }

    fun pauseExecution() = flashExecutor.pause()
    fun resumeExecution() = flashExecutor.resume()
    fun cancelExecution() = flashExecutor.cancel()
    fun clearLogs() = flashExecutor.clearLogs()

    // ---- Single Partition & Selective ZIP/Payload Extraction ----

    fun setSingleSelectedFile(uri: Uri) {
        if (_isSinglePartitionFlashing.value) return
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            val (name, size) = resolveFileNameAndSize(uri)
            withContext(Dispatchers.Main) {
                // Publish the file and its target together, so the Flash button never sees one without the other.
                _singleSelectedFileUri.value = uri
                _singleSelectedFileName.value = name
                _singleSelectedFileSize.value = size
                // A target the user picked stays; otherwise only a name that clearly says a partition sets one (G-38).
                if (!targetChosenByUser) _singlePartitionName.value = guessSingleTarget(name).orEmpty()
                if (!_singlePartitionName.value.startsWith("vbmeta")) _singleDisableVerity.value = false
            }
        }
    }

    private fun guessSingleTarget(fileName: String): String? =
        FlashScriptParser.guessPartition(fileName, getSuggestedPartitionTargets() + CommandPolicy.CRITICAL_PARTITIONS)

    fun setSinglePartitionTarget(stem: String) {
        val clean = FlashScriptParser.normalizePartitionStem(stem)
        val typed = stem.trim().lowercase()
        // An explicit slot is kept for every partition: dropping it would write the active slot instead (G-07).
        val suffix = listOf("_ab", "_a", "_b").firstOrNull { typed.endsWith(it) }
        _singlePartitionName.value = if (suffix != null && clean != "super_empty") clean + suffix else clean
        targetChosenByUser = clean.isNotEmpty()
        if (!clean.startsWith("vbmeta")) _singleDisableVerity.value = false
    }

    fun setSingleDisableVerity(enabled: Boolean) {
        _singleDisableVerity.value = enabled
    }

    fun inspectZipFileForSingleExtract(file: File) {
        if (!file.exists() || !file.isFile) {
            flashExecutor.addLog("✗ Invalid ZIP file selected")
            return
        }
        inspectZipForSingleExtract(Uri.fromFile(file))
    }

    fun inspectZipForSingleExtract(zipUri: Uri) {
        if (isSelectiveExtracting.value) return
        val token = inspectRequestToken.incrementAndGet()
        inspectZipJob?.cancel()
        inspectedZipUri = zipUri
        _showZipPartitionExtractDialog.value = true
        _isInspectingZipPartitions.value = true
        _zipInspectionError.value = null
        _inspectedZipPartitions.value = emptyList()

        val initialName = (zipUri.lastPathSegment ?: zipUri.path)?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() } ?: "rom_package.zip"
        _inspectedZipName.value = initialName

        inspectZipJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            try {
                val (resolvedName, _) = resolveFileNameAndSize(zipUri)
                if (inspectRequestToken.get() != token) return@launch
                val archiveName = resolvedName.takeIf { it.isNotBlank() && it != "unknown.img" } ?: initialName
                _inspectedZipName.value = archiveName
                if (RomArchiveExtractor.isArchiveName(archiveName) && !archiveName.endsWith(".zip", true)) {
                    _zipInspectionError.value = "Partition extraction supports ZIP archives only. Open this archive in Flasher."
                    return@launch
                }
                if (_selectiveOutputTreeUri.value == null) {
                    _selectiveOutputFolderLabel.value = "Downloads/MiToolPlus/${RomZipExtractor.sanitizeArchiveFolderName(archiveName)}"
                }

                val inspectDeferred = async(Dispatchers.IO) {
                    RomZipExtractor.inspectRomZipPartitions(
                        context = context,
                        zipUri = zipUri,
                        archiveDisplayName = archiveName,
                        isCancelled = { !isActive || inspectRequestToken.get() != token }
                    )
                }
                val inspection = withTimeoutOrNull(25_000L) { inspectDeferred.await() }
                if (inspection == null) inspectDeferred.cancel()
                if (inspectRequestToken.get() != token) return@launch

                when {
                    inspection == null -> {
                        val err = "Inspection timed out. Pick the archive via Storage Browser if large."
                        _zipInspectionError.value = err
                        flashExecutor.addLog("✗ Inspection timed out for $archiveName")
                    }
                    inspection.success && inspection.partitions.isNotEmpty() -> {
                        _inspectedZipPartitions.value = inspection.partitions
                        flashExecutor.addLog("✓ Indexed ${inspection.partitions.size} partitions in $archiveName")
                    }
                    else -> {
                        val err = inspection.errorMessage ?: "No extractable partition images found"
                        _zipInspectionError.value = err
                        flashExecutor.addLog("✗ Cannot read $archiveName: $err")
                    }
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                if (inspectRequestToken.get() == token) {
                    val err = e.message ?: "Failed to inspect ZIP archive"
                    _zipInspectionError.value = err
                    flashExecutor.addLog("✗ Cannot read ZIP: $err")
                }
            } finally {
                if (inspectRequestToken.get() == token) _isInspectingZipPartitions.value = false
            }
        }
    }

    fun dismissZipPartitionExtractDialog() {
        inspectRequestToken.incrementAndGet()
        inspectZipJob?.cancel()
        _isInspectingZipPartitions.value = false
        _showZipPartitionExtractDialog.value = false
    }

    fun setSelectiveOutputTreeUri(treeUri: Uri?) {
        if (treeUri == null) {
            _selectiveOutputTreeUri.value?.let { old ->
                runCatching {
                    context.contentResolver.releasePersistableUriPermission(
                        old, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
            }
            _selectiveOutputTreeUri.value = null
            val archiveName = _inspectedZipName.value
            _selectiveOutputFolderLabel.value = if (archiveName.isNotBlank()) {
                "Downloads/MiToolPlus/${RomZipExtractor.sanitizeArchiveFolderName(archiveName)}"
            } else {
                "Downloads/MiToolPlus"
            }
            return
        }
        val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        // Each persisted grant counts against a per-app limit; give back the one the previous choice held (audit D23).
        _selectiveOutputTreeUri.value?.takeIf { it != treeUri }?.let { old ->
            runCatching { context.contentResolver.releasePersistableUriPermission(old, grantFlags) }
        }
        runCatching { context.contentResolver.takePersistableUriPermission(treeUri, grantFlags) }
        _selectiveOutputTreeUri.value = treeUri
        _selectiveOutputFolderLabel.value = "Selected Folder"
        // The folder's name comes from its provider, which can be slow (cloud, SD card): not on the UI thread (audit D11).
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            val docName = DocumentFile.fromTreeUri(context, treeUri)?.name?.takeIf { it.isNotBlank() } ?: return@launch
            if (_selectiveOutputTreeUri.value == treeUri) _selectiveOutputFolderLabel.value = docName
        }
    }

    fun startSelectiveZipExtraction(selected: List<ZipPartitionEntry>) {
        if (selected.isEmpty() || isSelectiveExtracting.value) return
        val zipUri = inspectedZipUri ?: return
        val archiveName = _inspectedZipName.value.ifBlank { "rom_package.zip" }
        val outputTree = _selectiveOutputTreeUri.value
        val saveToStorage = _selectiveSaveToStorage.value

        _showZipPartitionExtractDialog.value = false
        _lastSelectiveExtractResult.value = null
        _isLogExpanded.value = true
        isSelectiveCancelled = false
        _selectiveExtractProgress.value = ZipExtractionProgress(
            isExtracting = true,
            totalFiles = selected.size,
            statusMessage = "Preparing ${selected.size} partition(s)...",
            percent = 1
        )

        selectiveExtractJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            try {
                flashExecutor.addLog("Extracting ${selected.size} image(s) from $archiveName...")
                val result = RomZipExtractor.extractSelectedPartitionsFromZip(
                    context = context,
                    zipUri = zipUri,
                    archiveDisplayName = archiveName,
                    selectedEntries = selected,
                    outputTreeUri = outputTree,
                    saveToStorage = saveToStorage,
                    isCancelled = { isSelectiveCancelled },
                    onLog = { line -> flashExecutor.addLog(line) },
                    onProgress = { progress -> _selectiveExtractProgress.value = progress }
                )
                _selectiveExtractProgress.value = ZipExtractionProgress()
                when {
                    result.cancelled -> {
                        val kept = result.savedFiles.size
                        val text = if (kept > 0) "Extraction cancelled. $kept image(s) had already been saved." else "Extraction cancelled"
                        flashExecutor.addLog("✗ $text")
                        showWorkspaceBanner(false, text)
                    }
                    result.success -> {
                        _lastSelectiveExtractResult.value = result
                        val doneMsg = if (saveToStorage) "Saved ${result.savedFiles.size} image(s) to ${result.destinationDisplayPath}"
                            else "Extracted ${result.savedFiles.size} image(s) for flashing (not saved to Downloads)"
                        flashExecutor.addLog("✓ $doneMsg")
                        showWorkspaceBanner(true, doneMsg)
                    }
                    else -> {
                        flashExecutor.addLog("✗ Extraction failed: ${result.errorMessage}")
                        showWorkspaceBanner(false, result.errorMessage ?: "Extraction failed")
                    }
                }
            } catch (e: Exception) {
                _selectiveExtractProgress.value = ZipExtractionProgress()
                flashExecutor.addLog("✗ Extraction error: ${e.message}")
                showWorkspaceBanner(false, e.message ?: "Extraction error")
            }
        }
    }

    fun cancelSelectiveZipExtraction() {
        isSelectiveCancelled = true
        _selectiveExtractProgress.update { it.copy(statusMessage = "Cancelling extraction...") }
        flashExecutor.addLog("Cancelling image extraction...")
    }

    fun clearLastSelectiveExtractResult() {
        _lastSelectiveExtractResult.value = null
    }

    fun loadExtractedImageForSingleFlash(saved: SavedExtractedFile) {
        _singleSelectedFileUri.value = saved.uri
        _singleSelectedFileName.value = saved.fileName
        _singleSelectedFileSize.value = saved.sizeBytes
        val detectedStem = guessSingleTarget(saved.fileName) ?: FlashScriptParser.normalizePartitionStem(saved.fileName)
        _singlePartitionName.value = detectedStem
        targetChosenByUser = false
        if (!detectedStem.startsWith("vbmeta")) _singleDisableVerity.value = false
        flashExecutor.addLog("✓ Loaded ${saved.fileName} -> $detectedStem for flashing")
    }

    /** [source] is the file the user picked; the tasks may point at a staged copy of it. */
    internal data class SingleImageResizeReview(val selection: String, val source: Uri, val tasks: List<FlashTask>)

    private val _singleImageResizeReview = MutableStateFlow<SingleImageResizeReview?>(null)
    internal val singleImageResizeReview = _singleImageResizeReview.asStateFlow()

    internal fun prepareSingleImageResize() {
        val uri = _singleSelectedFileUri.value ?: return
        val selection = _singlePartitionName.value.trim().lowercase()
        val fileName = _singleSelectedFileName.value
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            UsbHub.runExclusive("Read image resize target") {
                val device = requireFastbootDevice("Resize") ?: return@runExclusive
                val size = flashExecutor.readImageResizeSize(uri)
                val slot = if (partitionSlot(selection) == null && partitionSlot(fileName.substringBeforeLast('.')) == null &&
                    device.getVariable("has-slot:$selection").equals("yes", true)
                ) device.getVariable("current-slot")?.lowercase() else null
                val flash = FlashTask(2, TaskType.FLASH, "fastboot flash $selection $fileName",
                    selection, fileName, size.resolvedUri, size.fileBytes, slot = slot)
                val pair = reviewedImageResize(flash, size.expandedBytes)
                if (pair == null) {
                    showWorkspaceBanner(false, "Select a matching logical partition and an image with a known size.")
                    return@runExclusive
                }
                if (partitionSlot(pair.first.partition) == null &&
                    !device.getVariable("has-slot:$selection").equals("no", true)
                ) {
                    showWorkspaceBanner(false, "Choose the exact partition slot, for example ${selection}_a.")
                    return@runExclusive
                }
                if (uri == _singleSelectedFileUri.value && selection == _singlePartitionName.value.trim().lowercase()) {
                    _singleImageResizeReview.value = SingleImageResizeReview(selection, uri,
                        listOf(pair.first.copy(id = 1), pair.second))
                }
            }.onFailure { showWorkspaceBanner(false, it.message ?: "Cannot prepare resize") }
        }
    }

    internal fun dismissSingleImageResize() {
        _singleImageResizeReview.value = null
        // The size probe may have copied the whole image; nothing refers to it once the review is closed (G-31).
        if (!UsbHub.isBusy.value && !_preparingResizePlan.value) {
            flashExecutor.pruneStagedResizeFiles(_parsedTasks.value.mapNotNull { it.fileUri })
        }
    }

    internal fun startSingleImageResize(review: SingleImageResizeReview) {
        if (_singleImageResizeReview.value !== review) return
        _singleImageResizeReview.value = null
        viewModelScope.launch(vmHandler) {
            val result = UsbHub.runExclusive("Resize and flash image") {
                val image = review.tasks.last()
                if (_singleSelectedFileUri.value != review.source ||
                    _singlePartitionName.value.trim().lowercase() != review.selection
                ) {
                    showWorkspaceBanner(false, "Image or partition changed. Review the steps again.")
                    return@runExclusive
                }
                _isSinglePartitionFlashing.value = true
                _singlePartitionProgressPercent.value = 0
                _singlePartitionSpeedMb.value = 0.0
                _singlePartitionStatusText.value = "Resizing and flashing ${image.partition}…"
                _isLogExpanded.value = true
                try {
                    val done = CompletableDeferred<Boolean>()
                    val confirmed = review.tasks.filter { it.isDestructive }.map { it.confirmationKey() }.toSet()
                    flashExecutor.executeTasks(review.tasks, viewModelScope, confirmed) { done.complete(it) }
                    val ok = done.await()
                    _singlePartitionStatusText.value = flashExecutor.progressFlow.value.statusMessage
                    if (ok) _singlePartitionProgressPercent.value = 100
                    flashExecutor.pruneStagedResizeFiles(_parsedTasks.value.mapNotNull { it.fileUri })
                    showWorkspaceBanner(ok, _singlePartitionStatusText.value)
                } finally {
                    _isSinglePartitionFlashing.value = false
                    targetChosenByUser = false
                }
            }
            result.onFailure { showWorkspaceBanner(false, it.message ?: "Resize and flash failed") }
        }
    }

    /** Never guess a slot: writing boot/vbmeta to the wrong slot is silent and can leave the phone unbootable (audit D13). */
    private fun slotUnknown(stem: String): Nothing = throw IllegalStateException(
        "Cannot read the active slot of the phone. Choose the exact slot as the target, for example ${stem}_a or ${stem}_b."
    )

    fun flashSinglePartition(confirmedUri: Uri? = null, confirmedTarget: String? = null) {
        if (_isSinglePartitionFlashing.value) return
        val fileUri = _singleSelectedFileUri.value ?: return
        val fileName = _singleSelectedFileName.value
        val rawPartition = _singlePartitionName.value
        if (rawPartition.isBlank()) {
            showWorkspaceBanner(false, "Choose a target partition first.")
            return
        }
        val partitionStem = FlashScriptParser.normalizePartitionStem(rawPartition)
        val destructive = CommandPolicy.isDestructive("flash $partitionStem")
        val explicitlyConfirmed = confirmedUri == fileUri && confirmedTarget == partitionStem
        if (destructive && !explicitlyConfirmed) {
            showWorkspaceBanner(false, "Review and confirm the selected critical partition first.")
            return
        }

        val disableVerity = _singleDisableVerity.value && partitionStem.startsWith("vbmeta")

        if (UsbHub.isBusy.value) {
            showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"})")
            return
        }

        singleFlashJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            UsbHub.runExclusive("Partition Flash ($partitionStem)") {
                var activeDevice = requireFastbootDevice("Flash") ?: return@runExclusive
                _isLogExpanded.value = true
                _isSinglePartitionFlashing.value = true
                _singlePartitionProgressPercent.value = 0
                _singlePartitionSpeedMb.value = 0.0

                var succeeded = true
                var cancelled = false

                suspend fun enterFastbootd(): Boolean {
                    _singlePartitionStatusText.value = "Rebooting to FastbootD..."
                    flashExecutor.addLog("Rebooting to FastbootD...")
                    activeDevice.reboot("fastboot")
                    val fastbootd = usbManager.waitForReconnection(expectedMode = FastbootMode.FASTBOOTD)
                    if (fastbootd == null) {
                        flashExecutor.addLog("✗ FastbootD reconnect timed out")
                        return false
                    }
                    activeDevice = fastbootd
                    flashExecutor.addLog("✓ Connected to FastbootD")
                    return true
                }

                try {
                    val pfdSize = context.contentResolver.openFileDescriptor(fileUri, "r")?.use { it.statSize } ?: -1L
                    val fileSize = if (pfdSize > 0L) pfdSize else {
                        resolveFileNameAndSize(fileUri).second.takeIf { it > 0L } ?: _singleSelectedFileSize.value.coerceAtLeast(0L)
                    }

                    // The operation comes from the chosen destination only. A file NAME never turns a flash into a
                    // super wipe, and a super_empty image aimed at another partition is refused (audit F03).
                    val isSuperWipe = partitionStem == "super_empty"
                    if (!isSuperWipe && fileName.contains("super_empty", true)) {
                        succeeded = false
                        flashExecutor.addLog("✗ \"$fileName\" is a super-wipe image but the target is \"$partitionStem\". Nothing was sent.")
                        return@runExclusive
                    }
                    if (isSuperWipe) {
                        if (FastbootCapabilities.supportsDynamicPartitions(activeDevice) == false) {
                            succeeded = false
                            flashExecutor.addLog("✗ This device has no super partition (legacy partition layout)")
                            return@runExclusive
                        }
                        // update-super only exists in fastbootd (G-22).
                        if (usbManager.modeFlow.value == FastbootMode.BOOTLOADER && !enterFastbootd()) {
                            succeeded = false
                            return@runExclusive
                        }
                        _singlePartitionStatusText.value = "Wiping super partition..."
                        flashExecutor.addLog("Wiping super partition...")
                        check(explicitlyConfirmed && CommandPolicy.isDestructive("snapshot-update:cancel"))
                        val cancelledSnapshot = activeDevice.sendCommand("snapshot-update:cancel")
                        if (!cancelledSnapshot.isSuccess) {
                            succeeded = false
                            flashExecutor.addLog("✗ Snapshot cancel failed: ${cancelledSnapshot.payload}")
                            return@runExclusive
                        }
                        val stream = context.contentResolver.openInputStream(fileUri)
                        if (stream != null) {
                            val dlResp = stream.use { s ->
                                activeDevice.downloadData(s, fileSize) { sent, total ->
                                    if (total > 0) _singlePartitionProgressPercent.value = ((sent * 100) / total).toInt().coerceIn(0, 100)
                                }
                            }
                            if (dlResp.isSuccess) {
                                // One reviewed command; no alternate destructive fallbacks.
                                check(explicitlyConfirmed && CommandPolicy.isDestructive("update-super:super:wipe"))
                                val wipeResp = activeDevice.sendCommand("update-super:super:wipe")
                                if (wipeResp.isSuccess) flashExecutor.addLog("✓ Super partition wiped")
                                else {
                                    succeeded = false
                                    flashExecutor.addLog("✗ Super wipe failed (${wipeResp.payload})")
                                }
                            } else {
                                succeeded = false
                                flashExecutor.addLog("✗ Wipe super failed: ${dlResp.payload}")
                            }
                        } else {
                            succeeded = false
                            flashExecutor.addLog("✗ Cannot open $fileName")
                        }
                        return@runExclusive
                    }

                    val isLogicalTarget = FlashExecutor.isLogicalPartitionTarget(partitionStem)
                    val useFastbootd = if (!isLogicalTarget) false
                    else if (usbManager.modeFlow.value == FastbootMode.FASTBOOTD) true
                    else FastbootCapabilities.supportsDynamicPartitions(activeDevice) != false

                    if (isLogicalTarget && useFastbootd && usbManager.modeFlow.value == FastbootMode.BOOTLOADER &&
                        !enterFastbootd()
                    ) {
                        succeeded = false
                        return@runExclusive
                    }

                    val currentSlot = usbManager.deviceInfoFlow.value?.currentSlot
                        ?.takeIf { it.equals("a", true) || it.equals("b", true) }?.lowercase()
                        ?: activeDevice.getVariable("current-slot")
                            ?.takeIf { it.equals("a", true) || it.equals("b", true) }?.lowercase()

                    var fallbackPart: String? = null
                    val targetPart = if (partitionStem == "super" ||
                        listOf("_a", "_b", "_ab").any { rawPartition.endsWith(it, true) }
                    ) {
                        rawPartition.lowercase()
                    } else {
                        when (activeDevice.getVariable("has-slot:$partitionStem")?.lowercase()) {
                            "yes" -> "${partitionStem}_${currentSlot ?: slotUnknown(partitionStem)}"
                            "no" -> partitionStem
                            else -> if (currentSlot != null) {
                                fallbackPart = partitionStem
                                "${partitionStem}_$currentSlot"
                            } else {
                                slotUnknown(partitionStem)
                            }
                        }
                    }

                    var activeTarget = targetPart
                    _singlePartitionStatusText.value = "Flashing $activeTarget..."
                    flashExecutor.addLog("Flashing $activeTarget...")

                    suspend fun prepareAndFlash(partName: String): FastbootResponse {
                        check(!CommandPolicy.isDestructive("flash:$partName") || explicitlyConfirmed)
                        // NOTE: Single-image flashing does not implicitly change the partition layout.
                        var lastBytes = 0L
                        var lastTime = System.currentTimeMillis()
                        var lastUi = 0L
                        val infos = mutableListOf<String>()
                        val baseOpener: () -> InputStream? = { context.contentResolver.openInputStream(fileUri) }
                        val opener = if (disableVerity) {
                            FlashScriptParser.wrapStreamWithAvbPatch(baseOpener, disableVerity = true, disableVerification = true)
                        } else baseOpener

                        var resp = activeDevice.flashPartitionChunked(
                            partition = partName,
                            totalBytes = fileSize,
                            openStream = opener,
                            progressCallback = { sent, total ->
                                val now = System.currentTimeMillis()
                                val dt = (now - lastTime) / 1000.0
                                if (dt >= 0.4) {
                                    _singlePartitionSpeedMb.value = ((sent - lastBytes).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dt
                                    lastBytes = sent; lastTime = now
                                }
                                val pct = if (total > 0) ((sent * 100) / total).toInt().coerceIn(0, 100) else 0
                                if (pct >= 100 || sent >= total || now - lastUi >= 65L) {
                                    lastUi = now
                                    _singlePartitionProgressPercent.value = pct
                                }
                            },
                            infoCallback = { if (it.isNotBlank()) infos.add(it.trim()) }
                        )

                        // A TIMEOUT means the phone may still be writing: sending the image again is never safe (audit D17).
                        if (!resp.isSuccess && resp.type == ResponseType.ERROR) {
                            flashExecutor.addLog("Retrying $partName (${resp.payload.ifBlank { resp.type.name }})...")
                            resp = activeDevice.flashPartitionChunked(partName, fileSize, opener)
                        }
                        return if (!resp.isSuccess && resp.payload.isBlank() && infos.isNotEmpty()) resp.copy(payload = infos.last()) else resp
                    }

                    var resp = prepareAndFlash(activeTarget)
                    val fbTarget = fallbackPart
                    if (!resp.isSuccess && fbTarget != null) {
                        val errLow = resp.payload.lowercase()
                        if (errLow.contains("not found") || errLow.contains("does not exist") || errLow.contains("no such") || errLow.contains("partition table")) {
                            activeTarget = fbTarget
                            _singlePartitionStatusText.value = "Flashing $activeTarget..."
                            resp = prepareAndFlash(activeTarget)
                        }
                    }

                    if (resp.isSuccess) {
                        flashExecutor.addLog("✓ Flashed $activeTarget")
                    } else {
                        succeeded = false
                        flashExecutor.addLog("✗ Failed $activeTarget: ${resp.payload.ifBlank { resp.type.name }}")
                    }
                } catch (e: CancellationException) {
                    succeeded = false
                    cancelled = true
                    throw e
                } catch (e: Exception) {
                    succeeded = false
                    flashExecutor.addLog("✗ Error: ${e.message}")
                } finally {
                    _isSinglePartitionFlashing.value = false
                    targetChosenByUser = false
                    if (cancelled) {
                        val text = "Cancelled - $rawPartition may be partly written; flash it again"
                        _singlePartitionStatusText.value = text
                        flashExecutor.addLog("✗ $text")
                        showWorkspaceBanner(false, text)
                    } else if (succeeded) {
                        _singlePartitionProgressPercent.value = 100
                        _singlePartitionStatusText.value = "Flashed successfully"
                        showWorkspaceBanner(true, "Flashed $rawPartition cleanly")
                    } else {
                        _singlePartitionStatusText.value = "Flash failed"
                        val lastLine = flashExecutor.logFlow.value.lastOrNull()?.removePrefix("✗ ")?.trim()
                        showWorkspaceBanner(false, lastLine ?: "Failed flashing $rawPartition")
                    }
                }
            }.onFailure {
                showWorkspaceBanner(false, it.message ?: "Another operation is running")
            }
        }
    }

    // ---- Sideload & Device Tools ----

    fun setSideloadZip(uri: Uri) {
        if (isSideloading.value) return
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            val (rawName, size) = resolveFileNameAndSize(uri)
            val safeName = if (rawName.isNotBlank() && rawName != "unknown.img") rawName else "sideload_package.zip"
            _sideloadZipUri.value = uri
            _sideloadZipName.value = safeName
            _sideloadZipSize.value = size
            _sideloadProgress.value = AdbSideloadProgress(
                state = AdbSideloadState.IDLE,
                fileName = safeName,
                percent = 0,
                uniqueBytesSent = 0L,
                totalBytes = size,
                speedMbPerSec = 0.0,
                statusMessage = "Ready to sideload"
            )
            flashExecutor.addLog("✓ Selected ZIP: $safeName (${formatBytes(size)})")
        }
    }

    fun clearSideloadZip() {
        if (isSideloading.value) return
        _sideloadZipUri.value = null
        _sideloadZipName.value = ""
        _sideloadZipSize.value = 0L
        _sideloadProgress.value = AdbSideloadProgress()
    }

    fun cancelAdbSideload() {
        isSideloadCancelled = true
        // Do not overwrite a run that has just finished: only an unfinished transfer shows "Cancelling" (audit D20).
        _sideloadProgress.update {
            if (it.state == AdbSideloadState.COMPLETED || it.state == AdbSideloadState.FAILED || it.state == AdbSideloadState.CANCELLED) it
            else it.copy(statusMessage = "Cancelling ADB sideload...")
        }
        flashExecutor.addLog("Cancelling ADB sideload...")
    }

    /** Stops waiting for the rebooted phone; the reboot itself was already sent. */
    fun cancelRebootWait() {
        rebootJob?.cancel()
    }

    /**
     * Says how a reboot ended. The wait can come back with another mode than the one asked for (the old ADB session
     * not dropped yet, or another boot target), so only the right one counts as connected.
     */
    private fun reportReboot(label: String, expected: FastbootMode?, reached: FastbootMode): Boolean {
        val arrived = rebootArrived(expected, reached)
        when {
            arrived -> flashExecutor.addLog("✓ Connected ($label)")
            reached == FastbootMode.DISCONNECTED -> showWorkspaceBanner(
                false, "Rebooted to $label, but no USB device was seen. Some recoveries expose no USB - check the phone's screen."
            )
            else -> showWorkspaceBanner(false, "The phone came back as ${reached.name}, not $label.")
        }
        return arrived
    }

    fun enterAdbSideloadMode() {
        if (isSideloading.value || rebootJob?.isActive == true) return
        rebootJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            // Same lease as every other short USB action: a reboot must never land between two commands of a flash (audit D1).
            if (!UsbHub.tryAcquire("Enter sideload mode")) {
                showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"}). Wait for it to finish first.")
                return@launch
            }
            try {
            val mode = usbManager.modeFlow.value
            val adb = usbManager.adbDeviceFlow.value
            if (mode == FastbootMode.ADB_SIDELOAD) {
                flashExecutor.addLog("✓ Already in Recovery ADB Sideload mode")
                return@launch
            }
            if (mode.isAdbConnected && adb != null) {
                flashExecutor.addLog("Switching device to ADB Sideload...")
                if (!adb.rebootToSideload()) {
                    flashExecutor.addLog("Note: Enable Apply update -> Apply from ADB on target recovery")
                    return@launch
                }
                _rebootWaitLabel.value = "sideload"
                val newMode = usbManager.waitForAnyReconnection(expectedMode = FastbootMode.ADB_SIDELOAD)
                if (newMode == FastbootMode.ADB_SIDELOAD) flashExecutor.addLog("✓ Connected in Recovery ADB Sideload mode")
                else flashExecutor.addLog("Note: Open 'Apply from ADB' on device recovery")
            } else if (mode.isBootloaderOrFastbootd) {
                val fb = usbManager.deviceFlow.value ?: return@launch
                flashExecutor.addLog("Rebooting to Recovery...")
                fb.reboot("recovery")
                _rebootWaitLabel.value = "recovery"
                val newMode = usbManager.waitForAnyReconnection(expectedMode = FastbootMode.ADB_RECOVERY)
                if (newMode == FastbootMode.ADB_SIDELOAD) flashExecutor.addLog("✓ Connected in Recovery ADB Sideload mode")
                else if (reportReboot("recovery", FastbootMode.ADB_RECOVERY, newMode)) {
                    flashExecutor.addLog("Enable ADB Sideload on the phone")
                }
            } else {
                showWorkspaceBanner(false, "Connect device in ADB, Recovery, or Fastboot first")
            }
            } catch (e: CancellationException) {
                showWorkspaceBanner(false, "Stopped waiting. The phone was already told to reboot.")
                throw e
            } finally {
                _rebootWaitLabel.value = null
                UsbHub.release()
            }
        }
    }

    fun startAdbSideload() {
        if (isSideloading.value) return
        val zipUri = _sideloadZipUri.value ?: return
        val fileName = _sideloadZipName.value.ifBlank { "package.zip" }
        val mode = usbManager.modeFlow.value
        val adb = usbManager.adbDeviceFlow.value
        if (mode != FastbootMode.ADB_SIDELOAD || adb == null || !adb.isConnected) {
            flashExecutor.addLog("✗ Device must be in Recovery ADB Sideload mode")
            showWorkspaceBanner(false, "Device must be in Recovery ADB Sideload mode")
            return
        }
        if (UsbHub.isBusy.value) {
            showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"})")
            return
        }

        _isLogExpanded.value = true
        isSideloadCancelled = false
        sideloadJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            UsbHub.runExclusive("ADB Sideload ($fileName)") {
                executeSideloadInternal(zipUri, fileName, _sideloadZipSize.value, adb)
            }.onFailure {
                showWorkspaceBanner(false, it.message ?: "Another operation is running")
            }
        }
    }

    private suspend fun executeSideloadInternal(
        zipUri: Uri,
        fileName: String,
        initialBytes: Long,
        adb: AdbUsbDevice
    ): Boolean {
        var tempSpoolFile: File? = null
        var effectiveBytes = initialBytes
        var useDirectSeekablePfd = false

        _sideloadProgress.value = AdbSideloadProgress(
            state = AdbSideloadState.SENDING,
            fileName = fileName,
            totalBytes = effectiveBytes,
            statusMessage = "Preparing $fileName..."
        )

        try {
            runCatching {
                context.contentResolver.openFileDescriptor(zipUri, "r")?.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { fis ->
                        val probed = runCatching { fis.channel.size() }.getOrDefault(-1L)
                        if (probed > 0L) {
                            effectiveBytes = probed
                            useDirectSeekablePfd = true
                        }
                    }
                }
            }

            if (!useDirectSeekablePfd) {
                _sideloadProgress.update { it.copy(statusMessage = "Buffering package for sideload...") }
                val cacheDir = File(context.cacheDir, "sideload_tmp").apply { if (!exists()) mkdirs() }
                // Abandoned spool files from a killed run must never be mistaken for this selection (audit A05).
                cacheDir.listFiles()?.forEach { runCatching { it.delete() } }
                val free = cacheDir.usableSpace
                if (initialBytes > 0L && free in 1 until initialBytes + 64L * 1024 * 1024) {
                    val msg = "Not enough free space to buffer the package (${formatBytes(initialBytes)} needed, ${formatBytes(free)} free)"
                    _sideloadProgress.value = AdbSideloadProgress(AdbSideloadState.FAILED, fileName, statusMessage = msg)
                    showWorkspaceBanner(false, msg)
                    return false
                }
                val tmp = File(cacheDir, "sideload_${System.nanoTime()}.zip")
                val input = context.contentResolver.openInputStream(zipUri)
                if (input == null) {
                    tmp.delete()
                    _sideloadProgress.value = AdbSideloadProgress(AdbSideloadState.FAILED, fileName, statusMessage = "Cannot open the selected ZIP")
                    showWorkspaceBanner(false, "Cannot open $fileName")
                    return false
                }
                var copied = 0L
                input.use { src ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (isSideloadCancelled) { tmp.delete(); break }
                            val n = src.read(buf); if (n < 0) break
                            output.write(buf, 0, n); copied += n
                        }
                    }
                }
                if (!isSideloadCancelled && copied > 0L && tmp.length() == copied) {
                    tempSpoolFile = tmp
                    effectiveBytes = copied
                } else {
                    // Never start the device handshake with a source that was not fully buffered (audit D16).
                    tmp.delete()
                    val cancelled = isSideloadCancelled
                    _sideloadProgress.value = AdbSideloadProgress(
                        if (cancelled) AdbSideloadState.CANCELLED else AdbSideloadState.FAILED, fileName,
                        statusMessage = if (cancelled) "Sideload cancelled" else "Could not read the whole package"
                    )
                    if (!cancelled) showWorkspaceBanner(false, "Cannot read $fileName")
                    return false
                }
            }

            if (effectiveBytes <= 0L) {
                _sideloadProgress.value = AdbSideloadProgress(AdbSideloadState.FAILED, fileName, statusMessage = "ZIP file is empty or unreadable")
                showWorkspaceBanner(false, "Cannot read $fileName")
                return false
            }

            flashExecutor.addLog("Sideloading $fileName (${formatBytes(effectiveBytes)})...")
            val openChannel: () -> Pair<Closeable?, FileChannel?> = {
                val spool = tempSpoolFile
                if (spool != null && spool.exists()) {
                    val raf = RandomAccessFile(spool, "r")
                    raf to raf.channel
                } else {
                    val pfd = context.contentResolver.openFileDescriptor(zipUri, "r")
                    if (pfd != null) {
                        val fis = FileInputStream(pfd.fileDescriptor)
                        val ch = fis.channel
                        val owner = Closeable {
                            runCatching { ch.close() }
                            runCatching { fis.close() }
                            runCatching { pfd.close() }
                        }
                        owner to ch
                    } else null to null
                }
            }

            val (ok, msg) = adb.sideloadZip(
                fileName = fileName,
                totalBytes = effectiveBytes,
                openSeekableChannel = openChannel,
                isCancelled = { isSideloadCancelled },
                onProgress = { _sideloadProgress.value = it }
            )

            return if (isSideloadCancelled) {
                _sideloadProgress.update { it.copy(state = AdbSideloadState.CANCELLED, statusMessage = "Sideload cancelled") }
                showWorkspaceBanner(false, "ADB Sideload cancelled")
                false
            } else if (ok) {
                _sideloadProgress.update { it.copy(state = AdbSideloadState.COMPLETED, percent = 100, uniqueBytesSent = effectiveBytes, totalBytes = effectiveBytes, statusMessage = msg) }
                flashExecutor.addLog("✓ $msg ($fileName)")
                showWorkspaceBanner(true, "ADB Sideload completed ($fileName)")
                true
            } else {
                _sideloadProgress.update { it.copy(state = AdbSideloadState.FAILED, statusMessage = msg) }
                flashExecutor.addLog("✗ Sideload failed: $msg")
                showWorkspaceBanner(false, msg.ifBlank { "ADB Sideload failed" })
                false
            }
        } catch (e: CancellationException) {
            _sideloadProgress.update { it.copy(state = AdbSideloadState.CANCELLED, statusMessage = "Sideload cancelled") }
            throw e
        } catch (e: Exception) {
            val err = e.message ?: "Sideload error"
            _sideloadProgress.update { it.copy(state = AdbSideloadState.FAILED, statusMessage = err) }
            flashExecutor.addLog("✗ Sideload error: $err")
            showWorkspaceBanner(false, err)
            return false
        } finally {
            runCatching {
                tempSpoolFile?.delete()
                File(context.cacheDir, "sideload_tmp").deleteRecursively()
            }
        }
    }

    fun formatData(confirmed: Boolean = false) {
        if (!confirmed || _isFormattingData.value) return
        if (UsbHub.isBusy.value) {
            showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"})")
            return
        }
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            UsbHub.runExclusive("Format Data") {
                val dev = requireFastbootDevice("Format data") ?: run {
                    showWorkspaceBanner(false, "Connect in Bootloader mode to format userdata")
                    return@runExclusive
                }
                _isFormattingData.value = true
                try {
                    flashExecutor.addLog("Formatting user data...")
                    for (partition in listOf("userdata", "metadata", "cache")) {
                        check(confirmed && CommandPolicy.isDestructive("erase:$partition"))
                        val response = dev.erasePartition(partition)
                        // Like `fastboot -w` and the script runner: only userdata is mandatory (G-32).
                        if (!response.isSuccess &&
                            (partition == "userdata" || !FlashExecutor.isBenignMissingPartition(response.payload))
                        ) {
                            val detail = response.payload.ifBlank { "Could not erase $partition" }
                            flashExecutor.addLog("✗ Format data failed: $detail")
                            showWorkspaceBanner(false, "Format failed: $detail")
                            return@runExclusive
                        }
                    }
                    flashExecutor.addLog("✓ Data formatted")
                    showWorkspaceBanner(true, "User data formatted")
                } finally {
                    _isFormattingData.value = false
                }
            }.onFailure {
                showWorkspaceBanner(false, it.message ?: "Another operation is running")
            }
        }
    }

    fun grabDeviceLogs(tryRoot: Boolean = false) {
        if (_isGrabbingLogs.value) return
        if (UsbHub.isBusy.value) {
            showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"})")
            return
        }
        val mode = usbManager.modeFlow.value
        val adb = usbManager.adbDeviceFlow.value
        val fb = usbManager.deviceFlow.value
        val sessionLogs = logs.value

        dismissWorkspaceBanner()
        isGrabLogsCancelled = false
        _isGrabbingLogs.value = true
        _grabLogsProgressPercent.value = 2
        _grabLogsStatusText.value = "Starting diagnostic log capture..."

        grabLogsJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            UsbHub.runExclusive("Grab Device Logs") {
                try {
                    val res = DeviceLogCollector.collectAndPackageLogs(
                        context = context,
                        mode = mode,
                        adbDevice = adb,
                        fastbootDevice = fb,
                        sessionLogs = sessionLogs,
                        isCancelled = { isGrabLogsCancelled },
                        tryRoot = tryRoot,
                        onProgress = { label, pct ->
                            _grabLogsStatusText.value = label
                            _grabLogsProgressPercent.value = pct
                        }
                    )
                    lastGrabbedLogShareUri = res.shareUri
                    if (res.fileName.isNotBlank()) _lastGrabbedLogName.value = res.fileName
                    if (res.success) {
                        flashExecutor.addLog("✓ ${res.message}")
                        showWorkspaceBanner(true, res.message)
                    } else {
                        flashExecutor.addLog("✗ ${res.message}")
                        showWorkspaceBanner(false, res.message)
                    }
                } finally {
                    _isGrabbingLogs.value = false
                }
            }.onFailure {
                _isGrabbingLogs.value = false
                showWorkspaceBanner(false, it.message ?: "Another operation is running")
            }
        }
    }

    fun cancelGrabDeviceLogs() {
        isGrabLogsCancelled = true
        _grabLogsStatusText.value = "Cancelling log capture..."
    }

    fun shareGrabbedLogs() {
        val shareUri = lastGrabbedLogShareUri ?: run {
            shareLogFile()
            return
        }
        val name = _lastGrabbedLogName.value
        try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, shareUri)
                putExtra(Intent.EXTRA_SUBJECT, "Mi Tool Plus Device Logs: $name")
                putExtra(Intent.EXTRA_TEXT, "Mi Tool Plus diagnostic device log bundle ($name).")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(shareIntent, "Share Device Logs ZIP").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            showWorkspaceBanner(false, e.message ?: "Unable to share log ZIP")
        }
    }

    fun expandFlashLog() { _isLogExpanded.value = true }

    fun switchToFastbootdAfterFailure() {
        if (failureDiagnostic.value?.canSwitchFastbootd != true || fastbootMode.value != FastbootMode.BOOTLOADER) return
        rebootDevice("fastboot", onReconnected = ::resetFlashStateToWizard)
    }

    fun rebootDevice(
        target: String,
        confirmedDestructive: Boolean = false,
        onReconnected: (() -> Unit)? = null
    ) {
        val command = "reboot ${target.trim()}"
        if (CommandPolicy.isDestructive(command) && !confirmedDestructive) {
            showWorkspaceBanner(false, "Confirm the EDL reboot first.")
            return
        }
        if (rebootJob?.isActive == true) {
            showWorkspaceBanner(false, "Still waiting for the previous reboot - stop that wait first.")
            return
        }
        rebootJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            if (!UsbHub.tryAcquire("Reboot")) {
                showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"}) - try again when it finishes")
                return@launch
            }
            try {
            val mode = usbManager.modeFlow.value
                val label = target.ifBlank { "system" }
                val targetLower = target.lowercase().trim()
    
                if (mode.isAdbConnected) {
                    val adb = usbManager.adbDeviceFlow.value
                    if (adb == null || !adb.isConnected) {
                        showWorkspaceBanner(false, "ADB device disconnected")
                        return@launch
                    }
                    flashExecutor.addLog("Rebooting to $label via ADB...")
                    if (!adb.reboot(target)) {
                        showWorkspaceBanner(false, "Device blocked ADB reboot from ${mode.name}")
                        return@launch
                    }
                    showWorkspaceBanner(true, "Rebooting to $label...")
                    if (targetLower in setOf("bootloader", "fastboot", "fastbootd", "recovery", "sideload")) {
                        val expectedMode = when (targetLower) {
                            "fastboot", "fastbootd" -> FastbootMode.FASTBOOTD
                            "bootloader" -> FastbootMode.BOOTLOADER
                            "sideload" -> FastbootMode.ADB_SIDELOAD
                            "recovery" -> FastbootMode.ADB_RECOVERY
                            else -> null
                        }
                        _rebootWaitLabel.value = label
                        reportReboot(label, expectedMode, usbManager.waitForAnyReconnection(expectedMode = expectedMode))
                    }
                    return@launch
                }
    
                val dev = requireFastbootDevice("Reboot") ?: run {
                    showWorkspaceBanner(false, "No Fastboot/ADB device connected")
                    return@launch
                }
                if ((targetLower == "fastboot" || targetLower == "fastbootd") &&
                    FastbootCapabilities.supportsDynamicPartitions(dev) == false
                ) {
                    showWorkspaceBanner(false, "Legacy partition layout — no fastbootd")
                    return@launch
                }
                flashExecutor.addLog("Rebooting to $label...")
                if (CommandPolicy.isDestructive(command) && !confirmedDestructive) return@launch
                val response = if (targetLower == "edl") dev.sendCommand("reboot-edl") else dev.reboot(target)
                if (!response.isSuccess) {
                    showWorkspaceBanner(false, response.payload.ifBlank { "Reboot failed" })
                    return@launch
                }
                showWorkspaceBanner(true, "Rebooting to $label...")
    
                if (targetLower in setOf("fastboot", "fastbootd", "bootloader", "recovery")) {
                    val expectedMode = when (targetLower) {
                        "fastboot", "fastbootd" -> FastbootMode.FASTBOOTD
                        "bootloader" -> FastbootMode.BOOTLOADER
                        "recovery" -> FastbootMode.ADB_RECOVERY
                        else -> null
                    }
                    _rebootWaitLabel.value = label
                    if (reportReboot(label, expectedMode, usbManager.waitForAnyReconnection(expectedMode = expectedMode))) {
                        onReconnected?.invoke()
                    }
                }
            
            } catch (e: CancellationException) {
                showWorkspaceBanner(false, "Stopped waiting. The phone was already told to reboot.")
                throw e
            } finally {
                _rebootWaitLabel.value = null
                UsbHub.release()
            }
        }
    }

    fun setActiveSlot(slot: String) {
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            if (!UsbHub.tryAcquire("Slot switch")) {
                showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"}) - try again when it finishes")
                return@launch
            }
            try {
            val dev = requireFastbootDevice("Slot switch") ?: run {
                    showWorkspaceBanner(false, "Bootloader or FastbootD required to switch slot")
                    return@launch
                }
                val resp = dev.setActiveSlot(slot)
                if (resp.isSuccess) {
                    flashExecutor.addLog("✓ Active slot: ${slot.uppercase()}")
                    showWorkspaceBanner(true, "Active slot switched to ${slot.uppercase()}")
                    usbManager.refreshDeviceInfo()
                } else {
                    flashExecutor.addLog("✗ Slot switch failed: ${resp.payload}")
                    showWorkspaceBanner(false, resp.payload.ifBlank { "Slot switch failed" })
                }
            
            } finally { UsbHub.release() }
        }
    }

    // ---- Command Runner ----

    fun attachCommandFile(file: File) {
        if (file.exists() && file.isFile) attachCommandFile(Uri.fromFile(file))
    }

    fun attachCommandFile(uri: Uri) {
        // A slow (cloud) document provider must not block the UI thread (audit D11).
        viewModelScope.launch(Dispatchers.IO + vmHandler) {
            val (name, size) = resolveFileNameAndSize(uri)
            _commandRunnerState.update { it.copy(attachedUri = uri, attachedName = name, attachedSizeBytes = size) }
        }
    }

    fun clearAttachedCommandFile() {
        _commandRunnerState.update { current -> current.copy(
            attachedUri = null,
            attachedName = "",
            attachedSizeBytes = 0L
        ) }
    }

    fun clearCommandTerminal() {
        _commandRunnerState.update { current -> current.copy(
            status = CommandRunStatus.IDLE,
            statusText = "",
            lastCommand = "",
            terminalLines = emptyList()
        ) }
    }

    private fun appendTerminalLine(line: String) {
        flashExecutor.addLog(line)
        _commandRunnerState.update { it.copy(terminalLines = (it.terminalLines + line).takeLast(300)) }
    }

    /** [confirmedDestructive] must be true only when the user accepted the destructive-command dialog for THIS text. */
    /** Stops a running typed command; a transfer stops within one chunk and the USB link is re-synchronised next time. */
    fun cancelTerminalCommand() {
        if (_commandRunnerState.value.status != CommandRunStatus.RUNNING) return
        appendTerminalLine("Cancelling the command...")
        commandJob?.cancel()
    }

    fun executeCustomCommand(raw: String, confirmedDestructive: Boolean = false) {
        commandJob = viewModelScope.launch(Dispatchers.IO + vmHandler) {
            if (!UsbHub.tryAcquire("Terminal command")) {
                appendTerminalLine("✗ Another operation is running (${UsbHub.busyReason.value ?: "busy"}). Nothing was sent.")
                return@launch
            }
            try {
            val mode = usbManager.modeFlow.value
                val rawTrim = raw.trim()
                if (rawTrim.isEmpty()) return@launch
                // Second line of defence behind the UI dialog: the same policy, checked right before dispatch (audit F14).
                if (CommandPolicy.isDestructive(rawTrim, mode.isAdbConnected) && !confirmedDestructive) {
                    appendTerminalLine("✗ '$rawTrim' can erase data or change the partition layout. It needs explicit confirmation - nothing was sent.")
                    _commandRunnerState.update { it.copy(status = CommandRunStatus.FAILED, statusText = "Confirmation required") }
                    return@launch
                }
    
                val attachedUri = _commandRunnerState.value.attachedUri
                val attachedName = _commandRunnerState.value.attachedName
                val attachedSize = _commandRunnerState.value.attachedSizeBytes
    
                _commandRunnerState.update { current -> current.copy(
                    status = CommandRunStatus.RUNNING,
                    statusText = "Running: $rawTrim",
                    lastCommand = rawTrim
                ) }
    
                fun markSuccess(text: String) {
                    _commandRunnerState.update { it.copy(status = CommandRunStatus.SUCCESS, statusText = text) }
                    showWorkspaceBanner(true, text)
                }
    
                fun markFailed(text: String) {
                    _commandRunnerState.update { it.copy(status = CommandRunStatus.FAILED, statusText = text) }
                    showWorkspaceBanner(false, text)
                }
    
                if (mode.isAdbConnected) {
                    val adb = usbManager.adbDeviceFlow.value
                    if (adb == null || !adb.isConnected) {
                        appendTerminalLine("✗ ADB device disconnected")
                        markFailed("ADB device disconnected")
                        return@launch
                    }
                    val cleanAdb = if (rawTrim.startsWith("adb ", true)) rawTrim.substring(4).trim() else rawTrim
                    if (cleanAdb.isEmpty()) {
                        appendTerminalLine("> adb (supported: shell <cmd>, sideload, reboot [bootloader|recovery|sideload], devices)")
                        markFailed("No command specified")
                        return@launch
                    }
                    appendTerminalLine("> adb $cleanAdb")
    
                    if (cleanAdb.startsWith("sideload", true)) {
                        if (attachedUri == null) {
                            appendTerminalLine("✗ No .zip attached.")
                            markFailed("No ZIP file attached")
                            return@launch
                        }
                        if (mode != FastbootMode.ADB_SIDELOAD) {
                            appendTerminalLine("✗ Device must be in ADB Sideload mode")
                            markFailed("Not in ADB Sideload mode")
                            return@launch
                        }
                        val targetName = attachedName.ifBlank { "package.zip" }
                        _sideloadZipUri.value = attachedUri
                        _sideloadZipName.value = targetName
                        _sideloadZipSize.value = attachedSize
                        isSideloadCancelled = false
                        // Run directly on the already-held "Terminal command" UsbHub lease (F09);
                        // never call startAdbSideload() which would fail trying to re-acquire UsbHub.
                        val currentJob = coroutineContext[kotlinx.coroutines.Job]
                        val run = TerminalSideloadCoordinator.runUnderActiveLease(
                            leaseHeld = UsbHub.isBusy.value,
                            alreadyRunning = isSideloading.value,
                            onPrepare = { sideloadJob = currentJob },
                            onFinish = { if (sideloadJob === currentJob) sideloadJob = null },
                            runner = { executeSideloadInternal(attachedUri, targetName, attachedSize, adb) }
                        )
                        if (run.succeeded) {
                            val msg = _sideloadProgress.value.statusMessage.ifBlank { "Sideload completed ($targetName)" }
                            appendTerminalLine("✓ $msg")
                            markSuccess("Sideload completed ($targetName)")
                        } else {
                            val err = run.errorMessage ?: _sideloadProgress.value.statusMessage.ifBlank { "ADB Sideload failed" }
                            appendTerminalLine("✗ $err")
                            markFailed(err)
                        }
                        return@launch
                    }
    
                    if (cleanAdb.equals("devices", true)) {
                        val serial = usbManager.deviceInfoFlow.value?.serialNumber?.takeIf { it.isNotBlank() && it != "Unknown" }
                            ?: runCatching { adb.usbDevice.serialNumber }.getOrNull() ?: "adb-device"
                        appendTerminalLine("$serial\tdevice")
                        markSuccess("Device detected ($serial)")
                        return@launch
                    }
    
                    val (ok, output) = adb.executeCommand(cleanAdb)
                    output.lines().map { it.trimEnd() }.filter { it.isNotBlank() }.take(60).forEachIndexed { idx, line ->
                        appendTerminalLine(if (idx == 0) (if (ok) "✓ $line" else "✗ $line") else line)
                    }
                    if (ok) markSuccess("Command succeeded") else markFailed("Command failed")
                    return@launch
                }
    
                val dev = requireFastbootDevice("Command") ?: run {
                    appendTerminalLine("✗ No Fastboot/ADB device connected")
                    markFailed("No device connected")
                    return@launch
                }
                var clean = rawTrim
                if (clean.startsWith("fastboot", true)) clean = clean.substring("fastboot".length).trimStart(' ', ':', '\t')
                if (clean.isEmpty()) {
                    appendTerminalLine("> fastboot (flash, erase, -w, getvar, set_active, reboot, oem, flashing, devices)")
                    markFailed("No command specified")
                    return@launch
                }
    
                if (clean.startsWith("flash ", true)) {
                    val partName = clean.substring("flash ".length).trim().split(Regex("\\s+")).firstOrNull().orEmpty()
                    if (CommandPolicy.isDestructive("flash:$partName") && !confirmedDestructive) {
                        markFailed("Command requires confirmation")
                        return@launch
                    }
                    if (!partName.matches(Regex("[A-Za-z0-9_.-]+")) || attachedUri == null) {
                        appendTerminalLine("✗ Attach an image file and pass: flash <partition>")
                        markFailed(if (partName.isEmpty()) "Missing partition" else "No file attached")
                        return@launch
                    }
                    val fileSize = if (attachedSize > 0L) attachedSize else resolveFileNameAndSize(attachedUri).second
                    if (fileSize <= 0L) {
                        appendTerminalLine("✗ Attached file is empty or unreadable")
                        markFailed("Unreadable file")
                        return@launch
                    }
                    appendTerminalLine("> fastboot flash $partName $attachedName (${formatBytes(fileSize)})")
                    var lastPct = -1
                    val resp = dev.flashPartitionChunked(
                        partition = partName,
                        totalBytes = fileSize,
                        openStream = { context.contentResolver.openInputStream(attachedUri) },
                        progressCallback = { sent, total ->
                            val pct = if (total > 0L) ((sent * 100L) / total).toInt().coerceIn(0, 100) else 0
                            if (pct >= lastPct + 25 || pct == 100) {
                                lastPct = pct
                                appendTerminalLine("  Sending $attachedName → $partName ($pct%)")
                            }
                        },
                        infoCallback = { if (it.isNotBlank()) appendTerminalLine("(bootloader) $it") }
                    )
                    if (resp.isSuccess) {
                        appendTerminalLine("✓ Flashed $partName")
                        markSuccess("Flashed $partName")
                    } else {
                        appendTerminalLine("✗ Flash $partName failed: ${resp.payload}")
                        markFailed("Flash failed")
                    }
                    return@launch
                }
    
                appendTerminalLine("> fastboot $clean")
                if (clean.equals("devices", true)) {
                    val serial = dev.serialNumber.ifBlank { "fastboot-device" }
                    appendTerminalLine("$serial\t${if (mode == FastbootMode.FASTBOOTD) "fastbootd" else "fastboot"}")
                    markSuccess("Device detected ($serial)")
                    return@launch
                }
                if (clean == "-w" || clean.equals("--wipe", true) || clean.equals("wipe", true)) {
                    val r1 = dev.sendCommand("erase:userdata") { if (it.isNotBlank()) appendTerminalLine(it) }
                    val r2 = dev.sendCommand("erase:metadata") { if (it.isNotBlank()) appendTerminalLine(it) }
                    val r3 = dev.sendCommand("erase:cache") { if (it.isNotBlank()) appendTerminalLine(it) }
                    // "Wiped" is only claimed when userdata itself was erased; a cache-only success is reported as such.
                    when {
                        r1.isSuccess && r2.isSuccess -> markSuccess("Userdata and metadata erased")
                        r1.isSuccess -> markSuccess("Userdata erased (metadata: ${r2.payload.ifBlank { "failed" }})")
                        r3.isSuccess -> markFailed("Only cache was erased - userdata was NOT wiped")
                        else -> markFailed("Wipe failed")
                    }
                    return@launch
                }
                if (clean.equals("help", true) || clean.equals("--help", true) || clean == "-h") {
                    appendTerminalLine("Supported: flash <part>, erase <part>, -w, getvar [all], set_active <a|b>, reboot [bootloader|fastboot|recovery], wipe-super, delete/resize/create-logical-partition, oem <cmd>, flashing <cmd>")
                    markSuccess("Help displayed")
                    return@launch
                }
    
                if (clean.startsWith("wipe-super", true)) {
                    // What `fastboot wipe-super` does on a PC: send the image, then ask fastbootd to rebuild super (G-22).
                    if (mode != FastbootMode.FASTBOOTD) {
                        appendTerminalLine("✗ wipe-super only works in FastbootD. Run: reboot fastboot")
                        markFailed("FastbootD required")
                        return@launch
                    }
                    if (attachedUri == null) {
                        appendTerminalLine("✗ Attach the ROM's super_empty.img first")
                        markFailed("No file attached")
                        return@launch
                    }
                    val size = if (attachedSize > 0L) attachedSize else resolveFileNameAndSize(attachedUri).second
                    var response = dev.sendCommand("snapshot-update:cancel") { if (it.isNotBlank()) appendTerminalLine(it) }
                    if (response.isSuccess) {
                        response = context.contentResolver.openInputStream(attachedUri)?.use { dev.downloadData(it, size) }
                            ?: FastbootResponse(ResponseType.ERROR, "Cannot open $attachedName")
                    }
                    if (response.isSuccess) {
                        response = dev.sendCommand("update-super:super:wipe") { if (it.isNotBlank()) appendTerminalLine(it) }
                    }
                    if (response.isSuccess) {
                        appendTerminalLine("✓ Super partition wiped")
                        markSuccess("Super partition wiped")
                    } else {
                        appendTerminalLine("✗ wipe-super failed: ${response.payload}")
                        markFailed("Wipe super failed")
                    }
                    return@launch
                }

                val wireCmd = when {
                    clean.startsWith("--set-active=", true) -> "set_active:" + clean.substring("--set-active=".length).trim()
                    clean.startsWith("--set-active ", true) -> "set_active:" + clean.substring("--set-active ".length).trim()
                    clean.startsWith("set_active ", true) -> "set_active:" + clean.substring("set_active ".length).trim()
                    clean.startsWith("set_active:", true) -> clean
                    clean.startsWith("set-active ", true) -> "set_active:" + clean.substring("set-active ".length).trim()
                    clean.startsWith("set-active:", true) -> "set_active:" + clean.substring("set-active:".length).trim()
                    clean.equals("getvar", true) -> "getvar:all"
                    clean.startsWith("getvar ", true) -> "getvar:" + clean.substring("getvar ".length).trim()
                    clean.startsWith("getvar:", true) -> clean
                    clean.startsWith("erase ", true) -> "erase:" + clean.substring("erase ".length).trim()
                    clean.startsWith("erase:", true) -> clean
                    clean.startsWith("format ", true) -> "erase:" + clean.substring("format ".length).trim()
                    clean.startsWith("format:", true) -> "erase:" + clean.substring("format:".length).trim()
                    clean.equals("reboot bootloader", true) || clean.equals("reboot-bootloader", true) -> "reboot-bootloader"
                    clean.equals("reboot fastboot", true) || clean.equals("reboot-fastboot", true) -> "reboot-fastboot"
                    clean.equals("reboot recovery", true) || clean.equals("reboot-recovery", true) -> "reboot-recovery"
                    clean.equals("reboot edl", true) || clean.equals("reboot-edl", true) -> "reboot-edl"
                    clean.equals("reboot emergency", true) || clean.equals("reboot-emergency", true) -> "reboot-emergency"
                    clean.equals("snapshot-update cancel", true) || clean.equals("snapshot-update:cancel", true) -> "snapshot-update:cancel"
                    clean.startsWith("delete-logical-partition ", true) -> "delete-logical-partition:" + clean.substring("delete-logical-partition ".length).trim()
                    clean.startsWith("resize-logical-partition ", true) -> "resize-logical-partition:" + clean.substring("resize-logical-partition ".length).trim().replace(" ", ":")
                    clean.startsWith("create-logical-partition ", true) -> "create-logical-partition:" + clean.substring("create-logical-partition ".length).trim().replace(" ", ":")
                    else -> clean
                }
    
                if (CommandPolicy.isDestructive(wireCmd) && !confirmedDestructive) {
                    markFailed("Command requires confirmation")
                    return@launch
                }
                val wireParts = CommandPolicy.normalize(wireCmd).split(' ')
                if (wireParts.first() in setOf("create-logical-partition", "resize-logical-partition") &&
                    (wireParts.size != 3 || (wireParts[2].toLongOrNull() ?: 0L) <= 0L)
                ) {
                    markFailed("An explicit positive partition size is required")
                    return@launch
                }
                val resp = dev.sendCommand(wireCmd) { if (it.isNotBlank()) appendTerminalLine(it) }
                if (resp.isSuccess) {
                    val out = resp.payload.ifBlank { "OK" }
                    appendTerminalLine("✓ $out")
                    markSuccess("OK • ${out.lines().firstOrNull()?.take(42) ?: "Done"}")
                } else {
                    appendTerminalLine("✗ ${resp.payload}")
                    markFailed(resp.payload.ifBlank { "Command failed" }.take(48))
                }
            
            } finally {
                _commandRunnerState.update {
                    if (it.status == CommandRunStatus.RUNNING) it.copy(status = CommandRunStatus.FAILED, statusText = "Cancelled") else it
                }
                UsbHub.release()
                // A typed lock/unlock changes what the Home card must show.
                if (Regex("^(fastboot\\s+)?(flashing|oem)\\s+(un)?lock\\b", RegexOption.IGNORE_CASE).containsMatchIn(raw.trim())) {
                    UsbHub.refreshLockState()
                }
            }
        }
    }

    fun resolveFileNameAndSize(uri: Uri): Pair<String, Long> {
        if (uri.scheme.equals("file", true)) {
            uri.path?.let { p ->
                val f = File(p)
                if (f.exists()) return f.name to f.length()
            }
        }
        var name = "unknown.img"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni) ?: name
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
            if (size <= 0L) {
                size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize.coerceAtLeast(0L) } ?: 0L
            }
        }
        return name to size
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.2f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}

/** A recovery may come up straight in sideload mode, which is still the recovery that was asked for. */
internal fun rebootArrived(expected: FastbootMode?, reached: FastbootMode): Boolean =
    reached != FastbootMode.DISCONNECTED && (expected == null || reached == expected ||
        (expected == FastbootMode.ADB_RECOVERY && reached == FastbootMode.ADB_SIDELOAD))

internal fun findScriptSlotMismatchError(tasks: List<FlashTask>): String? {
    for (task in tasks) {
        if (task.type != TaskType.FLASH || FlashScriptParser.isWipeSuperTask(task)) continue
        val targetSlot = partitionSlot(task.partition) ?: task.slot?.lowercase()?.takeIf { it == "a" || it == "b" }
        val fileSlot = partitionSlot(task.fileName.substringBeforeLast('.'))
        if (targetSlot != null && fileSlot != null && targetSlot != fileSlot) {
            return "Slot mismatch in script: ${task.fileName} cannot flash ${task.partition}"
        }
    }
    return null
}

internal data class TerminalSideloadRun(
    val succeeded: Boolean,
    val errorMessage: String? = null
)

internal object TerminalSideloadCoordinator {
    suspend fun runUnderActiveLease(
        leaseHeld: Boolean,
        alreadyRunning: Boolean,
        onPrepare: () -> Unit = {},
        onFinish: () -> Unit = {},
        runner: suspend () -> Boolean
    ): TerminalSideloadRun {
        if (!leaseHeld) {
            return TerminalSideloadRun(false, "USB lease is not active")
        }
        if (alreadyRunning) {
            return TerminalSideloadRun(false, "Another sideload operation is already running")
        }
        onPrepare()
        return try {
            val ok = runner()
            if (ok) TerminalSideloadRun(true)
            else TerminalSideloadRun(false, "ADB Sideload failed")
        } finally {
            onFinish()
        }
    }
}
