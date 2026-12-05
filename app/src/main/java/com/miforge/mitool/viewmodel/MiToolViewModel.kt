package com.miforge.mitool.viewmodel

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.CookieManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.miforge.mitool.core.FormatUtils
import com.miforge.mitool.core.RecoveryRomInspector
import com.miforge.mitool.core.RemoteZipExtractor
import com.miforge.mitool.core.TgzInspectionResult
import com.miforge.mitool.core.TgzRomParser
import com.miforge.mitool.core.XiaomiCommunityClient
import com.miforge.mitool.core.XiaomiCookieParser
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
import com.miforge.mitool.data.repository.SettingsRepository
import com.miforge.mitool.ui.theme.AppThemeMode
import com.miforge.mitool.usb.UsbDeviceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MiToolViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepo = SettingsRepository(application.applicationContext)
    private val usbManager = UsbDeviceManager(application.applicationContext)
    private val remoteZipExtractor = RemoteZipExtractor()
    private val communityClient = XiaomiCommunityClient()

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

    private var cachedTgzInspection: TgzInspectionResult? = null
    private var flashJob: Job? = null
    private var sideloadJob: Job? = null
    private var communityArmJob: Job? = null

    private var currentDeviceId: String = ""

    init {
        usbManager.register()
        viewModelScope.launch {
            val saved = settingsRepo.settingsFlow.first()
            currentDeviceId = saved.deviceId.ifBlank { settingsRepo.ensureDeviceId() }
            _themeMode.value = saved.themeMode
            _account.value = saved.account.copy(deviceId = currentDeviceId)
            if (saved.account.isSignedIn) {
                _unlockState.update {
                    it.copy(
                        currentStep = 1,
                        statusMessage = "Restored session for ${saved.account.displayName} (${saved.account.region.displayName})."
                    )
                }
            }
            _communityState.update {
                it.copy(
                    cookieToken = saved.communityToken,
                    autoSubmitAtMidnightCst = saved.communityAutoSubmit,
                    offsetMillis = saved.communityOffsetMillis,
                    lastResultTitle = if (saved.communityToken.isNotBlank()) "Xiaomi Token Linked" else it.lastResultTitle,
                    lastResultDetail = if (saved.communityToken.isNotBlank()) {
                        "Community unlock token ready (${XiaomiCookieParser.maskTokenPreview(saved.communityToken)})."
                    } else {
                        it.lastResultDetail
                    }
                )
            }
        }
    }

    override fun onCleared() {
        flashJob?.cancel()
        sideloadJob?.cancel()
        communityArmJob?.cancel()
        usbManager.unregister()
        super.onCleared()
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun showMessage(message: String) {
        _snackbarMessage.value = message
    }

    fun setThemeMode(mode: AppThemeMode) {
        _themeMode.value = mode
        viewModelScope.launch { settingsRepo.setThemeMode(mode) }
    }

    fun scanUsbDevices() {
        viewModelScope.launch {
            val dev = usbManager.scanDevicesAndInspect()
            _snackbarMessage.value = when (dev.mode) {
                ConnectionMode.FASTBOOT -> "Fastboot device detected: ${dev.codename}"
                ConnectionMode.MI_ASSISTANT -> "Mi-Assistant device detected"
                ConnectionMode.PERMISSION_REQUIRED -> "Approve the USB permission dialog"
                ConnectionMode.DISCONNECTED -> "No Xiaomi device detected over USB OTG"
            }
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

    fun completeWebViewLogin(userId: String?, serviceToken: String) {
        val cleanToken = serviceToken.trim()
        if (cleanToken.isBlank()) return
        val resolvedName = userId?.takeIf { it.isNotBlank() } ?: "Xiaomi Account"
        val region = _account.value.region

        _account.value = MiAccountSession(
            isSignedIn = true,
            userId = resolvedName,
            displayName = resolvedName,
            region = region,
            verificationMethod = "Xiaomi WebView",
            communityToken = cleanToken,
            deviceId = currentDeviceId
        )
        _unlockState.update {
            it.copy(
                currentStep = 1,
                statusMessage = "Signed in via Xiaomi WebView (${region.displayName}). Connect your phone in Fastboot mode.",
                errorMessage = null
            )
        }
        _communityState.update {
            it.copy(
                cookieToken = cleanToken,
                errorMessage = null,
                lastResultTitle = "Xiaomi Account Connected",
                lastResultDetail = "Unlock token auto-captured (${XiaomiCookieParser.maskTokenPreview(cleanToken)}). Ready to check status or arm 00:00 CST."
            )
        }
        viewModelScope.launch {
            settingsRepo.saveAccountSession(
                userId = resolvedName,
                region = region,
                method = "Xiaomi WebView",
                communityToken = cleanToken
            )
        }
        _snackbarMessage.value = "Xiaomi Account signed in & unlock token linked!"
    }

    fun signInMiAccount(userId: String, region: DataCenterRegion) {
        val trimmed = userId.trim()
        if (trimmed.isBlank()) {
            _snackbarMessage.value = "Enter your Mi Account ID, Email, or Phone"
            return
        }
        _account.value = _account.value.copy(
            isSignedIn = true,
            userId = trimmed,
            displayName = trimmed,
            region = region,
            verificationMethod = "Manual ID"
        )
        _unlockState.update {
            it.copy(
                currentStep = 1,
                statusMessage = "Signed in (${region.displayName}). Connect your phone in Fastboot mode.",
                errorMessage = null
            )
        }
        viewModelScope.launch { settingsRepo.saveAccountSession(trimmed, region, method = "Manual ID") }
        _snackbarMessage.value = "Mi Account session saved for ${region.displayName}"
    }

    fun signOutMiAccount() {
        cancelArmedAutoSubmit()
        _account.value = MiAccountSession(deviceId = currentDeviceId)
        _unlockState.value = UnlockStepState()
        _communityState.update {
            it.copy(
                cookieToken = "",
                isApproved = false,
                isArmed = false,
                armedCountdown = "",
                lastResultTitle = "No request submitted yet",
                lastResultDetail = "Quota resets daily at 00:00 Beijing Time (UTC+8)"
            )
        }
        runCatching {
            CookieManager.getInstance().apply {
                removeAllCookies(null)
                flush()
            }
        }
        viewModelScope.launch { settingsRepo.clearAccountSession() }
        _snackbarMessage.value = "Signed out of Xiaomi Account"
    }

    fun updateRegion(region: DataCenterRegion) {
        _account.update { it.copy(region = region) }
        viewModelScope.launch { settingsRepo.updateRegion(region) }
    }

    fun fetchUnlockTokenAndVerify() {
        if (!_account.value.isSignedIn) {
            _unlockState.update {
                it.copy(errorMessage = "Complete Step 1: Sign in with your Mi Account first.")
            }
            return
        }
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
                            statusMessage = "Device token retrieved from Fastboot. Ready for signature verification at ${_account.value.region.host}."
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
                isInspecting = true,
                romValid = false,
                detectedScripts = emptyList(),
                detectedSteps = emptyList(),
                statusMessage = "Inspecting Fastboot ROM archive...",
                errorMessage = null,
                isComplete = false
            )
        }
        viewModelScope.launch {
            val resolver = getApplication<Application>().contentResolver
            val inspectionResult = withContext(Dispatchers.IO) {
                runCatching {
                    resolver.openInputStream(uri)?.use { stream ->
                        TgzRomParser.inspectTgz(stream)
                    } ?: error("Unable to open selected ROM file")
                }
            }
            inspectionResult.fold(
                onSuccess = { inspection ->
                    cachedTgzInspection = inspection
                    val steps = TgzRomParser.resolveFlashSteps(inspection, _flashState.value.flashMode)
                    if (steps.isEmpty()) {
                        _flashState.update {
                            it.copy(
                                isInspecting = false,
                                romValid = false,
                                errorMessage = "No Fastboot images or flash scripts found inside $displayName."
                            )
                        }
                    } else {
                        _flashState.update {
                            it.copy(
                                isInspecting = false,
                                romValid = true,
                                detectedScripts = inspection.scripts.keys.sorted(),
                                detectedSteps = steps,
                                totalPartitions = steps.size,
                                statusMessage = "Verified $displayName (${steps.size} partition steps ready)."
                            )
                        }
                    }
                },
                onFailure = { err ->
                    cachedTgzInspection = null
                    _flashState.update {
                        it.copy(
                            isInspecting = false,
                            romValid = false,
                            errorMessage = "Invalid Fastboot archive: ${err.message ?: "unreadable .tgz"}"
                        )
                    }
                }
            )
        }
    }

    fun setFlashMode(mode: FlashMode) {
        val updatedSteps = cachedTgzInspection?.let { TgzRomParser.resolveFlashSteps(it, mode) }
            ?: _flashState.value.detectedSteps
        _flashState.update {
            it.copy(
                flashMode = mode,
                detectedSteps = updatedSteps,
                totalPartitions = updatedSteps.size
            )
        }
    }

    fun startFastbootFlash() {
        val state = _flashState.value
        if (state.selectedFileUri.isBlank()) {
            _snackbarMessage.value = "Please select a Fastboot ROM (.tgz) file first"
            return
        }
        if (!state.romValid || state.detectedSteps.isEmpty()) {
            _flashState.update {
                it.copy(errorMessage = state.errorMessage ?: "Select a valid Xiaomi Fastboot ROM (.tgz) containing partition images.")
            }
            return
        }
        if (deviceState.value.mode != ConnectionMode.FASTBOOT) {
            _flashState.update {
                it.copy(errorMessage = "Device must be connected in Fastboot mode via USB OTG.")
            }
            return
        }

        val steps = state.detectedSteps
        val uri = Uri.parse(state.selectedFileUri)
        val neededImages = steps.map { it.imageFileName }.toSet()

        flashJob?.cancel()
        flashJob = viewModelScope.launch {
            _flashState.update {
                it.copy(
                    isRunning = true,
                    errorMessage = null,
                    isComplete = false,
                    totalPartitions = steps.size,
                    completedPartitions = 0,
                    progress = 0f,
                    statusMessage = "Streaming partition images from ${state.selectedFileName}...",
                    activityEvents = listOf("Verified Fastboot connection (${deviceState.value.codename}) • Mode: ${state.flashMode.scriptName}")
                )
            }

            val resolver = getApplication<Application>().contentResolver
            val flashResult = withContext(Dispatchers.IO) {
                runCatching {
                    val imagesByName = mutableMapOf<String, ByteArray>()
                    resolver.openInputStream(uri)?.use { stream ->
                        TgzRomParser.streamSelectedImages(stream, neededImages) { imageName, bytes ->
                            if (!isActive) error("Flashing cancelled")
                            imagesByName[imageName] = bytes
                        }
                    } ?: error("Could not reopen Fastboot ROM archive")

                    steps.forEachIndexed { idx, step ->
                        if (!isActive) error("Flashing cancelled by user")
                        val imgBytes = imagesByName[step.imageFileName]
                            ?: error("Missing image ${step.imageFileName} in archive")

                        _flashState.update {
                            it.copy(
                                currentPartition = step.partition,
                                completedPartitions = idx,
                                statusMessage = "Flashing ${step.partition} (${FormatUtils.formatBytes(imgBytes.size.toLong())})...",
                                activityEvents = it.activityEvents + "Flashing ${step.partition} <- ${step.imageFileName}"
                            )
                        }

                        usbManager.flashPartitionBytes(step.partition, imgBytes) { partProg ->
                            val overall = (idx + partProg) / steps.size.toFloat()
                            _flashState.update { it.copy(progress = overall.coerceIn(0f, 1f)) }
                        }.getOrThrow()
                    }
                }
            }

            flashResult.fold(
                onSuccess = {
                    _flashState.update {
                        it.copy(
                            isRunning = false,
                            isComplete = true,
                            completedPartitions = steps.size,
                            progress = 1f,
                            currentPartition = "Complete",
                            statusMessage = "ROM flashing completed successfully (${state.flashMode.title}).",
                            activityEvents = it.activityEvents + "All ${steps.size} partitions flashed successfully."
                        )
                    }
                },
                onFailure = { err ->
                    _flashState.update {
                        it.copy(
                            isRunning = false,
                            errorMessage = err.message ?: "Fastboot flashing failed"
                        )
                    }
                }
            )
        }
    }

    fun cancelFastbootFlash() {
        flashJob?.cancel()
        flashJob = null
        _flashState.update {
            it.copy(isRunning = false, statusMessage = "Flashing cancelled.", errorMessage = null)
        }
    }

    // ---- Mi Assistant ----

    fun selectRecoveryRom(uri: Uri, displayName: String) {
        _assistantState.update {
            it.copy(
                selectedRomUri = uri.toString(),
                selectedRomName = displayName,
                isInspecting = true,
                romValid = false,
                romPackageInfo = "",
                statusMessage = "Validating Recovery ROM package...",
                errorMessage = null,
                isComplete = false
            )
        }
        viewModelScope.launch {
            val resolver = getApplication<Application>().contentResolver
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    resolver.openInputStream(uri)?.use { stream ->
                        RecoveryRomInspector.inspect(stream)
                    } ?: error("Unable to open selected ZIP")
                }
            }
            result.fold(
                onSuccess = { info ->
                    if (info.isValidZip) {
                        _assistantState.update {
                            it.copy(
                                isInspecting = false,
                                romValid = true,
                                romPackageInfo = info.summary,
                                statusMessage = "${info.summary}. Ready for Mi-Assistant sideload."
                            )
                        }
                    } else {
                        _assistantState.update {
                            it.copy(
                                isInspecting = false,
                                romValid = false,
                                errorMessage = info.summary
                            )
                        }
                    }
                },
                onFailure = { err ->
                    _assistantState.update {
                        it.copy(
                            isInspecting = false,
                            romValid = false,
                            errorMessage = "Invalid ZIP file: ${err.message ?: "cannot inspect archive"}"
                        )
                    }
                }
            )
        }
    }

    fun startAssistantSideload() {
        val state = _assistantState.value
        if (state.selectedRomUri.isBlank()) {
            _snackbarMessage.value = "Select an official Xiaomi Recovery ROM (.zip) first"
            return
        }
        if (!state.romValid) {
            _assistantState.update {
                it.copy(errorMessage = state.errorMessage ?: "Selected file is not a valid Recovery ROM (.zip).")
            }
            return
        }
        if (deviceState.value.mode != ConnectionMode.MI_ASSISTANT) {
            _assistantState.update {
                it.copy(errorMessage = "Connect phone in Mi-Assistant mode (Volume Up + Power -> Connect with MiAssistant).")
            }
            return
        }

        val uri = Uri.parse(state.selectedRomUri)
        sideloadJob?.cancel()
        sideloadJob = viewModelScope.launch {
            _assistantState.update {
                it.copy(isRunning = true, errorMessage = null, progress = 0f, statusMessage = "Starting ADB Sideload stream over USB OTG...")
            }

            val resolver = getApplication<Application>().contentResolver
            val totalSize = withContext(Dispatchers.IO) {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (c.moveToFirst() && idx >= 0) c.getLong(idx) else -1L
                } ?: resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }

            if (totalSize <= 0L) {
                _assistantState.update {
                    it.copy(isRunning = false, errorMessage = "Unable to determine ROM file size for sideloading.")
                }
                return@launch
            }

            val result = usbManager.sideloadZipStream(
                totalBytes = totalSize,
                streamProvider = { resolver.openInputStream(uri) ?: error("Cannot open ROM stream") },
                onProgress = { progress ->
                    _assistantState.update {
                        it.copy(
                            progress = progress,
                            statusMessage = "Sideloading ROM package (${(progress * 100).toInt()}%)..."
                        )
                    }
                },
                isCancelled = { !isActive }
            )

            result.fold(
                onSuccess = {
                    _assistantState.update {
                        it.copy(
                            isRunning = false,
                            isComplete = true,
                            progress = 1f,
                            statusMessage = "Recovery ROM sideloaded successfully."
                        )
                    }
                },
                onFailure = { err ->
                    _assistantState.update {
                        it.copy(
                            isRunning = false,
                            errorMessage = err.message ?: "Mi-Assistant sideload failed"
                        )
                    }
                }
            )
        }
    }

    fun cancelAssistantSideload() {
        sideloadJob?.cancel()
        sideloadJob = null
        _assistantState.update {
            it.copy(isRunning = false, statusMessage = "Sideload cancelled.", errorMessage = null)
        }
    }

    // ---- Mi Community Apply ----

    fun updateCommunityCookie(token: String) {
        val normalized = XiaomiCookieParser.extractServiceTokenFromCookies(token) ?: token
        _communityState.update { it.copy(cookieToken = normalized, errorMessage = null) }
        val state = _communityState.value
        viewModelScope.launch {
            settingsRepo.saveCommunityConfig(normalized, state.autoSubmitAtMidnightCst, state.offsetMillis)
        }
    }

    fun setCommunityAutoSubmit(enabled: Boolean) {
        _communityState.update { it.copy(autoSubmitAtMidnightCst = enabled) }
        if (!enabled) cancelArmedAutoSubmit()
        val state = _communityState.value
        viewModelScope.launch {
            settingsRepo.saveCommunityConfig(state.cookieToken, enabled, state.offsetMillis)
        }
    }

    fun setCommunityOffset(offsetMs: Int) {
        _communityState.update { it.copy(offsetMillis = offsetMs) }
        val state = _communityState.value
        viewModelScope.launch {
            settingsRepo.saveCommunityConfig(state.cookieToken, state.autoSubmitAtMidnightCst, offsetMs)
        }
    }

    fun submitCommunityRequest() {
        val token = _communityState.value.cookieToken.trim()
        if (token.isBlank()) {
            _snackbarMessage.value = "Paste your Mi Community token first"
            return
        }
        viewModelScope.launch {
            _communityState.update {
                it.copy(
                    isSubmitting = true,
                    errorMessage = null,
                    lastResultTitle = "Contacting Xiaomi Community...",
                    lastResultDetail = "Checking bootloader switch status & applying at sgp-api.buy.mi.com..."
                )
            }
            val resp = communityClient.checkAndApply(
                rawToken = token,
                deviceId = currentDeviceId.ifBlank { XiaomiCookieParser.generateDeviceId() }
            )
            _communityState.update {
                it.copy(
                    isSubmitting = false,
                    isApproved = resp.approved,
                    lastResultTitle = resp.title,
                    lastResultDetail = resp.detail
                )
            }
        }
    }

    fun toggleArmedAutoSubmit() {
        if (_communityState.value.isArmed) {
            cancelArmedAutoSubmit()
            return
        }
        val token = _communityState.value.cookieToken.trim()
        if (token.isBlank()) {
            _snackbarMessage.value = "Paste your Mi Community token first"
            return
        }
        communityArmJob?.cancel()
        communityArmJob = viewModelScope.launch {
            _communityState.update {
                it.copy(
                    isArmed = true,
                    lastResultTitle = "Auto-Submit Armed for 00:00 CST",
                    lastResultDetail = "Waiting for Beijing midnight (${it.offsetMillis} ms offset)..."
                )
            }
            val targetWaitMs = FormatUtils.millisUntilBeijingMidnight(_communityState.value.offsetMillis)
            val deadline = System.currentTimeMillis() + targetWaitMs
            while (isActive) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                _communityState.update {
                    it.copy(armedCountdown = FormatUtils.formatDuration(remaining))
                }
                delay(minOf(250L, remaining))
            }
            if (isActive) {
                _communityState.update {
                    it.copy(isArmed = false, armedCountdown = "", isSubmitting = true)
                }
                val resp = communityClient.checkAndApply(
                    rawToken = token,
                    deviceId = currentDeviceId.ifBlank { XiaomiCookieParser.generateDeviceId() }
                )
                _communityState.update {
                    it.copy(
                        isSubmitting = false,
                        isApproved = resp.approved,
                        lastResultTitle = resp.title,
                        lastResultDetail = resp.detail
                    )
                }
            }
        }
    }

    fun cancelArmedAutoSubmit() {
        communityArmJob?.cancel()
        communityArmJob = null
        _communityState.update {
            it.copy(
                isArmed = false,
                armedCountdown = "",
                lastResultTitle = "Auto-Submit Disarmed",
                lastResultDetail = "Quota resets daily at 00:00 Beijing Time (UTC+8)"
            )
        }
    }

    // ---- Remote Firmware Extractor (fcetool) ----

    fun updateExtractorUrl(url: String) {
        _extractorState.update { it.copy(romUrl = url, errorMessage = null) }
    }

    fun updateExtractorSearch(query: String) {
        _extractorState.update { it.copy(searchQuery = query) }
    }

    fun selectRemoteEntry(fileName: String) {
        _extractorState.update { state ->
            state.copy(
                entries = state.entries.map { entry ->
                    entry.copy(isSelected = entry.fileName == fileName && !entry.isSelected)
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
                            statusMessage = "Found ${list.size} files inside remote archive. Select a file to extract."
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
                            statusMessage = "Extracted ${selected.fileName} (${FormatUtils.formatBytes(bytes)}) successfully!"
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
