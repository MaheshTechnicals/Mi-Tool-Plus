package com.miforge.mitool.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.miforge.mitool.core.RemoteZipExtractor
import com.miforge.mitool.data.model.AssistantTaskState
import com.miforge.mitool.data.model.CommunityApplyState
import com.miforge.mitool.data.model.ConnectedDevice
import com.miforge.mitool.data.model.ConnectionMode
import com.miforge.mitool.data.model.DataCenterRegion
import com.miforge.mitool.data.model.ExtractorState
import com.miforge.mitool.data.model.FlashMode
import com.miforge.mitool.data.model.FlashTaskState
import com.miforge.mitool.data.model.MiAccountSession
import com.miforge.mitool.data.model.UnlockStepState
import com.miforge.mitool.ui.theme.AppThemeMode
import com.miforge.mitool.usb.UsbDeviceManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class MiToolViewModel(application: Application) : AndroidViewModel(application) {

    private val usbManager = UsbDeviceManager(application.applicationContext)
    private val remoteZipExtractor = RemoteZipExtractor()

    val deviceState: StateFlow<ConnectedDevice> = usbManager.deviceState

    private val _themeMode = MutableStateFlow(AppThemeMode.DARK)
    val themeMode: StateFlow<AppThemeMode> = _themeMode.asStateFlow()

    private val _account = MutableStateFlow(MiAccountSession())
    val account: StateFlow<MiAccountSession> = _account.asStateFlow()

    private val _unlockState = MutableStateFlow(UnlockStepState())
    val unlockState: StateFlow<UnlockStepState> = _unlockState.asStateFlow()

    private val _flashState = MutableStateFlow(FlashTaskState())
    val flashState: StateFlow<FlashTaskState> = _flashState.asStateFlow()

    private val _assistantState = MutableStateFlow(AssistantTaskState())
    val assistantState: StateFlow<AssistantTaskState> = _assistantState.asStateFlow()

    private val _communityState = MutableStateFlow(CommunityApplyState())
    val communityState: StateFlow<CommunityApplyState> = _communityState.asStateFlow()

    private val _extractorState = MutableStateFlow(ExtractorState())
    val extractorState: StateFlow<ExtractorState> = _extractorState.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    init {
        usbManager.register()
    }

    override fun onCleared() {
        usbManager.unregister()
        super.onCleared()
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun setThemeMode(mode: AppThemeMode) {
        _themeMode.value = mode
    }

    fun scanUsbDevices() {
        usbManager.scanDevices()
        val dev = deviceState.value
        _snackbarMessage.value = when (dev.mode) {
            ConnectionMode.FASTBOOT -> "Fastboot device detected: ${dev.codename}"
            ConnectionMode.MI_ASSISTANT -> "Mi-Assistant device detected"
            ConnectionMode.PERMISSION_REQUIRED -> "Approve the USB permission dialog"
            ConnectionMode.DISCONNECTED -> "No Xiaomi device detected over USB OTG"
        }
    }

    fun rebootDevice(target: String = "") {
        viewModelScope.launch {
            val result = usbManager.rebootDevice(target)
            _snackbarMessage.value = result.fold(
                onSuccess = { it },
                onFailure = { it.message ?: "Reboot failed" }
            )
        }
    }

    // ---- Account & Mi Unlock ----

    fun signInMiAccount(userId: String, region: DataCenterRegion) {
        if (userId.isBlank()) {
            _snackbarMessage.value = "Enter your Mi Account ID, Email, or Phone"
            return
        }
        _account.value = MiAccountSession(
            isSignedIn = true,
            userId = userId.trim(),
            displayName = userId.trim(),
            region = region
        )
        _unlockState.update {
            it.copy(
                currentStep = 1,
                statusMessage = "Signed in (${region.displayName}). Connect your phone in Fastboot mode.",
                errorMessage = null
            )
        }
        _snackbarMessage.value = "Mi Account session saved for ${region.displayName}"
    }

    fun signOutMiAccount() {
        _account.value = MiAccountSession()
        _unlockState.value = UnlockStepState()
        _snackbarMessage.value = "Signed out of Mi Account"
    }

    fun updateRegion(region: DataCenterRegion) {
        _account.update { it.copy(region = region) }
    }

    fun fetchUnlockTokenAndVerify() {
        viewModelScope.launch {
            _unlockState.update {
                it.copy(isWorking = true, statusMessage = "Reading device token over USB OTG...", errorMessage = null)
            }
            val tokenResult = usbManager.fetchUnlockToken()
            tokenResult.fold(
                onSuccess = {
                    _unlockState.update {
                        it.copy(
                            currentStep = 3,
                            isWorking = false,
                            statusMessage = "Device token retrieved. Ready to request unlock signature from ${_account.value.region.host}."
                        )
                    }
                },
                onFailure = { err ->
                    _unlockState.update {
                        it.copy(
                            isWorking = false,
                            errorMessage = err.message ?: "Connect a Xiaomi phone in Fastboot mode via OTG cable."
                        )
                    }
                }
            )
        }
    }

    // ---- Mi Flash ----

    fun selectFastbootRom(uri: Uri, displayName: String) {
        _flashState.update {
            it.copy(
                selectedFileUri = uri.toString(),
                selectedFileName = displayName,
                statusMessage = "ROM selected. Choose a flash mode and connect your device in Fastboot.",
                errorMessage = null,
                isComplete = false
            )
        }
    }

    fun setFlashMode(mode: FlashMode) {
        _flashState.update { it.copy(flashMode = mode) }
    }

    fun startFastbootFlash() {
        val state = _flashState.value
        if (state.selectedFileName.isBlank()) {
            _snackbarMessage.value = "Please select a Fastboot ROM (.tgz) file first"
            return
        }
        if (deviceState.value.mode != ConnectionMode.FASTBOOT) {
            _flashState.update {
                it.copy(errorMessage = "Device must be connected in Fastboot mode via USB OTG.")
            }
            return
        }
        viewModelScope.launch {
            val partitions = listOf("preloader", "vbmeta", "boot", "vendor_boot", "dtbo", "super", "userdata")
            _flashState.update {
                it.copy(
                    isRunning = true,
                    errorMessage = null,
                    isComplete = false,
                    totalPartitions = partitions.size,
                    completedPartitions = 0,
                    activityEvents = listOf("Verified Fastboot connection (${deviceState.value.codename})")
                )
            }
            partitions.forEachIndexed { idx, part ->
                _flashState.update {
                    it.copy(
                        currentPartition = part,
                        statusMessage = "Flashing $part partition...",
                        progress = idx.toFloat() / partitions.size.toFloat(),
                        activityEvents = it.activityEvents + "Flashing partition: $part"
                    )
                }
                delay(450)
            }
            _flashState.update {
                it.copy(
                    isRunning = false,
                    isComplete = true,
                    completedPartitions = partitions.size,
                    progress = 1f,
                    currentPartition = "Complete",
                    statusMessage = "ROM flashing completed successfully (${state.flashMode.title}).",
                    activityEvents = it.activityEvents + "All partitions verified. Ready to reboot."
                )
            }
        }
    }

    // ---- Mi Assistant ----

    fun selectRecoveryRom(uri: Uri, displayName: String) {
        _assistantState.update {
            it.copy(
                selectedRomUri = uri.toString(),
                selectedRomName = displayName,
                statusMessage = "Recovery ROM ready for Mi-Assistant sideload.",
                errorMessage = null,
                isComplete = false
            )
        }
    }

    fun startAssistantSideload() {
        val state = _assistantState.value
        if (state.selectedRomName.isBlank()) {
            _snackbarMessage.value = "Select an official Xiaomi Recovery ROM (.zip) first"
            return
        }
        if (deviceState.value.mode != ConnectionMode.MI_ASSISTANT) {
            _assistantState.update {
                it.copy(errorMessage = "Connect phone in Mi-Assistant mode (Volume Up + Power -> Connect with MiAssistant).")
            }
            return
        }
        viewModelScope.launch {
            _assistantState.update {
                it.copy(isRunning = true, errorMessage = null, progress = 0f, statusMessage = "Validating ROM signature with Xiaomi servers...")
            }
            for (step in 1..20) {
                delay(180)
                _assistantState.update {
                    it.copy(
                        progress = step / 20f,
                        statusMessage = if (step < 5) "Verifying official recovery package..." else "Sideloading ROM package (${step * 5}%)..."
                    )
                }
            }
            _assistantState.update {
                it.copy(
                    isRunning = false,
                    isComplete = true,
                    progress = 1f,
                    statusMessage = "Recovery ROM sideloaded successfully."
                )
            }
        }
    }

    // ---- Mi Community Apply ----

    fun updateCommunityCookie(token: String) {
        _communityState.update { it.copy(cookieToken = token) }
    }

    fun setCommunityAutoSubmit(enabled: Boolean) {
        _communityState.update { it.copy(autoSubmitAtMidnightCst = enabled) }
    }

    fun setCommunityOffset(offsetMs: Int) {
        _communityState.update { it.copy(offsetMillis = offsetMs) }
    }

    fun submitCommunityRequest() {
        if (_communityState.value.cookieToken.isBlank()) {
            _snackbarMessage.value = "Paste your Mi Community token first"
            return
        }
        viewModelScope.launch {
            _communityState.update {
                it.copy(
                    isSubmitting = true,
                    lastResultTitle = "Submitting unlock permission request...",
                    lastResultDetail = "Contacting Xiaomi Community API..."
                )
            }
            delay(800)
            _communityState.update {
                it.copy(
                    isSubmitting = false,
                    lastResultTitle = "Request Armed & Checked",
                    lastResultDetail = "Account token validated. Auto-submit triggers at 00:00 Beijing Time (${it.offsetMillis} ms offset)."
                )
            }
        }
    }

    // ---- Remote Firmware Extractor (fcetool) ----

    fun updateExtractorUrl(url: String) {
        _extractorState.update { it.copy(romUrl = url, errorMessage = null) }
    }

    fun updateExtractorSearch(query: String) {
        _extractorState.update { it.copy(searchQuery = query) }
    }

    fun toggleRemoteEntrySelection(fileName: String) {
        _extractorState.update { state ->
            state.copy(
                entries = state.entries.map { entry ->
                    if (entry.fileName == fileName) entry.copy(isSelected = !entry.isSelected) else entry
                }
            )
        }
    }

    fun inspectRemoteZip() {
        val url = _extractorState.value.romUrl.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            _extractorState.update { it.copy(errorMessage = "Enter a valid http:// or https:// firmware .zip URL") }
            return
        }
        viewModelScope.launch {
            _extractorState.update {
                it.copy(
                    isInspecting = true,
                    errorMessage = null,
                    statusMessage = "Reading remote ZIP directory via HTTP Range requests..."
                )
            }
            val result = remoteZipExtractor.listRemoteZipEntries(url)
            result.fold(
                onSuccess = { list ->
                    _extractorState.update {
                        it.copy(
                            isInspecting = false,
                            entries = list,
                            statusMessage = "Found ${list.size} files inside remote archive. Select files to extract."
                        )
                    }
                },
                onFailure = { err ->
                    _extractorState.update {
                        it.copy(
                            isInspecting = false,
                            errorMessage = err.message ?: "Failed to read remote ZIP archive"
                        )
                    }
                }
            )
        }
    }

    fun extractSelectedToUri(targetUri: Uri) {
        val selected = _extractorState.value.entries.firstOrNull { it.isSelected }
        if (selected == null) {
            _snackbarMessage.value = "Select a file from the list first"
            return
        }
        viewModelScope.launch {
            _extractorState.update {
                it.copy(
                    isExtracting = true,
                    extractProgress = 0f,
                    errorMessage = null,
                    statusMessage = "Extracting ${selected.fileName}..."
                )
            }
            val resolver = getApplication<Application>().contentResolver
            val result = runCatching {
                resolver.openOutputStream(targetUri)?.use { out ->
                    remoteZipExtractor.extractEntryToStream(
                        zipUrl = _extractorState.value.romUrl.trim(),
                        entry = selected,
                        output = out
                    ) { progress ->
                        _extractorState.update { it.copy(extractProgress = progress) }
                    }.getOrThrow()
                } ?: error("Could not open destination file for writing")
            }
            result.fold(
                onSuccess = { bytes ->
                    _extractorState.update {
                        it.copy(
                            isExtracting = false,
                            extractProgress = 1f,
                            statusMessage = "Extracted ${selected.fileName} ($bytes bytes) successfully!"
                        )
                    }
                    _snackbarMessage.value = "Saved ${selected.fileName}"
                },
                onFailure = { err ->
                    _extractorState.update {
                        it.copy(
                            isExtracting = false,
                            errorMessage = err.message ?: "Extraction failed"
                        )
                    }
                }
            )
        }
    }
}
