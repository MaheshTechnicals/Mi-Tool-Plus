package com.maheshtechnicals.mitoolplus.viewmodel

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.CookieManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.core.RecoveryRomInspector
import com.maheshtechnicals.mitoolplus.core.RemoteZipExtractor
import com.maheshtechnicals.mitoolplus.core.TgzInspectionResult
import com.maheshtechnicals.mitoolplus.core.TgzRomParser
import com.maheshtechnicals.mitoolplus.core.XiaomiCommunityClient
import com.maheshtechnicals.mitoolplus.core.XiaomiCookieParser
import com.maheshtechnicals.mitoolplus.core.timing.BurstEngine
import com.maheshtechnicals.mitoolplus.core.timing.LatencyProbe
import com.maheshtechnicals.mitoolplus.core.timing.NtpClock
import com.maheshtechnicals.mitoolplus.core.timing.TriggerPlanner
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.ApplyHistoryRun
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogEntry
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogLevel
import com.maheshtechnicals.mitoolplus.data.model.ApplyOutcome
import com.maheshtechnicals.mitoolplus.data.model.ApplyRunState
import com.maheshtechnicals.mitoolplus.data.model.AssistantTaskState
import com.maheshtechnicals.mitoolplus.data.model.CommunityApplyState
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.data.model.DataCenterRegion
import com.maheshtechnicals.mitoolplus.data.model.ExtractorState
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.data.model.FlashTaskState
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.data.model.MiApplySettings
import com.maheshtechnicals.mitoolplus.data.model.NtpServerOption
import com.maheshtechnicals.mitoolplus.data.model.TimingProfile
import com.maheshtechnicals.mitoolplus.data.model.UnlockStepState
import com.maheshtechnicals.mitoolplus.data.repository.ApplyHistoryRepository
import com.maheshtechnicals.mitoolplus.data.repository.SettingsRepository
import com.maheshtechnicals.mitoolplus.ui.theme.AppThemeMode
import com.maheshtechnicals.mitoolplus.usb.UsbDeviceManager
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
import java.util.concurrent.atomic.AtomicLong

class MiToolViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepo = SettingsRepository(application.applicationContext)
    private val historyRepo = ApplyHistoryRepository(application.applicationContext)
    private val usbManager = UsbDeviceManager(application.applicationContext)
    private val remoteZipExtractor = RemoteZipExtractor()
    private val communityClient = XiaomiCommunityClient()
    private val ntpClock = NtpClock()
    private val latencyProbe = LatencyProbe(application.applicationContext, communityClient)
    private val burstEngine = BurstEngine(ntpClock, communityClient)
    private val logIdSeq = AtomicLong(1L)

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
    private var revealTokenJob: Job? = null

    private var currentDeviceId: String = ""

    init {
        usbManager.register()
        viewModelScope.launch {
            historyRepo.load()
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
            val plan = TriggerPlanner.plan(
                nowBeijingMs = ntpClock.beijingNowMs(),
                profile = saved.applySettings.timingProfile,
                avgLatencyMs = latencyProbe.latency.value?.avgLatencyMs ?: 0L,
                customTimingsMs = saved.applySettings.customTimingsMs
            )
            _communityState.update {
                it.copy(
                    cookieToken = saved.communityToken,
                    autoSubmitAtMidnightCst = saved.communityAutoSubmit,
                    offsetMillis = saved.communityOffsetMillis,
                    applySettings = saved.applySettings,
                    triggerPlan = plan,
                    historyRuns = historyRepo.runs.value,
                    lastResultTitle = if (saved.communityToken.isNotBlank()) "Xiaomi Token Linked" else it.lastResultTitle,
                    lastResultDetail = if (saved.communityToken.isNotBlank()) {
                        "Community unlock token ready (${XiaomiCookieParser.maskTokenPreview(saved.communityToken)})."
                    } else {
                        it.lastResultDetail
                    }
                )
            }
            if (saved.communityToken.isNotBlank()) {
                appendApplyLog(ApplyLogLevel.INFO, "Session restored (${XiaomiCookieParser.maskTokenPreview(saved.communityToken)}).")
            }
            launch {
                historyRepo.runs.collect { runs ->
                    _communityState.update { it.copy(historyRuns = runs) }
                }
            }
            launch {
                latencyProbe.byTransport.collect { map ->
                    _communityState.update { it.copy(latencyByTransport = map) }
                }
            }
        }
    }

    override fun onCleared() {
        flashJob?.cancel()
        sideloadJob?.cancel()
        communityArmJob?.cancel()
        revealTokenJob?.cancel()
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
                accountState = AccountApplyState.NotChecked,
                errorMessage = null,
                lastResultTitle = "Xiaomi Account Connected",
                lastResultDetail = "Unlock token auto-captured (${XiaomiCookieParser.maskTokenPreview(cleanToken)}). Ready to check status or arm burst."
            )
        }
        appendApplyLog(ApplyLogLevel.SUCCESS, "WebView sign-in succeeded ($resolvedName); token captured.")
        viewModelScope.launch {
            settingsRepo.saveAccountSession(
                userId = resolvedName,
                region = region,
                method = "Xiaomi WebView",
                communityToken = cleanToken
            )
            checkCommunityStatus()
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
                revealedToken = null,
                accountState = AccountApplyState.NotChecked,
                runState = ApplyRunState.Idle,
                isApproved = false,
                isArmed = false,
                armedCountdown = "",
                lastResultTitle = "No request submitted yet",
                lastResultDetail = "Quota resets daily at 00:00 Beijing Time (UTC+8)"
            )
        }
        appendApplyLog(ApplyLogLevel.INFO, "Signed out and cleared saved Xiaomi cookies.")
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

    // ---- Mi Community Apply (UnlockPilot-grade) ----

    fun currentBeijingMs(): Long = ntpClock.beijingNowMs()

    fun appendApplyLog(level: ApplyLogLevel, message: String) {
        val nowMs = ntpClock.beijingNowMs()
        val entry = ApplyLogEntry(
            id = logIdSeq.getAndIncrement(),
            timestampMs = nowMs,
            beijingFormatted = FormatUtils.formatBeijingClockMs(nowMs),
            level = level,
            message = message
        )
        _communityState.update { state ->
            state.copy(logs = (state.logs + entry).takeLast(600))
        }
    }

    fun clearApplyLogs() {
        _communityState.update { it.copy(logs = emptyList()) }
    }

    fun copyRedactedApplyLogs(): String {
        val token = _communityState.value.cookieToken.trim()
        return _communityState.value.logs.joinToString("\n") { entry ->
            val cleanMsg = if (token.isNotBlank()) entry.message.replace(token, "[REDACTED_TOKEN]") else entry.message
            "[${entry.beijingFormatted}] [${entry.level.name}] $cleanMsg"
        }
    }

    fun updateCommunityCookie(token: String) {
        val normalized = XiaomiCookieParser.extractServiceTokenFromCookies(token) ?: token
        _communityState.update {
            it.copy(
                cookieToken = normalized,
                accountState = AccountApplyState.NotChecked,
                errorMessage = null
            )
        }
        val state = _communityState.value
        viewModelScope.launch {
            settingsRepo.saveCommunityConfig(normalized, state.autoSubmitAtMidnightCst, state.offsetMillis)
            if (normalized.isNotBlank()) {
                appendApplyLog(ApplyLogLevel.INFO, "Community token updated (${XiaomiCookieParser.maskTokenPreview(normalized)}).")
            }
        }
    }

    fun revealTokenTemporarily() {
        val token = _communityState.value.cookieToken.trim()
        if (token.isBlank()) return
        revealTokenJob?.cancel()
        revealTokenJob = viewModelScope.launch {
            _communityState.update { it.copy(revealedToken = token) }
            delay(5_000L)
            _communityState.update { it.copy(revealedToken = null) }
        }
    }

    fun hideRevealedToken() {
        revealTokenJob?.cancel()
        _communityState.update { it.copy(revealedToken = null) }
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

    fun updateApplySettings(transform: (MiApplySettings) -> MiApplySettings) {
        val updated = transform(_communityState.value.applySettings)
        _communityState.update { it.copy(applySettings = updated) }
        recomputeTriggerPlan()
        viewModelScope.launch { settingsRepo.saveApplySettings(updated) }
    }

    fun setTimingProfile(profile: TimingProfile) = updateApplySettings { it.copy(timingProfile = profile) }

    fun setCustomTimings(timingsMs: List<Int>) {
        val validated = TriggerPlanner.validateCustomTimings(timingsMs)
        updateApplySettings { it.copy(customTimingsMs = validated.ifEmpty { listOf(59_400, 59_600) }) }
    }

    fun setNtpServer(server: NtpServerOption) = updateApplySettings { it.copy(ntpServer = server) }

    fun setBurstCount(count: Int) = updateApplySettings {
        it.copy(burstCount = count.coerceIn(BurstEngine.MIN_BURST_COUNT, BurstEngine.MAX_BURST_COUNT))
    }

    fun setBurstIntervalMs(intervalMs: Int) = updateApplySettings {
        it.copy(burstIntervalMs = intervalMs.coerceIn(BurstEngine.MIN_BURST_INTERVAL_MS, BurstEngine.MAX_BURST_INTERVAL_MS))
    }

    fun setUse12HourClock(use12h: Boolean) = updateApplySettings { it.copy(use12HourClock = use12h) }

    fun setShowMilliseconds(showMs: Boolean) = updateApplySettings { it.copy(showMilliseconds = showMs) }

    fun setKeepScreenOn(keepOn: Boolean) = updateApplySettings { it.copy(keepScreenOn = keepOn) }

    fun startUnlockWait(hours: Int) {
        val endMs = System.currentTimeMillis() + hours * 3_600_000L
        updateApplySettings { it.copy(unlockWaitEndMs = endMs, unlockWaitHours = hours) }
        appendApplyLog(ApplyLogLevel.INFO, "Started ${hours}h bootloader unlock wait countdown.")
    }

    fun clearUnlockWait() {
        updateApplySettings { it.copy(unlockWaitEndMs = 0L, unlockWaitHours = 0) }
    }

    private fun recomputeTriggerPlan() {
        val st = _communityState.value
        val plan = TriggerPlanner.plan(
            nowBeijingMs = ntpClock.beijingNowMs(),
            profile = st.applySettings.timingProfile,
            avgLatencyMs = st.latency?.avgLatencyMs ?: 0L,
            customTimingsMs = st.applySettings.customTimingsMs
        )
        _communityState.update { it.copy(triggerPlan = plan) }
    }

    fun syncNtpClock() {
        if (_communityState.value.isSyncingNtp) return
        viewModelScope.launch {
            val server = _communityState.value.applySettings.ntpServer
            _communityState.update { it.copy(isSyncingNtp = true) }
            appendApplyLog(ApplyLogLevel.INFO, "Syncing Beijing clock with ${server.host}...")
            val res = ntpClock.sync(primary = server)
            res.fold(
                onSuccess = { sync ->
                    _communityState.update {
                        it.copy(
                            isSyncingNtp = false,
                            ntpSync = sync,
                            ntpFailedNeedsConfirm = false
                        )
                    }
                    recomputeTriggerPlan()
                    appendApplyLog(
                        ApplyLogLevel.SUCCESS,
                        "NTP synced via ${sync.serverUsed}: offset ${sync.offsetMs} ms (RTT ${sync.rttMs} ms)."
                    )
                },
                onFailure = {
                    _communityState.update {
                        it.copy(
                            isSyncingNtp = false,
                            ntpFailedNeedsConfirm = true
                        )
                    }
                    appendApplyLog(ApplyLogLevel.ERROR, "All NTP servers failed. Confirm device clock fallback or check network.")
                }
            )
        }
    }

    fun confirmDeviceClockFallback() {
        val fallback = ntpClock.useDeviceClockFallback()
        _communityState.update {
            it.copy(ntpSync = fallback, ntpFailedNeedsConfirm = false)
        }
        recomputeTriggerPlan()
        appendApplyLog(ApplyLogLevel.WARNING, "Using device clock fallback (0 ms offset). Ensure system time is accurate.")
    }

    fun measureApiLatency() {
        if (_communityState.value.isMeasuringLatency) return
        viewModelScope.launch {
            val token = _communityState.value.cookieToken.trim()
            val devId = currentDeviceId.ifBlank { XiaomiCookieParser.generateDeviceId() }
            _communityState.update { it.copy(isMeasuringLatency = true) }
            appendApplyLog(ApplyLogLevel.INFO, "Probing TCP + HTTPS latency to ${XiaomiCommunityClient.API_HOST} (5 samples)...")
            val res = latencyProbe.measure(token, devId)
            res.fold(
                onSuccess = { lat ->
                    _communityState.update { it.copy(isMeasuringLatency = false, latency = lat) }
                    recomputeTriggerPlan()
                    appendApplyLog(
                        ApplyLogLevel.SUCCESS,
                        "Latency: HTTP ${lat.httpLatencyMs} ms | TCP ${lat.tcpLatencyMs} ms | Avg ${lat.avgLatencyMs} ms (${lat.quality.name})."
                    )
                },
                onFailure = { err ->
                    _communityState.update { it.copy(isMeasuringLatency = false) }
                    appendApplyLog(ApplyLogLevel.ERROR, "Latency probe failed: ${err.message}")
                }
            )
        }
    }

    fun checkCommunityStatus() {
        val token = _communityState.value.cookieToken.trim()
        if (token.isBlank()) {
            _snackbarMessage.value = "Sign in via Xiaomi WebView or paste token first"
            return
        }
        viewModelScope.launch {
            val devId = currentDeviceId.ifBlank { XiaomiCookieParser.generateDeviceId() }
            _communityState.update { it.copy(accountState = AccountApplyState.Checking, isSubmitting = true) }
            appendApplyLog(ApplyLogLevel.INFO, "Checking Xiaomi account bootloader unlock eligibility...")
            val (accState, raw) = communityClient.checkStatusTyped(token, devId)
            val (title, detail, approved) = when (accState) {
                AccountApplyState.ReadyToApply -> Triple("Ready to Apply", "Account eligible to apply (${raw.elapsedMs} ms).", false)
                is AccountApplyState.Approved -> Triple("Bootloader Unlock Approved", "Permission active until ${accState.until}.", true)
                is AccountApplyState.Blocked -> Triple("Account Blocked / Cooldown", "Blocked until ${accState.until}.", false)
                AccountApplyState.AccountTooNew -> Triple("Account Too New (<30 Days)", "Xiaomi Community requires your account to be active for at least 30 days.", false)
                AccountApplyState.TokenExpired -> Triple("Cookie Expired or Invalid", "Xiaomi returned code 100004. Sign in via WebView again.", false)
                is AccountApplyState.Unknown -> Triple("Status Notice", accState.note, false)
                else -> Triple("Not Checked", "", false)
            }
            _communityState.update {
                it.copy(
                    isSubmitting = false,
                    accountState = accState,
                    isApproved = approved,
                    lastResultTitle = title,
                    lastResultDetail = detail
                )
            }
            val level = when (accState) {
                AccountApplyState.ReadyToApply, is AccountApplyState.Approved -> ApplyLogLevel.SUCCESS
                AccountApplyState.TokenExpired -> ApplyLogLevel.ERROR
                else -> ApplyLogLevel.WARNING
            }
            appendApplyLog(level, "$title: $detail")
        }
    }

    fun submitCommunityRequest() {
        val token = _communityState.value.cookieToken.trim()
        if (token.isBlank()) {
            _snackbarMessage.value = "Paste your Mi Community token first"
            return
        }
        viewModelScope.launch {
            val devId = currentDeviceId.ifBlank { XiaomiCookieParser.generateDeviceId() }
            _communityState.update {
                it.copy(
                    isSubmitting = true,
                    errorMessage = null,
                    lastResultTitle = "Contacting Xiaomi Community...",
                    lastResultDetail = "Checking status & submitting unlock application..."
                )
            }
            appendApplyLog(ApplyLogLevel.INFO, "Submitting immediate status & apply check...")
            val resp = communityClient.checkAndApply(rawToken = token, deviceId = devId)
            _communityState.update {
                it.copy(
                    isSubmitting = false,
                    isApproved = resp.approved,
                    accountState = when {
                        resp.approved -> AccountApplyState.Approved("Active")
                        resp.tokenExpired -> AccountApplyState.TokenExpired
                        else -> it.accountState
                    },
                    lastResultTitle = resp.title,
                    lastResultDetail = resp.detail
                )
            }
            appendApplyLog(
                if (resp.approved) ApplyLogLevel.SUCCESS else if (resp.tokenExpired) ApplyLogLevel.ERROR else ApplyLogLevel.WARNING,
                "${resp.title} — ${resp.detail}"
            )
        }
    }

    fun armApplyBurst(forceTomorrow: Boolean = false) {
        launchBurstSchedule(dryRun = false, forceTomorrow = forceTomorrow)
    }

    fun startPracticeRun() {
        launchBurstSchedule(dryRun = true, forceTomorrow = false)
    }

    private fun launchBurstSchedule(dryRun: Boolean, forceTomorrow: Boolean) {
        val token = _communityState.value.cookieToken.trim()
        if (token.isBlank()) {
            _snackbarMessage.value = "Sign in via Xiaomi WebView or paste token first"
            return
        }
        communityArmJob?.cancel()
        communityArmJob = viewModelScope.launch {
            val st = _communityState.value
            val settings = st.applySettings
            val devId = currentDeviceId.ifBlank { XiaomiCookieParser.generateDeviceId() }

            // Sync NTP clock if not yet synced
            if (!ntpClock.isSynced() && st.ntpSync?.usedDeviceClockFallback != true) {
                appendApplyLog(ApplyLogLevel.INFO, "Auto-syncing NTP clock before arming...")
                val syncRes = ntpClock.sync(primary = settings.ntpServer)
                syncRes.onSuccess { sync ->
                    _communityState.update { it.copy(ntpSync = sync, ntpFailedNeedsConfirm = false) }
                    appendApplyLog(ApplyLogLevel.SUCCESS, "NTP synced (${sync.serverUsed}): offset ${sync.offsetMs} ms.")
                }.onFailure {
                    _communityState.update { it.copy(ntpFailedNeedsConfirm = true) }
                    appendApplyLog(ApplyLogLevel.WARNING, "NTP sync unreachable; using device clock fallback for arming.")
                }
            }

            if (!dryRun && st.latency == null) {
                appendApplyLog(ApplyLogLevel.INFO, "Measuring API latency before computing trigger...")
                latencyProbe.measure(token, devId).onSuccess { lat ->
                    _communityState.update { it.copy(latency = lat) }
                    appendApplyLog(ApplyLogLevel.SUCCESS, "Measured avg latency: ${lat.avgLatencyMs} ms (${lat.quality.name}).")
                }
            }

            val nowBeijing = ntpClock.beijingNowMs()
            val plan = if (dryRun) {
                val trigger = nowBeijing + 120_000L
                com.maheshtechnicals.mitoolplus.data.model.TriggerPlan(
                    profile = TimingProfile.CUSTOM,
                    midnightBeijingMs = trigger,
                    triggerMomentsBeijingMs = listOf(trigger),
                    isTomorrow = false
                )
            } else {
                var basePlan = TriggerPlanner.plan(
                    nowBeijingMs = nowBeijing,
                    profile = settings.timingProfile,
                    avgLatencyMs = _communityState.value.latency?.avgLatencyMs ?: 0L,
                    customTimingsMs = settings.customTimingsMs
                )
                if (forceTomorrow && !basePlan.isTomorrow) {
                    basePlan = TriggerPlanner.plan(
                        nowBeijingMs = basePlan.midnightBeijingMs + 60_000L,
                        profile = settings.timingProfile,
                        avgLatencyMs = _communityState.value.latency?.avgLatencyMs ?: 0L,
                        customTimingsMs = settings.customTimingsMs
                    ).copy(isTomorrow = true)
                }
                basePlan
            }

            val burstCount = if (dryRun) 3 else settings.burstCount
            val primaryTrigger = plan.primaryTriggerBeijingMs
            val primaryDisplay = FormatUtils.formatBeijingDisplay(
                beijingEpochMs = primaryTrigger,
                use12Hour = settings.use12HourClock,
                showMillis = settings.showMilliseconds
            )

            _communityState.update {
                it.copy(
                    isArmed = true,
                    triggerPlan = if (dryRun) it.triggerPlan else plan,
                    runState = ApplyRunState.Armed(
                        triggerAtBeijingMs = primaryTrigger,
                        triggerMomentsBeijingMs = plan.triggerMomentsBeijingMs,
                        isTomorrow = plan.isTomorrow,
                        isDryRun = dryRun
                    ),
                    lastResultTitle = if (dryRun) "Practice Run Armed (2 min)" else "Burst Armed (${settings.timingProfile.displayName})",
                    lastResultDetail = "First shot at $primaryDisplay UTC+8 ($burstCount shots @ ${settings.burstIntervalMs} ms)."
                )
            }
            appendApplyLog(
                ApplyLogLevel.INFO,
                if (dryRun) "Practice run armed for $primaryDisplay UTC+8 (3 read-only shots, zero quota used)."
                else "Armed ${settings.timingProfile.displayName} profile for $primaryDisplay UTC+8 (${plan.triggerMomentsBeijingMs.size} triggers × $burstCount shots)."
            )

            // Wait until T-10s to pre-warm TLS connection, then wait until T-2s to launch burst engine
            var preWarmed = false
            while (isActive) {
                val remainingMs = primaryTrigger - ntpClock.beijingNowMs()
                if (remainingMs <= 2_000L) break
                if (!preWarmed && remainingMs <= 10_000L) {
                    preWarmed = true
                    appendApplyLog(ApplyLogLevel.INFO, "Pre-warming TLS connection to ${XiaomiCommunityClient.API_HOST}...")
                    launch { communityClient.preWarmConnection(token, devId) }
                }
                _communityState.update { it.copy(armedCountdown = FormatUtils.formatCountdown(remainingMs, settings.showMilliseconds)) }
                delay(minOf(250L, remainingMs - 2_000L).coerceAtLeast(50L))
            }
            if (!isActive) return@launch

            val totalShots = plan.triggerMomentsBeijingMs.size * burstCount
            val startedAtMs = System.currentTimeMillis()
            _communityState.update {
                it.copy(
                    isArmed = false,
                    armedCountdown = "",
                    runState = ApplyRunState.Running(0, totalShots)
                )
            }
            appendApplyLog(ApplyLogLevel.INFO, "Entering final precision window — firing $totalShots requests...")

            val summary = burstEngine.executeBurst(
                token = token,
                deviceId = devId,
                triggerMomentsBeijingMs = plan.triggerMomentsBeijingMs,
                burstCount = burstCount,
                burstIntervalMs = settings.burstIntervalMs,
                onProgress = { sent, total ->
                    _communityState.update { it.copy(runState = ApplyRunState.Running(sent, total)) }
                },
                onLog = { level, msg -> appendApplyLog(level, msg) },
                dryRun = dryRun
            )

            val finished = ApplyRunState.Finished(
                outcome = summary.outcome,
                validUntil = summary.validUntil,
                retryAfter = summary.retryAfter,
                requestsSent = summary.requestsSent,
                avgDriftMs = summary.avgDriftMs,
                badResponseCount = summary.badResponseCount
            )
            _communityState.update {
                it.copy(
                    runState = finished,
                    isApproved = summary.outcome == ApplyOutcome.APPROVED || it.isApproved,
                    lastResultTitle = "Run Finished: ${summary.outcome.name}",
                    lastResultDetail = "${summary.requestsSent} requests sent • Avg drift: ${String.format(java.util.Locale.US, "%.1f", summary.avgDriftMs)} ms"
                )
            }
            historyRepo.recordRun(
                ApplyHistoryRun(
                    id = startedAtMs,
                    startedAtMs = startedAtMs,
                    profile = if (dryRun) "PRACTICE_DRY_RUN" else settings.timingProfile.name,
                    outcome = summary.outcome,
                    requestsSent = summary.requestsSent,
                    avgDriftMs = summary.avgDriftMs,
                    ntpOffsetMs = ntpClock.currentOffsetMs(),
                    burstCount = burstCount,
                    burstIntervalMs = settings.burstIntervalMs,
                    logs = _communityState.value.logs.takeLast(120)
                )
            )
        }
    }

    fun toggleArmedAutoSubmit() {
        if (_communityState.value.isArmed || _communityState.value.runState is ApplyRunState.Running) {
            cancelArmedAutoSubmit()
        } else {
            armApplyBurst(forceTomorrow = false)
        }
    }

    fun cancelArmedAutoSubmit() {
        val wasActive = _communityState.value.isArmed ||
            _communityState.value.runState is ApplyRunState.Armed ||
            _communityState.value.runState is ApplyRunState.Running
        communityArmJob?.cancel()
        communityArmJob = null
        val settings = _communityState.value.applySettings
        _communityState.update {
            it.copy(
                isArmed = false,
                armedCountdown = "",
                runState = ApplyRunState.Idle,
                lastResultTitle = "Schedule Cancelled",
                lastResultDetail = "Quota resets daily at 00:00 Beijing Time (UTC+8)"
            )
        }
        if (wasActive) {
            appendApplyLog(ApplyLogLevel.WARNING, "Armed burst schedule cancelled.")
            viewModelScope.launch {
                val now = System.currentTimeMillis()
                historyRepo.recordRun(
                    ApplyHistoryRun(
                        id = now,
                        startedAtMs = now,
                        profile = settings.timingProfile.name,
                        outcome = ApplyOutcome.CANCELLED,
                        requestsSent = 0,
                        avgDriftMs = 0.0,
                        ntpOffsetMs = ntpClock.currentOffsetMs(),
                        burstCount = settings.burstCount,
                        burstIntervalMs = settings.burstIntervalMs,
                        logs = _communityState.value.logs.takeLast(60)
                    )
                )
            }
        }
    }

    fun dismissApplyResult() {
        if (_communityState.value.runState is ApplyRunState.Finished) {
            _communityState.update { it.copy(runState = ApplyRunState.Idle) }
        }
    }

    fun deleteHistoryRun(runId: Long) {
        viewModelScope.launch { historyRepo.deleteRun(runId) }
    }

    fun restoreHistoryRun(run: ApplyHistoryRun) {
        viewModelScope.launch { historyRepo.restoreRun(run) }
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
