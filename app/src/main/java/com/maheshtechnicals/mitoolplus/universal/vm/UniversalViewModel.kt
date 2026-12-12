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
import com.maheshtechnicals.mitoolplus.universal.fastboot.AdbSideloadState
import com.maheshtechnicals.mitoolplus.universal.fastboot.AdbUsbDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.DeviceInfo
import com.maheshtechnicals.mitoolplus.universal.fastboot.DeviceLogCollector
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootCapabilities
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootMode
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootResponse
import com.maheshtechnicals.mitoolplus.universal.fastboot.ResponseType
import com.maheshtechnicals.mitoolplus.universal.fastboot.SparseChunkHelper
import com.maheshtechnicals.mitoolplus.universal.script.ExecutionProgress
import com.maheshtechnicals.mitoolplus.universal.script.ExtractedPartitionItem
import com.maheshtechnicals.mitoolplus.universal.script.FlashExecutionState
import com.maheshtechnicals.mitoolplus.universal.script.FlashExecutor
import com.maheshtechnicals.mitoolplus.universal.script.FlashScriptParser
import com.maheshtechnicals.mitoolplus.universal.script.FlashTask
import com.maheshtechnicals.mitoolplus.universal.script.FlashingPhase
import com.maheshtechnicals.mitoolplus.universal.script.PartitionImageSource
import com.maheshtechnicals.mitoolplus.universal.script.RomZipExtractor
import com.maheshtechnicals.mitoolplus.universal.script.SavedExtractedFile
import com.maheshtechnicals.mitoolplus.universal.script.SelectiveExtractionResult
import com.maheshtechnicals.mitoolplus.universal.script.TaskStatus
import com.maheshtechnicals.mitoolplus.universal.script.TaskType
import com.maheshtechnicals.mitoolplus.universal.script.ZipExtractionProgress
import com.maheshtechnicals.mitoolplus.universal.script.ZipPartitionEntry
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

enum class RomWizardStep {
    BOOT_SELECTION,
    WIPE_DATA,
    CUSTOM_PARTITIONS,
    VBMETA_VERITY,
    SUMMARY
}

data class PartitionFileOverride(
    val id: String,
    val targetStem: String,
    val fileName: String,
    val fileSize: Long,
    val cachedFile: File,
    val uri: Uri
)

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

    init {
        UsbHub.start(context)
        flashExecutor.addLog("Universal Flasher ready")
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
        _workspaceBanner.value = _workspaceBanner.value.copy(visible = false)
    }

    fun scanDevices(force: Boolean = false) {
        usbManager.scanForConnectedDevices(userTriggered = force)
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
    }

    private fun resetWizardForNewRom() {
        _romWizardStep.value = RomWizardStep.BOOT_SELECTION
        _selectedRomSlot.value = "a"
        _rebootAfterFlash.value = true
        _postFlashRebootTarget.value = "system"
        _wipeDataEnabled.value = false
        _disableVbmetaVerity.value = false
    }

    fun setPostFlashRebootOption(enabled: Boolean, target: String = _postFlashRebootTarget.value) {
        _rebootAfterFlash.value = enabled
        _postFlashRebootTarget.value = if (target.equals("bootloader", true)) "bootloader" else "system"
        if (basePartitionImages.isNotEmpty() || baseScriptTasks != null) rebuildActiveTasks()
    }

    fun setSelectedRomSlot(slot: String) {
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
                if (stem.isNotBlank()) loadedStems.add(stem)
            }
        }
        return (loadedStems + defaults).distinct()
    }

    // ---- ROM Overrides & Task Builder ----

    fun addOrReplacePartitionFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val overrideDir = File(context.cacheDir, "custom_overrides").apply { if (!exists()) mkdirs() }
                val current = _partitionOverrides.value.toMutableList()
                var addedCount = 0

                for (uri in uris) {
                    val (rawName, _) = resolveFileNameAndSize(uri)
                    val safeName = if (rawName.isNotBlank() && rawName != "unknown.img") rawName else "partition.img"
                    val targetStem = FlashScriptParser.normalizePartitionStem(safeName)
                    val id = UUID.randomUUID().toString()
                    val destFile = File(overrideDir, "${id.take(8)}_$safeName")

                    val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                        destFile.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
                        true
                    } ?: false

                    if (!copied || !destFile.exists() || destFile.length() == 0L) {
                        destFile.delete()
                        flashExecutor.addLog("✗ Cannot read $safeName")
                        continue
                    }

                    current.filter { it.targetStem == targetStem }.forEach { old ->
                        runCatching { old.cachedFile.delete() }
                    }
                    current.removeAll { it.targetStem == targetStem }

                    current.add(
                        PartitionFileOverride(
                            id = id,
                            targetStem = targetStem,
                            fileName = safeName,
                            fileSize = destFile.length(),
                            cachedFile = destFile,
                            uri = Uri.fromFile(destFile)
                        )
                    )
                    addedCount++
                }

                if (addedCount > 0) {
                    _partitionOverrides.value = current
                    syncOverridesToWorkspaceAndMap()
                    rebuildActiveTasks()
                }
            } catch (e: Exception) {
                flashExecutor.addLog("✗ File override error: ${e.message}")
            }
        }
    }

    fun remapPartitionOverride(overrideId: String, newTargetStem: String) {
        val cleanStem = FlashScriptParser.normalizePartitionStem(newTargetStem)
        if (cleanStem.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val current = _partitionOverrides.value.toMutableList()
            val targetIdx = current.indexOfFirst { it.id == overrideId }
            if (targetIdx < 0) return@launch

            val targetItem = current[targetIdx].copy(targetStem = cleanStem)
            current.forEachIndexed { idx, item ->
                if (idx != targetIdx && item.targetStem == cleanStem) runCatching { item.cachedFile.delete() }
            }
            current.removeAll { it.id != overrideId && it.targetStem == cleanStem }
            val updatedIdx = current.indexOfFirst { it.id == overrideId }
            if (updatedIdx >= 0) current[updatedIdx] = targetItem

            _partitionOverrides.value = current
            syncOverridesToWorkspaceAndMap()
            rebuildActiveTasks()
        }
    }

    fun removePartitionOverride(overrideId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val current = _partitionOverrides.value.toMutableList()
            val removed = current.firstOrNull { it.id == overrideId } ?: return@launch
            runCatching { removed.cachedFile.delete() }
            current.removeAll { it.id == overrideId }
            _partitionOverrides.value = current
            syncOverridesToWorkspaceAndMap()
            rebuildActiveTasks()
        }
    }

    fun clearPartitionOverrides() {
        viewModelScope.launch(Dispatchers.IO) {
            _partitionOverrides.value.forEach { runCatching { it.cachedFile.delete() } }
            _partitionOverrides.value = emptyList()
            File(context.cacheDir, "custom_overrides").deleteRecursively()
            syncOverridesToWorkspaceAndMap()
            rebuildActiveTasks()
        }
    }

    private fun syncOverridesToWorkspaceAndMap() {
        val extractedDir = File(context.getExternalFilesDir(null) ?: context.cacheDir, "uni_extracted_rom")
        val backupDir = File(context.cacheDir, "custom_overrides_backup")

        if (extractedDir.exists() && extractedDir.isDirectory && backupDir.exists()) {
            backupDir.listFiles()?.forEach { bak ->
                runCatching {
                    val stem = FlashScriptParser.normalizePartitionStem(bak.name)
                    extractedDir.listFiles()?.forEach { cur ->
                        if (cur.isFile && FlashScriptParser.normalizePartitionStem(cur.name) == stem) cur.delete()
                    }
                    bak.copyTo(File(extractedDir, bak.name), overwrite = true)
                }
            }
            backupDir.deleteRecursively()
        }

        activeFileMap.clear()
        activeFileMap.putAll(baseFileMap)

        for (ov in _partitionOverrides.value) {
            val stem = ov.targetStem
            var effectiveUri = ov.uri

            if (extractedDir.exists() && extractedDir.isDirectory) {
                val existingMatches = extractedDir.listFiles()?.filter { f ->
                    f.isFile && FlashScriptParser.normalizePartitionStem(f.name) == stem
                }.orEmpty()
                if (existingMatches.isNotEmpty()) {
                    if (!backupDir.exists()) backupDir.mkdirs()
                    existingMatches.forEach { orig ->
                        val bakDest = File(backupDir, orig.name)
                        if (!bakDest.exists()) runCatching { orig.copyTo(bakDest, overwrite = false) }
                        orig.delete()
                    }
                }
                val ext = ov.fileName.substringAfterLast('.', "img").lowercase()
                    .takeIf { it in setOf("img", "bin", "raw") } ?: "img"
                val destName = if (stem == "super_empty") "super_empty.img" else "$stem.$ext"
                val destFile = File(extractedDir, destName)
                runCatching {
                    ov.cachedFile.copyTo(destFile, overwrite = true)
                    effectiveUri = Uri.fromFile(destFile)
                }
            }

            val keys = buildList {
                add(stem); add("$stem.img"); add("$stem.bin"); add("$stem.raw")
                add("${stem}_a"); add("${stem}_b"); add("${stem}_a.img"); add("${stem}_b.img")
                add(ov.fileName); add(ov.fileName.lowercase())
                if (stem == "preloader") { add("preloader_raw"); add("preloader_raw.img") }
                if (stem == "super_empty") add("super_empty.img")
            }
            keys.forEach { k -> activeFileMap[k] = effectiveUri }
        }

        flashExecutor.setFileMap(activeFileMap)
    }

    private fun buildEffectiveImages(): Pair<List<PartitionImageSource>, Set<String>> {
        val overrides = _partitionOverrides.value
        val overrideStems = overrides.map { it.targetStem }.toSet()
        val filteredBase = basePartitionImages.filterNot { it.stem in overrideStems }
        val overrideImages = overrides.map { ov ->
            PartitionImageSource(ov.fileName, ov.uri, ov.fileSize, stemOverride = ov.targetStem)
        }
        return (filteredBase + overrideImages) to overrideStems
    }

    private fun rebuildActiveTasks() {
        val (effectiveImages, overrideStems) = buildEffectiveImages()
        val scriptBase = baseScriptTasks
        if (scriptBase != null) {
            val optionsApplied = applyUserOptionsToScriptTasks(scriptBase)
            val finalTasks = FlashScriptParser.applyVbmetaVerityOption(optionsApplied, _disableVbmetaVerity.value)
            _parsedTasks.value = finalTasks
            updateAnalysis(finalTasks)
            _hasVbmetaPartition.value = computeHasVbmetaPartition(effectiveImages, finalTasks)
            _extractedPartitions.value = RomZipExtractor.buildExtractedPartitionInventory(
                images = effectiveImages,
                plannedTasks = finalTasks,
                customOverrideStems = overrideStems
            )
            return
        }

        if (basePartitionImages.isNotEmpty()) {
            val hasSuperEmpty = effectiveImages.any { it.stem == "super_empty" }
            val generated = RomZipExtractor.generateSequenceFromImages(
                images = effectiveImages,
                targetSlot = _selectedRomSlot.value,
                wipeSuper = hasSuperEmpty,
                wipeData = _wipeDataEnabled.value,
                rebootAfterFlash = _rebootAfterFlash.value,
                rebootTarget = _postFlashRebootTarget.value
            )
            val finalTasks = FlashScriptParser.applyVbmetaVerityOption(generated, _disableVbmetaVerity.value)
            _parsedTasks.value = finalTasks
            updateAnalysis(finalTasks)
            _hasVbmetaPartition.value = computeHasVbmetaPartition(effectiveImages, finalTasks)
            _extractedPartitions.value = RomZipExtractor.buildExtractedPartitionInventory(
                images = effectiveImages,
                plannedTasks = finalTasks,
                customOverrideStems = overrideStems
            )
            return
        }

        _parsedTasks.value = emptyList()
        _extractedPartitions.value = emptyList()
        _uniquePartitionCount.value = 0
        _hasVbmetaPartition.value = false
    }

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

        val activeLogicalSlot = if (_selectedRomSlot.value.equals("b", true)) "b" else "a"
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
            present != null && present.size > 1 && !pLow.endsWith("_$activeLogicalSlot")
        }

        val overrides = _partitionOverrides.value
        val superOverride = overrides.firstOrNull { it.targetStem == "super_empty" }
        val superFromRom = basePartitionImages.firstOrNull { it.stem == "super_empty" }
        val superFromMap = baseFileMap["super_empty.img"] ?: baseFileMap["super_empty"]
        val hasSuperEmptyAvailable = superOverride != null || superFromRom != null || superFromMap != null
        val hasMonolithicSuperFlash = mutable.any {
            it.type == TaskType.FLASH && it.partition.equals("super", true) && !FlashScriptParser.isWipeSuperTask(it)
        }

        if (!hasSuperEmptyAvailable || hasMonolithicSuperFlash) {
            mutable.removeAll { FlashScriptParser.isWipeSuperTask(it) }
        } else {
            val effectiveFileName = superOverride?.fileName ?: superFromRom?.name ?: "super_empty.img"
            val effectiveUri = superOverride?.uri ?: superFromRom?.uri ?: superFromMap
            val effectiveSize = superOverride?.fileSize ?: superFromRom?.size ?: 0L
            var replacedSuperWipe = false
            for (i in mutable.indices) {
                if (FlashScriptParser.isWipeSuperTask(mutable[i])) {
                    replacedSuperWipe = true
                    mutable[i] = mutable[i].copy(
                        fileName = effectiveFileName,
                        fileUri = effectiveUri,
                        fileSize = effectiveSize,
                        isFilePresent = true
                    )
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
            var replacedExisting = false
            for (i in mutable.indices) {
                val t = mutable[i]
                if (t.type == TaskType.FLASH && !FlashScriptParser.isWipeSuperTask(t) &&
                    FlashScriptParser.normalizePartitionStem(t.partition) == stem
                ) {
                    replacedExisting = true
                    mutable[i] = t.copy(fileName = ov.fileName, fileUri = ov.uri, fileSize = ov.fileSize, isFilePresent = true)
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
                    val targetPart = "${stem}_$activeLogicalSlot"
                    val pos = mutable.indexOfFirst { it.type == TaskType.SET_ACTIVE && it.phase == FlashingPhase.FINALIZATION }.let { if (it >= 0) it else mutable.size }
                    mutable.add(
                        pos,
                        FlashTask(0, TaskType.FLASH, "fastboot flash $targetPart ${ov.fileName}", targetPart, ov.fileName, ov.uri, ov.fileSize, phase = FlashingPhase.LOGICAL_DYNAMIC, isFilePresent = true)
                    )
                } else {
                    val targetSlots = if (stem == "preloader") listOf("a") else slotsToFlash
                    val pos = mutable.indexOfFirst { it.type == TaskType.REBOOT_FASTBOOT }
                        .let { if (it >= 0) it else mutable.indexOfFirst { t -> t.type == TaskType.FLASH && t.phase != FlashingPhase.FIRMWARE_BOOTLOADER } }
                        .let { if (it >= 0) it else mutable.size }
                    val newTasks = targetSlots.map { sl ->
                        FlashTask(0, TaskType.FLASH, "fastboot flash ${stem}_$sl ${ov.fileName}", "${stem}_$sl", ov.fileName, ov.uri, ov.fileSize, phase = FlashingPhase.FIRMWARE_BOOTLOADER, isFilePresent = true)
                    }
                    mutable.addAll(pos, newTasks)
                }
            }
        }

        mutable.removeAll { task ->
            task.type == TaskType.WIPE ||
                (task.type == TaskType.ERASE && task.partition.lowercase() in setOf("userdata", "metadata", "cache"))
        }
        if (_wipeDataEnabled.value) {
            mutable.add(FlashTask(0, TaskType.WIPE, "fastboot -w", phase = FlashingPhase.FINALIZATION))
        }
        if (_rebootAfterFlash.value) {
            val blTarget = _postFlashRebootTarget.value.equals("bootloader", true)
            mutable.add(
                FlashTask(
                    0,
                    if (blTarget) TaskType.REBOOT_BOOTLOADER else TaskType.REBOOT,
                    if (blTarget) "fastboot reboot bootloader" else "fastboot reboot",
                    phase = FlashingPhase.FINALIZATION
                )
            )
        }

        return mutable.mapIndexed { idx, t -> t.copy(id = idx + 1) }
    }

    fun clearLoadedRom() {
        _loadedScriptName.value = ""
        _loadedSourceKind.value = ""
        _parsedTasks.value = emptyList()
        _extractedPartitions.value = emptyList()
        _uniquePartitionCount.value = 0
        _zipProgress.value = ZipExtractionProgress()
        _hasVbmetaPartition.value = false
        resetWizardForNewRom()
        basePartitionImages = emptyList()
        baseScriptTasks = null
        baseFileMap.clear()
        File(context.cacheDir, "custom_overrides_backup").deleteRecursively()
        syncOverridesToWorkspaceAndMap()
        flashExecutor.resetProgress()
    }

    // ---- ROM Loaders ----

    fun extractAndFlashZip(zipUri: Uri) {
        _isLogExpanded.value = true
        _zipProgress.value = ZipExtractionProgress(isExtracting = true, statusMessage = "Reading ROM package...")
        viewModelScope.launch(Dispatchers.IO) {
            flashExecutor.resetProgress()
            File(context.cacheDir, "custom_overrides_backup").deleteRecursively()
            val fileName = resolveFileNameAndSize(zipUri).first

            val result = RomZipExtractor.extractRomZip(
                context = context,
                zipUri = zipUri,
                onLog = { line -> flashExecutor.addLog(line) }
            ) { progress ->
                _zipProgress.value = progress
            }

            if (result.success) {
                baseFileMap.clear()
                baseFileMap.putAll(result.fileMap)
                basePartitionImages = result.extractedImages.map {
                    PartitionImageSource(it.name, Uri.fromFile(it), it.length())
                }
                resetWizardForNewRom()
                syncOverridesToWorkspaceAndMap()

                if (result.detectedScriptFile != null) {
                    _loadedSourceKind.value = "zip"
                    _loadedScriptName.value = "${result.detectedScriptFile.name} (from $fileName)"
                    baseScriptTasks = FileInputStream(result.detectedScriptFile).use { FlashScriptParser.parseStream(it) }
                } else {
                    _loadedSourceKind.value = "zip"
                    _loadedScriptName.value = "Direct ZIP: $fileName"
                    baseScriptTasks = null
                }
                rebuildActiveTasks()
                _zipProgress.value = ZipExtractionProgress()
                flashExecutor.addLog("✓ Loaded $fileName (${_uniquePartitionCount.value} partitions)")
            } else {
                _zipProgress.value = ZipExtractionProgress()
                flashExecutor.addLog("✗ Extraction failed: ${result.errorMessage}")
                showWorkspaceBanner(false, result.errorMessage ?: "ZIP extraction failed")
            }
        }
    }

    fun loadRomZipFile(file: File) {
        if (!file.exists() || !file.isFile) {
            flashExecutor.addLog("✗ Invalid ZIP file selected")
            return
        }
        extractAndFlashZip(Uri.fromFile(file))
    }

    private fun registerScannedFileEntry(
        name: String,
        uri: Uri,
        size: Long,
        fileMap: MutableMap<String, Uri>,
        imageSources: MutableList<PartitionImageSource>
    ) {
        val noExt = if (name.contains('.')) name.substringBeforeLast('.') else name
        val clean = noExt.lowercase().removeSuffix("_a").removeSuffix("_b")
        fileMap[name] = uri; fileMap[name.lowercase()] = uri
        fileMap[noExt] = uri; fileMap[noExt.lowercase()] = uri
        fileMap[clean] = uri
        fileMap["$clean.img"] = uri; fileMap["$clean.bin"] = uri
        fileMap["${clean}_a"] = uri; fileMap["${clean}_b"] = uri
        fileMap["${clean}_a.img"] = uri; fileMap["${clean}_b.img"] = uri

        if (name.endsWith(".img", true) || name.endsWith(".bin", true) || name.endsWith(".raw", true)) {
            imageSources.add(PartitionImageSource(name = name, uri = uri, size = size))
        }
    }

    fun loadRomFolder(uri: Uri) {
        flashExecutor.resetProgress()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val folder = DocumentFile.fromTreeUri(context, uri)
                if (folder == null || !folder.isDirectory) {
                    flashExecutor.addLog("✗ Invalid ROM folder selected")
                    return@launch
                }
                val folderName = folder.name ?: "Extracted ROM"
                val fileMap = mutableMapOf<String, Uri>()
                val imageSources = mutableListOf<PartitionImageSource>()
                var detectedScript: DocumentFile? = null

                fun scanDir(dir: DocumentFile) {
                    for (file in dir.listFiles()) {
                        if (file.isDirectory) scanDir(file)
                        else {
                            val name = file.name ?: continue
                            registerScannedFileEntry(name, file.uri, file.length(), fileMap, imageSources)
                            if (name.endsWith(".bat", true) || name.endsWith(".sh", true)) {
                                if (detectedScript == null || name.contains("flash", true)) detectedScript = file
                            }
                        }
                    }
                }
                scanDir(folder)

                finishFolderLoad(folderName, fileMap, imageSources, detectedScript?.name) {
                    detectedScript?.uri?.let { sUri ->
                        context.contentResolver.openInputStream(sUri)?.use { FlashScriptParser.parseStream(it) }
                    }
                }
            } catch (e: Exception) {
                flashExecutor.addLog("✗ Error indexing folder: ${e.message}")
            }
        }
    }

    fun loadRomFromDirectory(dir: File) {
        flashExecutor.resetProgress()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (!dir.exists() || !dir.isDirectory) {
                    flashExecutor.addLog("✗ Invalid ROM folder path")
                    return@launch
                }
                val folderName = dir.name
                val fileMap = mutableMapOf<String, Uri>()
                val imageSources = mutableListOf<PartitionImageSource>()
                var detectedScript: File? = null

                fun scanDir(current: File) {
                    current.listFiles()?.forEach { file ->
                        if (file.isDirectory) scanDir(file)
                        else {
                            registerScannedFileEntry(file.name, Uri.fromFile(file), file.length(), fileMap, imageSources)
                            if (file.name.endsWith(".bat", true) || file.name.endsWith(".sh", true)) {
                                if (detectedScript == null || file.name.contains("flash", true)) detectedScript = file
                            }
                        }
                    }
                }
                scanDir(dir)

                finishFolderLoad(folderName, fileMap, imageSources, detectedScript?.name) {
                    detectedScript?.let { FileInputStream(it).use { s -> FlashScriptParser.parseStream(s) } }
                }
            } catch (e: Exception) {
                flashExecutor.addLog("✗ Error reading folder: ${e.message}")
            }
        }
    }

    fun loadRomFromUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                flashExecutor.resetProgress()
                val fileMap = mutableMapOf<String, Uri>()
                val imageSources = mutableListOf<PartitionImageSource>()
                var detectedScriptUri: Uri? = null
                var detectedScriptName: String? = null

                for (uri in uris) {
                    val (name, size) = resolveFileNameAndSize(uri)
                    registerScannedFileEntry(name, uri, size, fileMap, imageSources)
                    if (name.endsWith(".bat", true) || name.endsWith(".sh", true)) {
                        if (detectedScriptUri == null || name.contains("flash", true)) {
                            detectedScriptUri = uri
                            detectedScriptName = name
                        }
                    }
                }

                finishFolderLoad("Selected Files", fileMap, imageSources, detectedScriptName) {
                    detectedScriptUri?.let { sUri ->
                        context.contentResolver.openInputStream(sUri)?.use { FlashScriptParser.parseStream(it) }
                    }
                }
            } catch (e: Exception) {
                flashExecutor.addLog("✗ Error loading files: ${e.message}")
            }
        }
    }

    private fun finishFolderLoad(
        label: String,
        fileMap: Map<String, Uri>,
        imageSources: List<PartitionImageSource>,
        scriptName: String?,
        parseScript: () -> List<FlashTask>?
    ) {
        baseFileMap.clear()
        baseFileMap.putAll(fileMap)
        basePartitionImages = imageSources
        resetWizardForNewRom()
        syncOverridesToWorkspaceAndMap()

        val parsed = parseScript()
        baseScriptTasks = parsed
        _loadedSourceKind.value = "folder"
        _loadedScriptName.value = if (scriptName != null && parsed != null) "$scriptName (from $label)" else "$label (${imageSources.size} images)"
        rebuildActiveTasks()
        flashExecutor.addLog("✓ Loaded $label (${_uniquePartitionCount.value} partitions)")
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

    fun startFlashingScript() {
        requireFastbootDevice("Flash") ?: run {
            showWorkspaceBanner(false, "Bootloader or FastbootD not detected")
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
        flashExecutor.addLog("Plan: $wipeLabel • Slot ${_selectedRomSlot.value.uppercase()} • dm-verity: $avbLabel")

        val tasks = _parsedTasks.value
        viewModelScope.launch {
            val res = UsbHub.runExclusive("Universal ROM Flash") {
                val done = CompletableDeferred<Boolean>()
                flashExecutor.executeTasks(tasks, viewModelScope) { ok -> done.complete(ok) }
                done.await()
            }
            res.onFailure {
                showWorkspaceBanner(false, it.message ?: "Another operation is running")
            }.onSuccess { success ->
                if (success) {
                    RomZipExtractor.cleanupExtractedDirectory(context)
                    File(context.cacheDir, "custom_overrides_backup").deleteRecursively()
                    showWorkspaceBanner(true, "ROM Flashing completed (${_selectedRomSlot.value.uppercase()})")
                } else {
                    val errTxt = flashExecutor.progressFlow.value.statusMessage.ifBlank { "ROM Flashing failed" }
                    showWorkspaceBanner(false, errTxt)
                }
            }
        }
    }

    fun pauseExecution() = flashExecutor.pause()
    fun resumeExecution() = flashExecutor.resume()
    fun cancelExecution() = flashExecutor.cancel()
    fun clearLogs() = flashExecutor.clearLogs()

    // ---- Single Partition & Selective ZIP/Payload Extraction ----

    fun setSingleSelectedFile(uri: Uri) {
        _singleSelectedFileUri.value = uri
        val (name, size) = resolveFileNameAndSize(uri)
        _singleSelectedFileName.value = name
        _singleSelectedFileSize.value = size
        val detectedStem = FlashScriptParser.normalizePartitionStem(name)
        _singlePartitionName.value = detectedStem
        if (!detectedStem.startsWith("vbmeta")) _singleDisableVerity.value = false
    }

    fun setSinglePartitionTarget(stem: String) {
        val clean = FlashScriptParser.normalizePartitionStem(stem)
        _singlePartitionName.value = clean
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

        inspectZipJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val (resolvedName, _) = resolveFileNameAndSize(zipUri)
                if (inspectRequestToken.get() != token) return@launch
                val archiveName = resolvedName.takeIf { it.isNotBlank() && it != "unknown.img" } ?: initialName
                _inspectedZipName.value = archiveName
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
            _selectiveOutputTreeUri.value = null
            val archiveName = _inspectedZipName.value
            _selectiveOutputFolderLabel.value = if (archiveName.isNotBlank()) {
                "Downloads/MiToolPlus/${RomZipExtractor.sanitizeArchiveFolderName(archiveName)}"
            } else {
                "Downloads/MiToolPlus"
            }
            return
        }
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
        }
        val docName = DocumentFile.fromTreeUri(context, treeUri)?.name?.takeIf { it.isNotBlank() } ?: "Selected Folder"
        _selectiveOutputTreeUri.value = treeUri
        _selectiveOutputFolderLabel.value = docName
    }

    fun startSelectiveZipExtraction(selected: List<ZipPartitionEntry>) {
        if (selected.isEmpty() || isSelectiveExtracting.value) return
        val zipUri = inspectedZipUri ?: return
        val archiveName = _inspectedZipName.value.ifBlank { "rom_package.zip" }
        val outputTree = _selectiveOutputTreeUri.value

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

        selectiveExtractJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                flashExecutor.addLog("Extracting ${selected.size} image(s) from $archiveName...")
                val result = RomZipExtractor.extractSelectedPartitionsFromZip(
                    context = context,
                    zipUri = zipUri,
                    archiveDisplayName = archiveName,
                    selectedEntries = selected,
                    outputTreeUri = outputTree,
                    isCancelled = { isSelectiveCancelled },
                    onLog = { line -> flashExecutor.addLog(line) },
                    onProgress = { progress -> _selectiveExtractProgress.value = progress }
                )
                _selectiveExtractProgress.value = ZipExtractionProgress()
                when {
                    result.cancelled -> {
                        flashExecutor.addLog("✗ Extraction cancelled")
                        showWorkspaceBanner(false, "Extraction cancelled")
                    }
                    result.success -> {
                        _lastSelectiveExtractResult.value = result
                        val doneMsg = "Saved ${result.savedFiles.size} image(s) to ${result.destinationDisplayPath}"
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
        _selectiveExtractProgress.value = _selectiveExtractProgress.value.copy(statusMessage = "Cancelling extraction...")
        flashExecutor.addLog("Cancelling image extraction...")
    }

    fun clearLastSelectiveExtractResult() {
        _lastSelectiveExtractResult.value = null
    }

    fun loadExtractedImageForSingleFlash(saved: SavedExtractedFile) {
        _singleSelectedFileUri.value = saved.uri
        _singleSelectedFileName.value = saved.fileName
        _singleSelectedFileSize.value = saved.sizeBytes
        val detectedStem = FlashScriptParser.normalizePartitionStem(saved.fileName)
        _singlePartitionName.value = detectedStem
        if (!detectedStem.startsWith("vbmeta")) _singleDisableVerity.value = false
        flashExecutor.addLog("✓ Loaded ${saved.fileName} -> $detectedStem for flashing")
    }

    fun flashSinglePartition() {
        if (_isSinglePartitionFlashing.value) return
        val fileUri = _singleSelectedFileUri.value ?: return
        val fileName = _singleSelectedFileName.value
        val rawPartition = _singlePartitionName.value.ifBlank { FlashScriptParser.normalizePartitionStem(fileName) }
        val partitionStem = FlashScriptParser.normalizePartitionStem(rawPartition)
        val disableVerity = _singleDisableVerity.value && partitionStem.startsWith("vbmeta")

        if (UsbHub.isBusy.value) {
            showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"})")
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            UsbHub.runExclusive("Partition Flash ($partitionStem)") {
                var activeDevice = requireFastbootDevice("Flash") ?: return@runExclusive
                _isLogExpanded.value = true
                _isSinglePartitionFlashing.value = true
                _singlePartitionProgressPercent.value = 0
                _singlePartitionSpeedMb.value = 0.0

                var succeeded = true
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
                        _singlePartitionStatusText.value = "Wiping super partition..."
                        flashExecutor.addLog("Wiping super partition...")
                        activeDevice.sendCommand("snapshot-update:cancel")
                        val stream = context.contentResolver.openInputStream(fileUri)
                        if (stream != null) {
                            val dlResp = stream.use { s ->
                                activeDevice.downloadData(s, fileSize) { sent, total ->
                                    if (total > 0) _singlePartitionProgressPercent.value = ((sent * 100) / total).toInt().coerceIn(0, 100)
                                }
                            }
                            if (dlResp.isSuccess) {
                                // One reviewed command; no alternate destructive fallbacks.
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

                    if (isLogicalTarget && useFastbootd && usbManager.modeFlow.value == FastbootMode.BOOTLOADER) {
                        _singlePartitionStatusText.value = "Rebooting to FastbootD..."
                        flashExecutor.addLog("Rebooting to FastbootD...")
                        activeDevice.reboot("fastboot")
                        val fdDev = usbManager.waitForReconnection(expectedMode = FastbootMode.FASTBOOTD)
                        if (fdDev == null) {
                            succeeded = false
                            flashExecutor.addLog("✗ FastbootD reconnect timed out")
                            return@runExclusive
                        }
                        activeDevice = fdDev
                        flashExecutor.addLog("✓ Connected to FastbootD")
                    }

                    val currentSlot = usbManager.deviceInfoFlow.value?.currentSlot
                        ?.takeIf { it.equals("a", true) || it.equals("b", true) }?.lowercase()
                        ?: activeDevice.getVariable("current-slot")
                            ?.takeIf { it.equals("a", true) || it.equals("b", true) }?.lowercase()

                    var fallbackPart: String? = null
                    val targetPart = if (partitionStem == "super" || rawPartition.endsWith("_a", true) || rawPartition.endsWith("_b", true)) {
                        rawPartition.lowercase()
                    } else {
                        when (activeDevice.getVariable("has-slot:$partitionStem")?.lowercase()) {
                            "yes" -> "${partitionStem}_${currentSlot ?: "a"}"
                            "no" -> partitionStem
                            else -> if (currentSlot != null) {
                                fallbackPart = partitionStem
                                "${partitionStem}_$currentSlot"
                            } else {
                                fallbackPart = "${partitionStem}_a"
                                partitionStem
                            }
                        }
                    }

                    var activeTarget = targetPart
                    _singlePartitionStatusText.value = "Flashing $activeTarget..."
                    flashExecutor.addLog("Flashing $activeTarget...")

                    suspend fun prepareAndFlash(partName: String): FastbootResponse {
                        val logicalTarget = useFastbootd && FlashExecutor.isLogicalPartitionTarget(partName)
                        var targetPartSize = fileSize
                        if (logicalTarget) {
                            activeDevice.sendCommand("snapshot-update:cancel")
                            val hdr = ByteArray(28)
                            context.contentResolver.openInputStream(fileUri)?.use { s ->
                                var off = 0
                                while (off < 28) {
                                    val r = s.read(hdr, off, 28 - off)
                                    if (r <= 0) break
                                    off += r
                                }
                            }
                            targetPartSize = SparseChunkHelper.computeTargetPartitionSize(hdr, fileSize)
                            var resizeResp = activeDevice.sendCommand("resize-logical-partition:$partName:$targetPartSize")
                            if (!resizeResp.isSuccess) {
                                val p = resizeResp.payload.lowercase()
                                if (p.contains("not found") || p.contains("does not exist") || p.contains("no such") || p.contains("unknown partition")) {
                                    resizeResp = activeDevice.sendCommand("create-logical-partition:$partName:$targetPartSize")
                                }
                                val p2 = resizeResp.payload.lowercase()
                                if (!resizeResp.isSuccess && (p2.contains("no space") || p2.contains("not enough space"))) {
                                    val opp = if (partName.endsWith("_a")) "b" else "a"
                                    for (s in listOf("product", "system_ext", "system", "vendor", "vendor_dlkm", "odm_dlkm", "odm")) {
                                        activeDevice.sendCommand("delete-logical-partition:${s}_$opp")
                                    }
                                    resizeResp = activeDevice.sendCommand("resize-logical-partition:$partName:$targetPartSize")
                                    if (!resizeResp.isSuccess) {
                                        activeDevice.sendCommand("delete-logical-partition:$partName")
                                        resizeResp = activeDevice.sendCommand("create-logical-partition:$partName:$targetPartSize")
                                    }
                                }
                                if (!resizeResp.isSuccess) return resizeResp
                            }
                        }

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

                        if (!resp.isSuccess && (resp.type == ResponseType.TIMEOUT || resp.type == ResponseType.ERROR)) {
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
                } catch (e: Exception) {
                    succeeded = false
                    flashExecutor.addLog("✗ Error: ${e.message}")
                } finally {
                    _isSinglePartitionFlashing.value = false
                    if (succeeded) {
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
        viewModelScope.launch(Dispatchers.IO) {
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
        _sideloadProgress.value = _sideloadProgress.value.copy(statusMessage = "Cancelling ADB sideload...")
        flashExecutor.addLog("Cancelling ADB sideload...")
    }

    fun enterAdbSideloadMode() {
        if (isSideloading.value) return
        viewModelScope.launch(Dispatchers.IO) {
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
                val newMode = usbManager.waitForAnyReconnection(expectedMode = FastbootMode.ADB_SIDELOAD)
                if (newMode == FastbootMode.ADB_SIDELOAD) flashExecutor.addLog("✓ Connected in Recovery ADB Sideload mode")
                else flashExecutor.addLog("Note: Open 'Apply from ADB' on device recovery")
            } else if (mode.isBootloaderOrFastbootd) {
                val fb = usbManager.deviceFlow.value ?: return@launch
                flashExecutor.addLog("Rebooting to Recovery...")
                fb.reboot("recovery")
                val newMode = usbManager.waitForAnyReconnection(expectedMode = FastbootMode.ADB_RECOVERY)
                if (newMode == FastbootMode.ADB_SIDELOAD) flashExecutor.addLog("✓ Connected in Recovery ADB Sideload mode")
                else if (newMode == FastbootMode.ADB_RECOVERY) flashExecutor.addLog("✓ Connected in Recovery — enable ADB Sideload on phone")
            } else {
                showWorkspaceBanner(false, "Connect device in ADB, Recovery, or Fastboot first")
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
        sideloadJob = viewModelScope.launch(Dispatchers.IO) {
            UsbHub.runExclusive("ADB Sideload ($fileName)") {
                var tempSpoolFile: File? = null
                var effectiveBytes = _sideloadZipSize.value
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
                        _sideloadProgress.value = _sideloadProgress.value.copy(statusMessage = "Buffering package for sideload...")
                        val cacheDir = File(context.cacheDir, "sideload_tmp").apply { if (!exists()) mkdirs() }
                        val tmp = File(cacheDir, "sideload_pkg.zip")
                        context.contentResolver.openInputStream(zipUri)?.use { input ->
                            tmp.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
                        }
                        if (tmp.exists() && tmp.length() > 0L) {
                            tempSpoolFile = tmp
                            effectiveBytes = tmp.length()
                        }
                    }

                    if (effectiveBytes <= 0L) {
                        _sideloadProgress.value = AdbSideloadProgress(AdbSideloadState.FAILED, fileName, statusMessage = "ZIP file is empty or unreadable")
                        showWorkspaceBanner(false, "Cannot read $fileName")
                        return@runExclusive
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

                    if (isSideloadCancelled) {
                        _sideloadProgress.value = _sideloadProgress.value.copy(state = AdbSideloadState.CANCELLED, statusMessage = "Sideload cancelled")
                        showWorkspaceBanner(false, "ADB Sideload cancelled")
                    } else if (ok) {
                        _sideloadProgress.value = _sideloadProgress.value.copy(state = AdbSideloadState.COMPLETED, percent = 100, uniqueBytesSent = effectiveBytes, totalBytes = effectiveBytes, statusMessage = msg)
                        flashExecutor.addLog("✓ $msg ($fileName)")
                        showWorkspaceBanner(true, "ADB Sideload completed ($fileName)")
                    } else {
                        _sideloadProgress.value = _sideloadProgress.value.copy(state = AdbSideloadState.FAILED, statusMessage = msg)
                        flashExecutor.addLog("✗ Sideload failed: $msg")
                        showWorkspaceBanner(false, msg.ifBlank { "ADB Sideload failed" })
                    }
                } catch (e: Exception) {
                    val err = e.message ?: "Sideload error"
                    _sideloadProgress.value = _sideloadProgress.value.copy(state = AdbSideloadState.FAILED, statusMessage = err)
                    flashExecutor.addLog("✗ Sideload error: $err")
                    showWorkspaceBanner(false, err)
                } finally {
                    runCatching {
                        tempSpoolFile?.delete()
                        File(context.cacheDir, "sideload_tmp").deleteRecursively()
                    }
                }
            }.onFailure {
                showWorkspaceBanner(false, it.message ?: "Another operation is running")
            }
        }
    }

    fun formatData() {
        if (_isFormattingData.value) return
        if (UsbHub.isBusy.value) {
            showWorkspaceBanner(false, "Another operation is running (${UsbHub.busyReason.value ?: "busy"})")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            UsbHub.runExclusive("Format Data") {
                val dev = requireFastbootDevice("Format data") ?: run {
                    showWorkspaceBanner(false, "Connect in Bootloader mode to format userdata")
                    return@runExclusive
                }
                _isFormattingData.value = true
                try {
                    flashExecutor.addLog("Formatting user data...")
                    val udResp = dev.erasePartition("userdata")
                    dev.erasePartition("metadata")
                    dev.erasePartition("cache")
                    if (udResp.isSuccess) {
                        flashExecutor.addLog("✓ Data formatted")
                        showWorkspaceBanner(true, "Userdata & metadata formatted")
                    } else {
                        val detail = udResp.payload.ifBlank { "Requires Bootloader mode" }
                        flashExecutor.addLog("✗ Format data failed: $detail")
                        showWorkspaceBanner(false, "Format failed: $detail")
                    }
                } finally {
                    _isFormattingData.value = false
                }
            }.onFailure {
                showWorkspaceBanner(false, it.message ?: "Another operation is running")
            }
        }
    }

    fun grabDeviceLogs() {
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

        grabLogsJob = viewModelScope.launch(Dispatchers.IO) {
            UsbHub.runExclusive("Grab Device Logs") {
                try {
                    val res = DeviceLogCollector.collectAndPackageLogs(
                        context = context,
                        mode = mode,
                        adbDevice = adb,
                        fastbootDevice = fb,
                        sessionLogs = sessionLogs,
                        isCancelled = { isGrabLogsCancelled },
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

    fun rebootDevice(target: String) {
        viewModelScope.launch(Dispatchers.IO) {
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
                    if (usbManager.waitForAnyReconnection(expectedMode = expectedMode) != FastbootMode.DISCONNECTED) {
                        flashExecutor.addLog("✓ Connected ($label)")
                    }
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
            dev.reboot(target)
            showWorkspaceBanner(true, "Rebooting to $label...")

            if (targetLower in setOf("fastboot", "fastbootd", "bootloader", "recovery")) {
                val expectedMode = when (targetLower) {
                    "fastboot", "fastbootd" -> FastbootMode.FASTBOOTD
                    "bootloader" -> FastbootMode.BOOTLOADER
                    "recovery" -> FastbootMode.ADB_RECOVERY
                    else -> null
                }
                if (usbManager.waitForAnyReconnection(expectedMode = expectedMode) != FastbootMode.DISCONNECTED) {
                    flashExecutor.addLog("✓ Connected ($label)")
                }
            }
        }
    }

    fun setActiveSlot(slot: String) {
        viewModelScope.launch(Dispatchers.IO) {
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
        }
    }

    // ---- Command Runner ----

    fun attachCommandFile(file: File) {
        if (file.exists() && file.isFile) attachCommandFile(Uri.fromFile(file))
    }

    fun attachCommandFile(uri: Uri) {
        val (name, size) = resolveFileNameAndSize(uri)
        _commandRunnerState.value = _commandRunnerState.value.copy(
            attachedUri = uri,
            attachedName = name,
            attachedSizeBytes = size
        )
    }

    fun clearAttachedCommandFile() {
        _commandRunnerState.value = _commandRunnerState.value.copy(
            attachedUri = null,
            attachedName = "",
            attachedSizeBytes = 0L
        )
    }

    fun clearCommandTerminal() {
        _commandRunnerState.value = _commandRunnerState.value.copy(
            status = CommandRunStatus.IDLE,
            statusText = "",
            lastCommand = "",
            terminalLines = emptyList()
        )
    }

    private fun appendTerminalLine(line: String) {
        flashExecutor.addLog(line)
        val cur = _commandRunnerState.value
        _commandRunnerState.value = cur.copy(terminalLines = (cur.terminalLines + line).takeLast(300))
    }

    fun executeCustomCommand(raw: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val mode = usbManager.modeFlow.value
            val rawTrim = raw.trim()
            if (rawTrim.isEmpty()) return@launch

            val attachedUri = _commandRunnerState.value.attachedUri
            val attachedName = _commandRunnerState.value.attachedName
            val attachedSize = _commandRunnerState.value.attachedSizeBytes

            _commandRunnerState.value = _commandRunnerState.value.copy(
                status = CommandRunStatus.RUNNING,
                statusText = "Running: $rawTrim",
                lastCommand = rawTrim
            )

            fun markSuccess(text: String) {
                _commandRunnerState.value = _commandRunnerState.value.copy(status = CommandRunStatus.SUCCESS, statusText = text)
                showWorkspaceBanner(true, text)
            }

            fun markFailed(text: String) {
                _commandRunnerState.value = _commandRunnerState.value.copy(status = CommandRunStatus.FAILED, statusText = text)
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
                    _sideloadZipUri.value = attachedUri
                    _sideloadZipName.value = attachedName.ifBlank { "package.zip" }
                    _sideloadZipSize.value = attachedSize
                    startAdbSideload()
                    markSuccess("Sideload started ($attachedName)")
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
                if (partName.isEmpty() || attachedUri == null) {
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
                if (mode == FastbootMode.FASTBOOTD && FlashExecutor.isLogicalPartitionTarget(partName)) {
                    dev.sendCommand("snapshot-update:cancel")
                    val hdr = ByteArray(28)
                    context.contentResolver.openInputStream(attachedUri)?.use { s -> s.read(hdr) }
                    val targetSz = SparseChunkHelper.computeTargetPartitionSize(hdr, fileSize)
                    if (!dev.sendCommand("resize-logical-partition:$partName:$targetSz").isSuccess) {
                        dev.sendCommand("create-logical-partition:$partName:$targetSz")
                    }
                }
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
                if (r1.isSuccess || r2.isSuccess || r3.isSuccess) markSuccess("Userdata wiped") else markFailed("Wipe failed")
                return@launch
            }
            if (clean.equals("help", true) || clean.equals("--help", true) || clean == "-h") {
                appendTerminalLine("Supported: flash <part>, erase <part>, -w, getvar [all], set_active <a|b>, reboot [bootloader|fastboot|recovery], wipe-super, delete/resize/create-logical-partition, oem <cmd>, flashing <cmd>")
                markSuccess("Help displayed")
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
                clean.startsWith("wipe-super", true) -> "update-super:super:wipe"
                clean.equals("snapshot-update cancel", true) || clean.equals("snapshot-update:cancel", true) -> "snapshot-update:cancel"
                clean.startsWith("delete-logical-partition ", true) -> "delete-logical-partition:" + clean.substring("delete-logical-partition ".length).trim()
                clean.startsWith("resize-logical-partition ", true) -> "resize-logical-partition:" + clean.substring("resize-logical-partition ".length).trim().replace(" ", ":")
                clean.startsWith("create-logical-partition ", true) -> "create-logical-partition:" + clean.substring("create-logical-partition ".length).trim().replace(" ", ":")
                else -> clean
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
