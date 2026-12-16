package com.maheshtechnicals.mitoolplus.viewmodel

import android.app.Application
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import android.webkit.CookieManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.core.AppLanguage
import com.maheshtechnicals.mitoolplus.core.AppLocaleManager
import com.maheshtechnicals.mitoolplus.core.MiAssistantClient
import com.maheshtechnicals.mitoolplus.core.MiFlashRomManager
import com.maheshtechnicals.mitoolplus.core.RecoveryRomInspector
import com.maheshtechnicals.mitoolplus.core.RemoteZipExtractor
import com.maheshtechnicals.mitoolplus.core.TgzRomParser
import com.maheshtechnicals.mitoolplus.core.UnifiedRomInspection
import com.maheshtechnicals.mitoolplus.core.XiaomiCommunityClient
import com.maheshtechnicals.mitoolplus.core.XiaomiCookieParser
import com.maheshtechnicals.mitoolplus.core.XiaomiUnlockClient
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
import com.maheshtechnicals.mitoolplus.data.model.EraseConfirm
import com.maheshtechnicals.mitoolplus.data.model.CommunityApplyState
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.data.model.DataCenterRegion
import com.maheshtechnicals.mitoolplus.data.model.ExtractorFilter
import com.maheshtechnicals.mitoolplus.data.model.ExtractorSourceTab
import com.maheshtechnicals.mitoolplus.data.model.ExtractorState
import com.maheshtechnicals.mitoolplus.data.model.FastbootAction
import com.maheshtechnicals.mitoolplus.data.model.FastbootFlashStep
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.data.model.FlashTaskState
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.data.model.MiApplySettings
import com.maheshtechnicals.mitoolplus.data.model.NtpServerOption
import com.maheshtechnicals.mitoolplus.data.model.RomPackageType
import com.maheshtechnicals.mitoolplus.data.model.SideloadProtocolMode
import com.maheshtechnicals.mitoolplus.data.model.TimingProfile
import com.maheshtechnicals.mitoolplus.data.model.UnlockStepState
import com.maheshtechnicals.mitoolplus.data.repository.ApplyHistoryRepository
import com.maheshtechnicals.mitoolplus.data.repository.SettingsRepository
import com.maheshtechnicals.mitoolplus.ui.theme.AppThemeMode
import com.maheshtechnicals.mitoolplus.universal.service.FlashForegroundService
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import com.maheshtechnicals.mitoolplus.usb.UsbDeviceManager
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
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
    private val unlockClient = XiaomiUnlockClient()
    private val assistantClient = MiAssistantClient()
    private val ntpClock = NtpClock()
    private val latencyProbe = LatencyProbe(application.applicationContext, communityClient)
    private val burstEngine = BurstEngine(ntpClock, communityClient)
    private val logIdSeq = AtomicLong(1L)

    val deviceState: StateFlow<ConnectedDevice> = usbManager.deviceState

    private val _themeMode = MutableStateFlow(AppThemeMode.DARK)
    val themeMode: StateFlow<AppThemeMode> = _themeMode.asStateFlow()

    private val _appLanguage = MutableStateFlow(AppLanguage.SYSTEM)
    val appLanguage: StateFlow<AppLanguage> = _appLanguage.asStateFlow()

    private val _account = MutableStateFlow(MiAccountSession())
    val account: StateFlow<MiAccountSession> = _account.asStateFlow()

    private val _unlockState = MutableStateFlow(UnlockStepState())
    val unlockState: StateFlow<UnlockStepState> = _unlockState.asStateFlow()

    private val _flashState = MutableStateFlow(FlashTaskState())
    val flashState: StateFlow<FlashTaskState> = _flashState.asStateFlow()

    private val _assistantState = MutableStateFlow(AssistantTaskState())
    val assistantState: StateFlow<AssistantTaskState> = _assistantState.asStateFlow()
    private var eraseDecision: CompletableDeferred<Boolean>? = null
    fun resolveAssistantErase(accept: Boolean) { eraseDecision?.complete(accept) }

    private val _communityState = MutableStateFlow(CommunityApplyState())
    val communityState: StateFlow<CommunityApplyState> = _communityState.asStateFlow()

    private val _extractorState = MutableStateFlow(ExtractorState())
    val extractorState: StateFlow<ExtractorState> = _extractorState.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private var cachedRomInspection: UnifiedRomInspection? = null
    private var selectedRomIsTree: Boolean = false
    private var flashJob: Job? = null
    @Volatile
    private var flashPaused: Boolean = false
    private var sideloadJob: Job? = null
    private var communityArmJob: Job? = null
    private var revealTokenJob: Job? = null
    private var extractorJob: Job? = null

    private var currentDeviceId: String = ""

    init {
        usbManager.register()
        viewModelScope.launch {
            historyRepo.load()
            val saved = settingsRepo.settingsFlow.first()
            currentDeviceId = saved.deviceId.ifBlank { settingsRepo.ensureDeviceId() }
            _themeMode.value = saved.themeMode
            _appLanguage.value = saved.appLanguage
            AppLocaleManager.persist(application.applicationContext, saved.appLanguage)
            _account.value = saved.account.copy(deviceId = currentDeviceId)
            if (saved.account.isSignedIn) {
                val effRegion = saved.account.effectiveUnlockRegion
                _unlockState.update {
                    it.copy(
                        currentStep = 1,
                        statusMessage = if (saved.account.hasUnlockServiceSession) {
                            "Persistent session ready for ${saved.account.displayName} (${effRegion.displayName})."
                        } else if (saved.account.hasPassportSession) {
                            "WebView Passport session active for ${saved.account.displayName} (${effRegion.displayName})."
                        } else {
                            "Restored session for ${saved.account.displayName}. Tap Sign In via WebView to link Unlock API if needed."
                        }
                    )
                }
                if (saved.account.hasPassportSession && !saved.account.hasUnlockServiceSession) {
                    launch { ensureUnlockServiceSession(silent = true) }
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
            launch {
                FlashForegroundService.cancelRequests.collect {
                    if (_flashState.value.isRunning) cancelFastbootFlash()
                    if (_assistantState.value.isRunning) cancelAssistantSideload()
                }
            }
            launch {
                FlashForegroundService.timeoutRequests.collect {
                    if (_flashState.value.isRunning) {
                        cancelFastbootFlash()
                        _flashState.update {
                            it.copy(
                                isRunning = false,
                                errorMessage = "Foreground service time limit reached — transfer stopped safely."
                            )
                        }
                    }
                    if (_assistantState.value.isRunning) {
                        cancelAssistantSideload()
                        _assistantState.update {
                            it.copy(
                                isRunning = false,
                                errorMessage = "Foreground service time limit reached — sideload stopped safely."
                            )
                        }
                    }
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

    fun setAppLanguage(language: AppLanguage) {
        _appLanguage.value = language
        AppLocaleManager.persist(getApplication<Application>().applicationContext, language)
        viewModelScope.launch { settingsRepo.setAppLanguage(language) }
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

    private fun appendUnlockLog(message: String) {
        UniLogger.log("[MiUnlock] $message")
        val stamp = FormatUtils.formatBeijingClockMs(ntpClock.beijingNowMs())
        _unlockState.update { state ->
            val updated = (state.unlockLogs + "[$stamp] $message").takeLast(60)
            state.copy(unlockLogs = updated)
        }
    }

    fun completeWebViewLogin(auth: XiaomiCookieParser.ExtractedXiaomiAuth) {
        if (!auth.hasAnyAuth) return
        val resolvedName = auth.userId?.takeIf { it.isNotBlank() } ?: "Xiaomi Account"
        val resolvedPassportDeviceId = auth.deviceId?.takeIf { it.isNotBlank() } ?: currentDeviceId
        val region = _account.value.region
        // Keep an already-linked community token when this sign-in did not issue a new one
        // (same account only), so re-signing in never wipes a working Mi Apply token.
        val cleanCommunity = auth.communityToken.orEmpty().trim().ifBlank {
            if (_account.value.userId == resolvedName) _account.value.communityToken.trim() else ""
        }
        val cleanPass = auth.passToken.orEmpty().trim()
        val cleanUnlockSvc = auth.unlockServiceToken.orEmpty().trim()

        _account.value = MiAccountSession(
            isSignedIn = true,
            userId = resolvedName,
            displayName = resolvedName,
            region = region,
            detectedRegion = _account.value.detectedRegion,
            verificationMethod = "Xiaomi WebView SSO",
            communityToken = cleanCommunity,
            passToken = cleanPass,
            passportDeviceId = resolvedPassportDeviceId,
            unlockServiceToken = cleanUnlockSvc,
            unlockSsecurity = "",
            unlockCookiesJson = "",
            deviceId = currentDeviceId
        )

        _unlockState.update {
            it.copy(
                currentStep = 1,
                isCheckingAuth = cleanPass.isNotBlank(),
                waitHoursRemaining = null,
                errorMessage = null,
                isUnlockedSuccess = false,
                statusMessage = if (cleanPass.isNotBlank()) {
                    "WebView sign-in succeeded ($resolvedName). Auto-linking Unlock API & server region..."
                } else {
                    "Signed in ($resolvedName). Connect device in Fastboot mode."
                }
            )
        }
        appendUnlockLog("WebView SSO completed for $resolvedName (passToken=${cleanPass.isNotBlank()}, community=${cleanCommunity.isNotBlank()}).")

        if (cleanCommunity.isNotBlank()) {
            _communityState.update {
                it.copy(
                    cookieToken = cleanCommunity,
                    accountState = AccountApplyState.NotChecked,
                    errorMessage = null,
                    lastResultTitle = "Xiaomi Account Connected",
                    lastResultDetail = "Unlock token auto-captured (${XiaomiCookieParser.maskTokenPreview(cleanCommunity)}). Ready to check status or arm burst."
                )
            }
            appendApplyLog(ApplyLogLevel.SUCCESS, "WebView SSO succeeded ($resolvedName); community token captured.")
        } else {
            val note = "Signed in, but Xiaomi issued no Mi Apply community token for this account " +
                "(common for China-region accounts). Unlock & Flash work normally; for Mi Apply tap Paste and import new_bbs_serviceToken."
            _communityState.update {
                it.copy(lastResultTitle = "Mi Apply token not issued", lastResultDetail = note)
            }
            appendApplyLog(ApplyLogLevel.WARNING, note)
            _snackbarMessage.value = "Signed in. Mi Apply token wasn't issued for this account — use Paste in Mi Apply."
        }

        viewModelScope.launch {
            settingsRepo.saveAccountSession(
                userId = resolvedName,
                region = region,
                method = "Xiaomi WebView SSO",
                communityToken = cleanCommunity.takeIf { it.isNotBlank() },
                passToken = cleanPass.takeIf { it.isNotBlank() },
                passportDeviceId = resolvedPassportDeviceId,
                unlockServiceToken = cleanUnlockSvc.takeIf { it.isNotBlank() }
            )
            if (cleanPass.isNotBlank()) {
                val detected = unlockClient.detectAccountRegion(cleanPass, resolvedName, resolvedPassportDeviceId)
                if (detected != null) {
                    _account.update { it.copy(detectedRegion = detected) }
                    appendUnlockLog("Auto-detected account Data Center Zone: ${detected.displayName}.")
                }
                val svcResult = unlockClient.exchangeServiceSession(cleanPass, resolvedName, resolvedPassportDeviceId)
                svcResult.fold(
                    onSuccess = { svc ->
                        val cJson = svc.cookiesToJson()
                        _account.update {
                            it.copy(
                                unlockServiceToken = svc.serviceToken,
                                unlockSsecurity = svc.ssecurity,
                                unlockCookiesJson = cJson
                            )
                        }
                        settingsRepo.saveUnlockExchangeResult(
                            unlockServiceToken = svc.serviceToken,
                            unlockSsecurity = svc.ssecurity,
                            unlockCookiesJson = cJson,
                            detectedRegion = detected
                        )
                        val effRegion = _account.value.effectiveUnlockRegion
                        appendUnlockLog("Unlock API session active (${effRegion.host}) — no re-login or OTP needed.")
                        _unlockState.update {
                            it.copy(
                                isCheckingAuth = false,
                                statusMessage = "Xiaomi Unlock SSO ready (${effRegion.displayName}). Connect your phone in Fastboot mode."
                            )
                        }
                    },
                    onFailure = { err ->
                        appendUnlockLog("Unlock API handshake note: ${err.message}")
                        _unlockState.update {
                            it.copy(
                                isCheckingAuth = false,
                                statusMessage = "Signed in as $resolvedName. Unlock session will retry on demand."
                            )
                        }
                    }
                )
            } else {
                _unlockState.update { it.copy(isCheckingAuth = false) }
            }
            if (cleanCommunity.isNotBlank()) {
                checkCommunityStatus()
            }
        }
        _snackbarMessage.value = "Xiaomi Account signed in & linked end-to-end!"
    }

    fun refreshUnlockSession() {
        viewModelScope.launch {
            _unlockState.update { it.copy(isCheckingAuth = true, errorMessage = null) }
            val session = ensureUnlockServiceSession(forceRefresh = true, silent = false)
            _unlockState.update {
                it.copy(
                    isCheckingAuth = false,
                    statusMessage = if (session != null) {
                        "Persistent Unlock session verified (${_account.value.effectiveUnlockRegion.displayName})."
                    } else {
                        it.statusMessage
                    }
                )
            }
        }
    }

    private suspend fun ensureUnlockServiceSession(
        forceRefresh: Boolean = false,
        silent: Boolean = false
    ): XiaomiUnlockClient.UnlockServiceSession? {
        val acc = _account.value
        val devId = acc.passportDeviceId.ifBlank { currentDeviceId }

        if (!forceRefresh && acc.hasUnlockServiceSession) {
            val cached = XiaomiUnlockClient.UnlockServiceSession.fromJson(
                jsonStr = acc.unlockCookiesJson,
                ssecurity = acc.unlockSsecurity,
                userId = acc.userId,
                deviceId = devId,
                fallbackServiceToken = acc.unlockServiceToken
            )
            if (cached != null) return cached
        }

        if (!acc.hasPassportSession) {
            if (!silent) {
                _unlockState.update {
                    it.copy(
                        errorMessage = "Complete Step 1: Sign in once via Xiaomi WebView (Unlock Passport session required)."
                    )
                }
            }
            return null
        }

        appendUnlockLog("Refreshing Unlock API ticket silently using persistent WebView passToken...")
        val detected = acc.detectedRegion ?: unlockClient.detectAccountRegion(acc.passToken, acc.userId, devId)
        if (detected != null && acc.detectedRegion == null) {
            _account.update { it.copy(detectedRegion = detected) }
        }

        val result = unlockClient.exchangeServiceSession(acc.passToken, acc.userId, devId)
        return result.fold(
            onSuccess = { svc ->
                val cJson = svc.cookiesToJson()
                _account.update {
                    it.copy(
                        unlockServiceToken = svc.serviceToken,
                        unlockSsecurity = svc.ssecurity,
                        unlockCookiesJson = cJson,
                        detectedRegion = detected ?: it.detectedRegion
                    )
                }
                settingsRepo.saveUnlockExchangeResult(
                    unlockServiceToken = svc.serviceToken,
                    unlockSsecurity = svc.ssecurity,
                    unlockCookiesJson = cJson,
                    detectedRegion = detected
                )
                appendUnlockLog("Unlock API session refreshed silently (${_account.value.effectiveUnlockRegion.displayName}).")
                svc
            },
            onFailure = { err ->
                appendUnlockLog("Silent session refresh failed: ${err.message}")
                if (!silent) {
                    _unlockState.update {
                        it.copy(errorMessage = err.message ?: "Xiaomi Passport session expired. Tap Re-Sign In once.")
                    }
                }
                null
            }
        )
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
        appendUnlockLog("Selected Data Center Zone: ${region.displayName} (${_account.value.effectiveUnlockRegion.host}).")
        viewModelScope.launch { settingsRepo.updateRegion(region) }
    }

    fun fetchUnlockTokenAndVerify() {
        if (!_account.value.isSignedIn) {
            _unlockState.update {
                it.copy(errorMessage = "Complete Step 1: Sign in once via Xiaomi WebView first.")
            }
            return
        }
        if (UsbHub.isBusy.value) {
            _unlockState.update {
                it.copy(errorMessage = "Another USB operation is running (${UsbHub.busyReason.value ?: "busy"}).")
            }
            return
        }
        viewModelScope.launch {
            val lockResult = UsbHub.runExclusive("Mi Unlock pipeline") {
                _unlockState.update {
                    it.copy(
                        currentStep = 2,
                        isWorking = true,
                        activeStageLabel = "Checking Xiaomi Unlock session...",
                        waitHoursRemaining = null,
                        errorMessage = null,
                        isUnlockedSuccess = false,
                        statusMessage = "Validating persistent Xiaomi WebView Unlock session..."
                    )
                }
                appendUnlockLog("Starting end-to-end bootloader unlock pipeline...")

                var session = ensureUnlockServiceSession(forceRefresh = false, silent = false)
                if (session == null) {
                    _unlockState.update { it.copy(isWorking = false, activeStageLabel = "") }
                    return@runExclusive
                }

                // Step 2: Check Fastboot device & product codename
                var currentDevice = deviceState.value
                if (currentDevice.mode != ConnectionMode.FASTBOOT) {
                    _unlockState.update {
                        it.copy(activeStageLabel = "Scanning USB OTG for Fastboot device...")
                    }
                    currentDevice = usbManager.scanDevicesAndInspect()
                }
                if (currentDevice.mode != ConnectionMode.FASTBOOT) {
                    val msg = "Connect your Xiaomi phone in Fastboot mode via USB OTG cable first."
                    appendUnlockLog(msg)
                    _unlockState.update {
                        it.copy(isWorking = false, activeStageLabel = "", errorMessage = msg)
                    }
                    return@runExclusive
                }
                if (currentDevice.bootloaderUnlocked == true) {
                    val msg = "${currentDevice.codename.uppercase()} bootloader is already unlocked."
                    appendUnlockLog(msg)
                    _unlockState.update {
                        it.copy(
                            currentStep = 3,
                            isWorking = false,
                            activeStageLabel = "Already unlocked",
                            isUnlockedSuccess = true,
                            statusMessage = msg
                        )
                    }
                    return@runExclusive
                }

                val baseUrl = _account.value.effectiveUnlockRegion.unlockBaseUrl
                val product = currentDevice.codename.takeIf { it.isNotBlank() && it != "—" } ?: "xiaomi"
                appendUnlockLog("Target device: $product (Serial: ${currentDevice.serialNumber}) -> $baseUrl")

                // Step 3A: Request Nonce #1 & check device clear / wipe notice (with automatic 401 session refresh retry)
                _unlockState.update {
                    it.copy(
                        activeStageLabel = "Querying Xiaomi server & wipe policy...",
                        statusMessage = "Requesting nonce & unlock policy from ${_account.value.effectiveUnlockRegion.host}..."
                    )
                }
                var nonce1Res = unlockClient.fetchNonce(baseUrl, session)
                if (nonce1Res.exceptionOrNull() is XiaomiUnlockClient.UnauthorizedSessionException &&
                    _account.value.hasPassportSession
                ) {
                    session = ensureUnlockServiceSession(forceRefresh = true, silent = false) ?: session
                    nonce1Res = unlockClient.fetchNonce(baseUrl, session)
                }
                val nonce1 = nonce1Res.getOrElse { err ->
                    val msg = err.message ?: "Failed to fetch Xiaomi unlock nonce"
                    appendUnlockLog("Nonce #1 error: $msg")
                    _unlockState.update { it.copy(isWorking = false, activeStageLabel = "", errorMessage = msg) }
                    return@runExclusive
                }

                val clearRes = unlockClient.checkDeviceClear(baseUrl, session, product, nonce1)
                clearRes.fold(
                    onSuccess = { clr ->
                        appendUnlockLog("Clear notice: ${clr.notice} (cleanOrNot=${clr.cleanOrNot})")
                        _unlockState.update {
                            it.copy(deviceWillWipe = clr.cleanOrNot, serverNotice = clr.notice)
                        }
                    },
                    onFailure = { err ->
                        val msg = err.message ?: "Device clear policy check failed"
                        appendUnlockLog("Device clear error: $msg")
                        _unlockState.update { it.copy(isWorking = false, activeStageLabel = "", errorMessage = msg) }
                        return@runExclusive
                    }
                )

                // Step 3B: Read fresh per-boot hardware token via Fastboot (`oem get_token` / `getvar token`)
                _unlockState.update {
                    it.copy(
                        activeStageLabel = "Reading Fastboot hardware token...",
                        statusMessage = "Reading fresh hardware token via USB OTG..."
                    )
                }
                val tokenResult = usbManager.fetchUnlockToken()
                val deviceToken = tokenResult.getOrElse { err ->
                    val msg = err.message ?: "Could not read bootloader token from Fastboot device"
                    appendUnlockLog("Fastboot token error: $msg")
                    _unlockState.update { it.copy(isWorking = false, activeStageLabel = "", errorMessage = msg) }
                    return@runExclusive
                }
                appendUnlockLog("Read Fastboot deviceToken (${deviceToken.take(20)}..., ${deviceToken.length} chars).")

                // Step 3C: Fresh single-use Nonce #2 & /api/v3/ahaUnlock
                _unlockState.update {
                    it.copy(
                        activeStageLabel = "Requesting signed unlock certificate...",
                        statusMessage = "Submitting signed device token to Xiaomi Unlock Server..."
                    )
                }
                val nonce2 = unlockClient.fetchNonce(baseUrl, session).getOrElse { err ->
                    val msg = err.message ?: "Failed to fetch second unlock nonce"
                    appendUnlockLog("Nonce #2 error: $msg")
                    _unlockState.update { it.copy(isWorking = false, activeStageLabel = "", errorMessage = msg) }
                    return@runExclusive
                }

                val ahaRes = unlockClient.requestAhaUnlock(
                    baseUrl = baseUrl,
                    session = session,
                    product = product,
                    // Reference MiUnlockTool sends blank deviceInfo extras; sending USB descriptor strings
                    // or board ids that the server doesn't expect can trigger 10000 / 20039 rejections.
                    deviceName = "",
                    deviceToken = deviceToken,
                    boardVersion = "",
                    socId = "",
                    nonce = nonce2
                ).getOrElse { err ->
                    val msg = err.message ?: "Unlock server request failed"
                    appendUnlockLog("ahaUnlock error: $msg")
                    _unlockState.update { it.copy(isWorking = false, activeStageLabel = "", errorMessage = msg) }
                    return@runExclusive
                }

                if (!ahaRes.success) {
                    appendUnlockLog("Server returned code ${ahaRes.code}: ${ahaRes.description}")
                    _unlockState.update {
                        it.copy(
                            isWorking = false,
                            activeStageLabel = if (ahaRes.waitHours != null) "Waiting period active" else "",
                            waitHoursRemaining = ahaRes.waitHours,
                            errorMessage = ahaRes.description
                        )
                    }
                    return@runExclusive
                }

                appendUnlockLog("Received signed encryptData (${ahaRes.encryptDataHex.length / 2} bytes). Staging via Fastboot...")

                // Step 3D: Stage signed encryptData & run `fastboot oem unlock` over USB OTG
                _unlockState.update {
                    it.copy(
                        activeStageLabel = "Staging certificate & running oem unlock...",
                        statusMessage = "Staging signed certificate and unlocking bootloader..."
                    )
                }
                val unlockExec = usbManager.stageAndUnlockBootloader(ahaRes.encryptDataHex)
                unlockExec.fold(
                    onSuccess = { msg ->
                        appendUnlockLog("Bootloader UNLOCKED: $msg")
                        _unlockState.update {
                            it.copy(
                                currentStep = 3,
                                isWorking = false,
                                activeStageLabel = "Unlocked",
                                isUnlockedSuccess = true,
                                waitHoursRemaining = null,
                                errorMessage = null,
                                statusMessage = "Bootloader unlocked successfully on ${product.uppercase()}!"
                            )
                        }
                        _snackbarMessage.value = "Bootloader unlocked successfully!"
                    },
                    onFailure = { err ->
                        val msg = err.message ?: "Fastboot unlock command failed"
                        appendUnlockLog("Fastboot execution error: $msg")
                        _unlockState.update {
                            it.copy(
                                isWorking = false,
                                activeStageLabel = "",
                                errorMessage = msg
                            )
                        }
                    }
                )
            }
            lockResult.onFailure { err ->
                _unlockState.update {
                    it.copy(isWorking = false, activeStageLabel = "", errorMessage = err.message ?: "Unlock failed")
                }
            }
        }
    }

    // ---- Mi Flash ----

    private fun updateFlashPlanFromCache() {
        val inspection = cachedRomInspection ?: return
        val actions = MiFlashRomManager.resolveActions(
            inspection = inspection,
            mode = _flashState.value.flashMode,
            singlePartitionName = _flashState.value.singlePartitionName
        )
        val steps = actions.filterIsInstance<FastbootAction.Flash>()
            .map { FastbootFlashStep(it.partition, it.imageFileName) }
        val totalBytes = actions.filterIsInstance<FastbootAction.Flash>().sumOf { it.sizeBytes }
        _flashState.update {
            it.copy(
                detectedSteps = steps,
                plannedActions = actions,
                totalPartitions = actions.size,
                totalRomBytes = totalBytes
            )
        }
    }

    fun selectFastbootRom(uri: Uri, displayName: String, isTreeUri: Boolean = false) {
        selectedRomIsTree = isTreeUri
        _flashState.update {
            it.copy(
                selectedFileUri = uri.toString(),
                selectedFileName = displayName,
                romType = if (isTreeUri) RomPackageType.FOLDER_FASTBOOT else RomPackageType.UNKNOWN,
                isInspecting = true,
                romValid = false,
                isRecoveryOtaWarning = false,
                targetProductCodename = "",
                antiRollbackRequired = "",
                detectedScripts = emptyList(),
                detectedSteps = emptyList(),
                plannedActions = emptyList(),
                statusMessage = if (isTreeUri) "Scanning extracted Fastboot ROM folder..." else "Inspecting Xiaomi ROM package...",
                errorMessage = null,
                isComplete = false
            )
        }
        viewModelScope.launch {
            val resolver = getApplication<Application>().contentResolver
            val inspectionResult = withContext(Dispatchers.IO) {
                runCatching {
                    MiFlashRomManager.inspectUri(resolver, uri, displayName, isTreeUri = isTreeUri)
                }
            }
            inspectionResult.fold(
                onSuccess = { inspection ->
                    cachedRomInspection = inspection
                    if (inspection.isRecoveryOta) {
                        _flashState.update {
                            it.copy(
                                isInspecting = false,
                                romType = inspection.packageType,
                                romValid = false,
                                isRecoveryOtaWarning = true,
                                autoReboot = false,
                                statusMessage = inspection.recoveryOtaHint,
                                errorMessage = inspection.recoveryOtaHint
                            )
                        }
                        return@fold
                    }

                    val defaultSingle = inspection.defaultSinglePartition
                    val actions = MiFlashRomManager.resolveActions(
                        inspection = inspection,
                        mode = _flashState.value.flashMode,
                        singlePartitionName = defaultSingle
                    )
                    val flashSteps = actions.filterIsInstance<FastbootAction.Flash>()
                        .map { FastbootFlashStep(it.partition, it.imageFileName) }
                    if (flashSteps.isEmpty()) {
                        _flashState.update {
                            it.copy(
                                isInspecting = false,
                                romType = inspection.packageType,
                                romValid = false,
                                errorMessage = "No Fastboot images or flash scripts found in $displayName."
                            )
                        }
                    } else {
                        val totalBytes = actions.filterIsInstance<FastbootAction.Flash>().sumOf { it.sizeBytes }
                        val autoRebootDefault = inspection.packageType != RomPackageType.SINGLE_IMAGE
                        _flashState.update {
                            it.copy(
                                isInspecting = false,
                                romType = inspection.packageType,
                                romValid = true,
                                isRecoveryOtaWarning = false,
                                targetProductCodename = inspection.targetProductCodename,
                                antiRollbackRequired = inspection.antiRollbackRequired,
                                singlePartitionName = defaultSingle,
                                autoReboot = autoRebootDefault,
                                detectedScripts = inspection.scripts.keys.sorted(),
                                detectedSteps = flashSteps,
                                plannedActions = actions,
                                totalPartitions = actions.size,
                                totalRomBytes = totalBytes,
                                statusMessage = buildString {
                                    append("Ready (${inspection.packageType.label}): ${actions.size} step(s)")
                                    if (inspection.targetProductCodename.isNotBlank()) {
                                        append(" • Device: ${inspection.targetProductCodename}")
                                    }
                                    if (totalBytes > 0L) {
                                        append(" • ${FormatUtils.formatBytes(totalBytes)}")
                                    }
                                }
                            )
                        }
                    }
                },
                onFailure = { err ->
                    cachedRomInspection = null
                    _flashState.update {
                        it.copy(
                            isInspecting = false,
                            romValid = false,
                            errorMessage = "Could not inspect ROM: ${err.message ?: "unreadable package"}"
                        )
                    }
                }
            )
        }
    }

    fun handoffSelectedRomToAssistant() {
        val state = _flashState.value
        val uriStr = state.selectedFileUri
        if (uriStr.isBlank()) return
        selectRecoveryRom(Uri.parse(uriStr), state.selectedFileName)
    }

    fun setFlashMode(mode: FlashMode) {
        _flashState.update { it.copy(flashMode = mode) }
        updateFlashPlanFromCache()
    }

    fun setAutoReboot(enabled: Boolean) {
        _flashState.update { it.copy(autoReboot = enabled) }
    }

    fun setSinglePartitionName(name: String) {
        _flashState.update { it.copy(singlePartitionName = name) }
        updateFlashPlanFromCache()
    }

    fun startFastbootFlash() {
        val state = _flashState.value
        val inspection = cachedRomInspection
        if (state.selectedFileUri.isBlank() || inspection == null) {
            _snackbarMessage.value = "Please select a Fastboot ROM (.tgz, .zip, folder, or .img) first"
            return
        }
        if (!state.romValid || state.plannedActions.isEmpty()) {
            _flashState.update {
                it.copy(errorMessage = state.errorMessage ?: "Select a valid Xiaomi Fastboot ROM package.")
            }
            return
        }
        val dev = deviceState.value
        if (dev.mode != ConnectionMode.FASTBOOT) {
            _flashState.update {
                it.copy(errorMessage = "Target phone must be connected in Fastboot mode via USB OTG.")
            }
            return
        }

        // Pre-flash safety checks: codename + Anti-Rollback protection (unknown values never count as a match)
        com.maheshtechnicals.mitoolplus.core.FlashPreflight.blockReason(
            romCodename = inspection.targetProductCodename,
            romArb = inspection.antiRollbackRequired,
            deviceCodename = dev.codename,
            deviceArb = dev.antiRollbackVersion,
            relocks = state.flashMode == FlashMode.CLEAN_ALL_AND_LOCK
        )?.let { reason ->
            _flashState.update { it.copy(errorMessage = reason) }
            return
        }

        if (UsbHub.isBusy.value) {
            _flashState.update {
                it.copy(errorMessage = "Another USB operation is running (${UsbHub.busyReason.value ?: "busy"}).")
            }
            return
        }
        val uri = Uri.parse(state.selectedFileUri)
        val app = getApplication<Application>()
        val resolver = app.contentResolver
        val stageDir = java.io.File(app.cacheDir, "miflash_stage")

        flashPaused = false
        flashJob?.cancel()
        flashJob = viewModelScope.launch {
            FlashForegroundService.start(app, "Mi Flash (${state.flashMode.title})", "Preparing ROM stream...", 0)
            val lockResult = UsbHub.runExclusive("Mi Flash (${state.flashMode.title})") {
                _flashState.update {
                    it.copy(
                        isRunning = true,
                        isPaused = false,
                        errorMessage = null,
                        isComplete = false,
                        completedPartitions = 0,
                        progress = 0f,
                        statusMessage = "Checking Fastboot parameters & preparing stream...",
                        activityEvents = listOf(
                            "Connected: ${dev.codename} (${dev.serialNumber}) • Source: ${inspection.packageType.label}"
                        )
                    )
                }

                val flashResult = withContext(Dispatchers.IO) {
                runCatching {
                    val slotCount = usbManager.getFastbootVar("slot-count").toIntOrNull()
                    val isAbDevice = (slotCount ?: 0) >= 2
                    val maxDownloadSize = usbManager.getMaxDownloadSizeBytes()

                    val actions = MiFlashRomManager.resolveActions(
                        inspection = inspection,
                        mode = state.flashMode,
                        singlePartitionName = state.singlePartitionName,
                        isAbDevice = isAbDevice
                    ).let { raw ->
                        if (state.autoReboot) raw
                        else raw.filterNot { it is FastbootAction.RebootTarget && it.target.isBlank() }
                    }
                    validateMiFlashActions(actions)

                    _flashState.update {
                        it.copy(
                            totalPartitions = actions.size,
                            activityEvents = it.activityEvents + "Fastboot max-download-size=${FormatUtils.formatBytes(maxDownloadSize)}, A/B=$isAbDevice (${actions.size} actions)"
                        )
                    }

                    val neededImages = actions.filterIsInstance<FastbootAction.Flash>()
                        .map { it.imageFileName }
                        .toSet()

                    stageDir.deleteRecursively()
                    stageDir.mkdirs()

                    try {
                        val isArchiveSource = inspection.packageType == RomPackageType.TGZ_FASTBOOT ||
                            inspection.packageType == RomPackageType.ZIP_FASTBOOT
                        var extractedFiles: Map<String, java.io.File> = emptyMap()

                        if (isArchiveSource) {
                            val availBytes = StatFs(app.cacheDir.absolutePath).availableBytes
                            val neededBytes = neededImages.sumOf { inspection.imageEntries[it] ?: 0L }
                            if (neededBytes > 0L && availBytes < neededBytes + 64L * 1024L * 1024L) {
                                error(
                                    "Insufficient free cache space (${FormatUtils.formatBytes(availBytes)} free, need ${FormatUtils.formatBytes(neededBytes)}). Pick an extracted ROM folder instead."
                                )
                            }

                            _flashState.update {
                                it.copy(
                                    currentPartition = "Extracting",
                                    statusMessage = "Streaming archive images safely to scratch storage...",
                                    activityEvents = it.activityEvents + "Staging ${neededImages.size} partition image(s)..."
                                )
                            }

                            var prevWritten = 0L
                            val estTotal = neededBytes.coerceAtLeast(1L)
                            extractedFiles = resolver.openInputStream(uri)?.use { stream ->
                                val cb: (String, Long, Long) -> Unit = { name, written, _ ->
                                    val frac = ((prevWritten + written).toFloat() / estTotal.toFloat()).coerceIn(0f, 1f)
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = "Staging ${name.substringAfterLast('/')}",
                                            progress = frac * 0.25f
                                        )
                                    }
                                }
                                if (inspection.packageType == RomPackageType.ZIP_FASTBOOT) {
                                    MiFlashRomManager.extractZipSelectedToDirectory(
                                        rawStream = stream,
                                        neededImageNames = neededImages,
                                        outputDir = stageDir,
                                        isCancelled = { !isActive },
                                        onFileProgress = cb
                                    )
                                } else {
                                    TgzRomParser.extractSelectedToDirectory(
                                        rawStream = stream,
                                        neededImageNames = neededImages,
                                        outputDir = stageDir,
                                        isCancelled = { !isActive },
                                        onFileProgress = cb
                                    )
                                }
                            } ?: error("Could not reopen Fastboot ROM archive")
                        }

                        val baseOffset = if (isArchiveSource) 0.25f else 0.0f
                        val flashSpan = 1f - baseOffset

                        actions.forEachIndexed { idx, action ->
                            while (flashPaused && isActive) {
                                kotlinx.coroutines.delay(150L)
                            }
                            if (!isActive) error("Flashing cancelled by user")

                            fun updateStepProgress(stepFraction: Float) {
                                val overall = baseOffset + flashSpan * ((idx + stepFraction) / actions.size.coerceAtLeast(1).toFloat())
                                val clamped = overall.coerceIn(0f, 1f)
                                _flashState.update { it.copy(progress = clamped) }
                                FlashForegroundService.update(
                                    app,
                                    "Mi Flash (${state.flashMode.title})",
                                    "${_flashState.value.currentPartition} (${(clamped * 100f).toInt()}%)",
                                    (clamped * 100f).toInt()
                                )
                            }

                            when (action) {
                                is FastbootAction.Flash -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = action.partition,
                                            completedPartitions = idx,
                                            statusMessage = "Flashing ${action.partition}...",
                                            activityEvents = it.activityEvents + "flash ${action.partition} <- ${action.imageFileName.substringAfterLast('/')}"
                                        )
                                    }

                                    val directUri = inspection.imageDocumentUris[action.imageFileName]
                                    val stagedFile = extractedFiles[action.imageFileName]

                                    if (stagedFile != null && stagedFile.exists()) {
                                        flashLocalFileRespectingSparse(
                                            partition = action.partition,
                                            file = stagedFile,
                                            maxDownloadSize = maxDownloadSize,
                                            sliceWorkDir = java.io.File(stageDir, "slices"),
                                            onProgress = ::updateStepProgress
                                        )
                                        // Delete if no later step needs the same file (A/B scripts may flash both _a and _b)
                                        val usedLater = actions.drop(idx + 1).any {
                                            it is FastbootAction.Flash && it.imageFileName == action.imageFileName
                                        }
                                        if (!usedLater) stagedFile.delete()
                                    } else if (directUri != null) {
                                        val size = action.sizeBytes
                                        if (size > maxDownloadSize) {
                                            val tmpCopy = java.io.File(stageDir, "oversize_${action.partition}.img")
                                            resolver.openInputStream(directUri)?.use { src ->
                                                tmpCopy.outputStream().use { dst -> src.copyTo(dst, 64 * 1024) }
                                            } ?: error("Unable to open ${action.imageFileName}")
                                            try {
                                                flashLocalFileRespectingSparse(
                                                    partition = action.partition,
                                                    file = tmpCopy,
                                                    maxDownloadSize = maxDownloadSize,
                                                    sliceWorkDir = java.io.File(stageDir, "slices"),
                                                    onProgress = ::updateStepProgress
                                                )
                                            } finally {
                                                tmpCopy.delete()
                                            }
                                        } else {
                                            resolver.openInputStream(directUri)?.use { imgStream ->
                                                usbManager.flashPartitionStream(action.partition, size, imgStream, ::updateStepProgress)
                                                    .getOrThrow()
                                            } ?: error("Unable to open ${action.imageFileName}")
                                        }
                                    } else {
                                        error("Missing image ${action.imageFileName} in ROM package")
                                    }
                                }

                                is FastbootAction.Erase -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = "erase ${action.partition}",
                                            completedPartitions = idx,
                                            statusMessage = "Erasing ${action.partition}...",
                                            activityEvents = it.activityEvents + "erase ${action.partition}"
                                        )
                                    }
                                    usbManager.executeErasePartition(action.partition).getOrThrow()
                                    updateStepProgress(1f)
                                }

                                is FastbootAction.SetActiveSlot -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = "slot ${action.slot}",
                                            completedPartitions = idx,
                                            statusMessage = "Setting active slot '${action.slot}'...",
                                            activityEvents = it.activityEvents + "set_active ${action.slot}"
                                        )
                                    }
                                    usbManager.executeSetActiveSlot(action.slot).getOrThrow()
                                    updateStepProgress(1f)
                                }

                                is FastbootAction.OemCommand -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = "oem ${action.command}",
                                            completedPartitions = idx,
                                            statusMessage = "Running fastboot oem ${action.command}...",
                                            activityEvents = it.activityEvents + "oem ${action.command}"
                                        )
                                    }
                                    usbManager.executeOemCommand(action.command).getOrThrow()
                                    updateStepProgress(1f)
                                }

                                is FastbootAction.RebootTarget -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = action.summaryLabel(),
                                            completedPartitions = idx,
                                            statusMessage = "Executing ${action.summaryLabel()}...",
                                            activityEvents = it.activityEvents + action.summaryLabel()
                                        )
                                    }
                                    usbManager.rebootDevice(action.target).getOrThrow()
                                    if (action.target.equals("fastboot", ignoreCase = true) ||
                                        action.target.equals("bootloader", ignoreCase = true)
                                    ) {
                                        val expectUserspace = action.target.equals("fastboot", ignoreCase = true)
                                        _flashState.update {
                                            it.copy(
                                                statusMessage = if (expectUserspace) "Waiting for FastbootD reconnection..." else "Waiting for Bootloader reconnection..."
                                            )
                                        }
                                        val reconnected = usbManager.waitForFastbootTransition(
                                            expectUserspace = expectUserspace,
                                            timeoutMs = 45_000L
                                        )
                                        if (reconnected == null) {
                                            error("Timed out waiting for USB OTG reconnection after ${action.summaryLabel()}")
                                        }
                                    }
                                    updateStepProgress(1f)
                                }

                                is FastbootAction.DeleteLogical -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = "delete-logical ${action.partition}",
                                            completedPartitions = idx,
                                            statusMessage = "Deleting logical partition ${action.partition}...",
                                            activityEvents = it.activityEvents + action.summaryLabel()
                                        )
                                    }
                                    val delRes = usbManager.executeFastbootRawCommand("delete-logical-partition:${action.partition}")
                                    handleMiFlashDeleteResult(action.partition, delRes)
                                    updateStepProgress(1f)
                                }

                                is FastbootAction.CreateLogical -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = "create-logical ${action.partition}",
                                            completedPartitions = idx,
                                            statusMessage = "Creating logical partition ${action.partition}...",
                                            activityEvents = it.activityEvents + action.summaryLabel()
                                        )
                                    }
                                    usbManager.executeFastbootRawCommand("create-logical-partition:${action.partition}:${action.sizeBytes}").getOrThrow()
                                    updateStepProgress(1f)
                                }

                                is FastbootAction.ResizeLogical -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = "resize-logical ${action.partition}",
                                            completedPartitions = idx,
                                            statusMessage = "Resizing logical partition ${action.partition}...",
                                            activityEvents = it.activityEvents + action.summaryLabel()
                                        )
                                    }
                                    usbManager.executeFastbootRawCommand("resize-logical-partition:${action.partition}:${action.sizeBytes}").getOrThrow()
                                    updateStepProgress(1f)
                                }

                                is FastbootAction.WipeSuper -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = "wipe-super",
                                            completedPartitions = idx,
                                            statusMessage = "Wiping super dynamic partition...",
                                            activityEvents = it.activityEvents + action.summaryLabel()
                                        )
                                    }
                                    val staged = extractedFiles[action.imageFileName]
                                    val uri = inspection.imageDocumentUris[action.imageFileName]
                                    if (staged != null && staged.exists()) {
                                        staged.inputStream().buffered(64 * 1024).use { fis ->
                                            usbManager.flashPartitionStream("super_empty", staged.length(), fis, ::updateStepProgress).getOrThrow()
                                        }
                                    } else if (uri != null) {
                                        resolver.openInputStream(uri)?.use { inp ->
                                            usbManager.flashPartitionStream("super_empty", action.sizeBytes, inp, ::updateStepProgress).getOrThrow()
                                        } ?: error("Cannot open ${action.imageFileName}")
                                    }
                                    usbManager.executeFastbootRawCommand("update-super:super:wipe").getOrThrow()
                                    updateStepProgress(1f)
                                }

                                FastbootAction.SnapshotCancel -> {
                                    _flashState.update {
                                        it.copy(
                                            currentPartition = "snapshot-update",
                                            completedPartitions = idx,
                                            statusMessage = "Cancelling pending virtual A/B snapshot...",
                                            activityEvents = it.activityEvents + "snapshot-update cancel"
                                        )
                                    }
                                    usbManager.executeFastbootRawCommand("snapshot-update:cancel")
                                    updateStepProgress(1f)
                                }

                                is FastbootAction.SkippedNotice -> {
                                    _flashState.update {
                                        it.copy(
                                            completedPartitions = idx,
                                            activityEvents = it.activityEvents + "Note: ${action.reason}"
                                        )
                                    }
                                    updateStepProgress(1f)
                                }
                            }
                        }

                        if (state.autoReboot && actions.none { it is FastbootAction.RebootTarget && it.target.isBlank() }) {
                            _flashState.update {
                                it.copy(
                                    currentPartition = "Rebooting",
                                    statusMessage = "Rebooting target device to system...",
                                    activityEvents = it.activityEvents + "reboot"
                                )
                            }
                            runCatching { usbManager.rebootDevice("") }
                        }
                    } finally {
                        stageDir.deleteRecursively()
                    }
                }
            }

                flashResult.fold(
                    onSuccess = {
                        val count = _flashState.value.totalPartitions
                        _flashState.update {
                            it.copy(
                                isRunning = false,
                                isComplete = true,
                                completedPartitions = count,
                                progress = 1f,
                                currentPartition = "Complete",
                                statusMessage = "ROM flashing completed successfully (${state.flashMode.title}).",
                                activityEvents = it.activityEvents + "All $count Fastboot step(s) completed."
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
            FlashForegroundService.stop(app)
            lockResult.onFailure { err ->
                _flashState.update {
                    it.copy(isRunning = false, errorMessage = err.message ?: "Fastboot flashing failed")
                }
            }
        }
    }

    private suspend fun flashLocalFileRespectingSparse(
        partition: String,
        file: java.io.File,
        maxDownloadSize: Long,
        sliceWorkDir: java.io.File,
        onProgress: (Float) -> Unit
    ) {
        val len = file.length()
        if (len <= maxDownloadSize) {
            file.inputStream().buffered(64 * 1024).use { fis ->
                usbManager.flashPartitionStream(partition, len, fis, onProgress).getOrThrow()
            }
            return
        }

        // Uses SparseChunkHelper (supports both already-sparse resparsing & raw->sparse on-the-fly chunking)
        usbManager.flashPartitionChunked(
            partition = partition,
            totalBytes = len,
            openStream = { file.inputStream().buffered(64 * 1024) },
            onProgress = onProgress,
            onInfo = { info ->
                _flashState.update { it.copy(statusMessage = info) }
            }
        ).getOrThrow()
        onProgress(1f)
    }

    fun pauseFastbootFlash() {
        if (!_flashState.value.isRunning) return
        flashPaused = true
        _flashState.update { it.copy(isPaused = true, statusMessage = "Flashing paused between steps.") }
    }

    fun resumeFastbootFlash() {
        if (!_flashState.value.isRunning) return
        flashPaused = false
        _flashState.update { it.copy(isPaused = false, statusMessage = "Resuming flashing...") }
    }

    fun cancelFastbootFlash() {
        flashPaused = false
        flashJob?.cancel()
        flashJob = null
        FlashForegroundService.stop(getApplication())
        java.io.File(getApplication<Application>().cacheDir, "miflash_stage").deleteRecursively()
        _flashState.update {
            it.copy(isRunning = false, isPaused = false, statusMessage = "Flashing cancelled.", errorMessage = null)
        }
    }

    // ---- Mi Assistant ----

    private fun appendAssistantLog(message: String) {
        UniLogger.log("[MiAssistant] $message")
        val stamp = FormatUtils.formatBeijingClockMs(ntpClock.beijingNowMs())
        _assistantState.update { state ->
            state.copy(activityLogs = (state.activityLogs + "[$stamp] $message").takeLast(60))
        }
    }

    fun setAssistantSideloadMode(mode: SideloadProtocolMode) {
        _assistantState.update { it.copy(sideloadMode = mode, errorMessage = null) }
        appendAssistantLog("Sideload mode set to: ${mode.label}")
    }

    fun readAssistantDeviceInfo() {
        if (deviceState.value.mode != ConnectionMode.MI_ASSISTANT) {
            _assistantState.update {
                it.copy(errorMessage = "Connect phone in Mi-Assistant mode first (Volume Up + Power -> Connect with MiAssistant).")
            }
            return
        }
        viewModelScope.launch {
            _assistantState.update { it.copy(isLoadingInfo = true, errorMessage = null) }
            appendAssistantLog("Querying Mi-Assistant device telemetry...")
            usbManager.readMiAssistantDeviceInfo().fold(
                onSuccess = { info ->
                    appendAssistantLog("Read device info: ${info.device} • ${info.version} (Zone ${info.romZone}, SN ${info.serialNumber})")
                    _assistantState.update {
                        it.copy(
                            isLoadingInfo = false,
                            deviceInfo = info,
                            deviceCodename = info.device.ifBlank { it.deviceCodename },
                            deviceMiuiVersion = info.version.ifBlank { it.deviceMiuiVersion },
                            statusMessage = "Connected: ${info.device.uppercase()} • ${info.version.ifBlank { "Mi-Recovery" }}"
                        )
                    }
                },
                onFailure = { err ->
                    val msg = err.message ?: "Could not read Mi-Assistant device info"
                    appendAssistantLog("Read info failed: $msg")
                    _assistantState.update { it.copy(isLoadingInfo = false, errorMessage = msg) }
                }
            )
        }
    }

    fun checkAllowedOfficialRoms() {
        if (deviceState.value.mode != ConnectionMode.MI_ASSISTANT) {
            _assistantState.update {
                it.copy(errorMessage = "Connect phone in Mi-Assistant mode first to query allowed Xiaomi Recovery ROMs.")
            }
            return
        }
        viewModelScope.launch {
            _assistantState.update { it.copy(isCheckingRoms = true, errorMessage = null) }
            var info = _assistantState.value.deviceInfo
            if (!info.isLoaded) {
                info = usbManager.readMiAssistantDeviceInfo().getOrElse { err ->
                    _assistantState.update {
                        it.copy(isCheckingRoms = false, errorMessage = err.message ?: "Failed reading device telemetry")
                    }
                    return@launch
                }
                _assistantState.update {
                    it.copy(
                        deviceInfo = info,
                        deviceCodename = info.device.ifBlank { it.deviceCodename },
                        deviceMiuiVersion = info.version.ifBlank { it.deviceMiuiVersion }
                    )
                }
            }
            appendAssistantLog("Checking permitted official Recovery ROMs on update.miui.com for ${info.device}...")
            assistantClient.findFlashableRoms(info).fold(
                onSuccess = { roms ->
                    appendAssistantLog("Server returned ${roms.size} flashable Recovery ROM(s) for ${info.device}.")
                    _assistantState.update {
                        it.copy(
                            isCheckingRoms = false,
                            allowedRoms = roms,
                            statusMessage = if (roms.isNotEmpty()) {
                                "Found ${roms.size} official flashable Recovery ROM(s) for ${info.device}."
                            } else {
                                "No downloadable Recovery ROM packages currently returned for ${info.device} (${info.version})."
                            }
                        )
                    }
                },
                onFailure = { err ->
                    val msg = err.message ?: "Could not query update.miui.com"
                    appendAssistantLog("Allowed ROM check error: $msg")
                    _assistantState.update { it.copy(isCheckingRoms = false, errorMessage = msg) }
                }
            )
        }
    }

    fun runAssistantUtilityCommand(command: String, label: String) {
        if (deviceState.value.mode != ConnectionMode.MI_ASSISTANT) {
            _assistantState.update {
                it.copy(errorMessage = "Connect phone in Mi-Assistant mode first.")
            }
            return
        }
        viewModelScope.launch {
            _assistantState.update { it.copy(isRunning = true, errorMessage = null, statusMessage = "Executing $label...") }
            appendAssistantLog("Sending Mi-Assistant command: $command")
            usbManager.runMiAssistantCommand(command).fold(
                onSuccess = { reply ->
                    appendAssistantLog("$label response: ${reply.ifBlank { "OK" }}")
                    _assistantState.update {
                        it.copy(
                            isRunning = false,
                            statusMessage = "$label completed${if (reply.isNotBlank()) ": $reply" else "."}"
                        )
                    }
                    _snackbarMessage.value = "$label completed"
                },
                onFailure = { err ->
                    val msg = err.message ?: "$label failed"
                    appendAssistantLog("$label error: $msg")
                    _assistantState.update { it.copy(isRunning = false, errorMessage = msg) }
                }
            )
        }
    }

    fun selectRecoveryRom(uri: Uri, displayName: String) {
        _assistantState.update {
            it.copy(
                selectedRomUri = uri.toString(),
                selectedRomName = displayName,
                isInspecting = true,
                romValid = false,
                romPackageInfo = "",
                romMetadataSummary = "",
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
                        appendAssistantLog("Selected ROM $displayName: ${info.summary}")
                        _assistantState.update {
                            it.copy(
                                isInspecting = false,
                                romValid = true,
                                romPackageInfo = info.summary,
                                romMetadataSummary = info.metadataSummary,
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

        if (UsbHub.isBusy.value) {
            _assistantState.update {
                it.copy(errorMessage = "Another USB operation is running (${UsbHub.busyReason.value ?: "busy"}).")
            }
            return
        }
        val app = getApplication<Application>()
        val uri = Uri.parse(state.selectedRomUri)
        sideloadJob?.cancel()
        sideloadJob = viewModelScope.launch {
            FlashForegroundService.start(app, "Mi Assistant Sideload", "Inspecting Recovery ROM...", 0)
            val lockResult = UsbHub.runExclusive("Mi Assistant Sideload") {
                _assistantState.update {
                    it.copy(
                        isRunning = true,
                        isComplete = false,
                        errorMessage = null,
                        progress = 0f,
                        sideloadPhaseLabel = "Preparing",
                        statusMessage = "Inspecting file size & Recovery session..."
                    )
                }
                appendAssistantLog("Starting Mi-Assistant sideload (${state.sideloadMode.label})...")

                val resolver = app.contentResolver
                val totalSize = withContext(Dispatchers.IO) {
                    val queried = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                        val idx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (c.moveToFirst() && idx >= 0 && !c.isNull(idx)) c.getLong(idx) else -1L
                    } ?: -1L
                    val descriptorSize = if (queried > 0L) -1L else {
                        resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                    }
                    resolveValidContentLength(queried, descriptorSize)
                }

                if (totalSize <= 0L) {
                    _assistantState.update {
                        it.copy(isRunning = false, errorMessage = "Unable to determine ROM file size for sideloading.")
                    }
                    return@runExclusive
                }

                var validateToken: String? = null
                if (state.sideloadMode == SideloadProtocolMode.OFFICIAL_VALIDATED) {
                    var devInfo = _assistantState.value.deviceInfo
                    if (!devInfo.isLoaded) {
                        _assistantState.update {
                            it.copy(sideloadPhaseLabel = "Reading Device Info", statusMessage = "Reading Mi-Assistant telemetry...")
                        }
                        devInfo = usbManager.readMiAssistantDeviceInfo().getOrElse { err ->
                            val msg = err.message ?: "Failed reading device info from Mi-Recovery"
                            appendAssistantLog("Error: $msg")
                            _assistantState.update { it.copy(isRunning = false, errorMessage = msg) }
                            return@runExclusive
                        }
                        _assistantState.update {
                            it.copy(
                                deviceInfo = devInfo,
                                deviceCodename = devInfo.device.ifBlank { it.deviceCodename },
                                deviceMiuiVersion = devInfo.version.ifBlank { it.deviceMiuiVersion }
                            )
                        }
                    }

                    _assistantState.update {
                        it.copy(sideloadPhaseLabel = "Computing MD5 / SHA-1", statusMessage = "Calculating MD5 & SHA-1 checksums (${FormatUtils.formatBytes(totalSize)})...")
                    }
                    appendAssistantLog("Computing MD5 + SHA-1 for ${state.selectedRomName}...")
                    val hashes = runCatching {
                        resolver.openInputStream(uri)?.use { stream ->
                            assistantClient.computeMd5AndSha1(
                                stream = stream,
                                totalBytes = totalSize,
                                onProgress = { hp ->
                                    _assistantState.update {
                                        it.copy(
                                            progress = hp * 0.2f,
                                            statusMessage = "Hashing Recovery ZIP (${(hp * 100).toInt()}%)..."
                                        )
                                    }
                                },
                                isCancelled = { !isActive }
                            )
                        } ?: error("Unable to open ROM stream for checksum verification")
                    }.getOrElse { err ->
                        _assistantState.update { it.copy(isRunning = false, errorMessage = err.message ?: "Checksum failed") }
                        return@runExclusive
                    }
                    appendAssistantLog("MD5: ${hashes.md5.take(12)}... • SHA1: ${hashes.sha1.take(12)}...")

                    _assistantState.update {
                        it.copy(
                            sideloadPhaseLabel = "Server Verification",
                            statusMessage = "Verifying package signature with update.miui.com..."
                        )
                    }
                    val verified = assistantClient.verifyPackageForDevice(devInfo, hashes.md5, hashes.sha1).getOrElse { err ->
                        val msg = err.message ?: "Xiaomi server rejected Recovery ROM validation"
                        appendAssistantLog("Validation failed: $msg")
                        _assistantState.update { it.copy(isRunning = false, errorMessage = msg) }
                        return@runExclusive
                    }
                    validateToken = verified.validateToken
                    // The server's erase flag is a data-loss warning: pause and require an explicit decision for
                    // THIS device and package (flag "0" = no erase; anything else, including unknown, asks).
                    if (verified.eraseWarning) {
                        val decision = CompletableDeferred<Boolean>()
                        eraseDecision = decision
                        _assistantState.update {
                            it.copy(
                                eraseConfirm = EraseConfirm(it.deviceCodename, it.selectedRomName, verified.eraseFlag.ifBlank { "unknown" }),
                                statusMessage = "Waiting for your decision: this package may erase data"
                            )
                        }
                        val accepted = try { decision.await() } finally {
                            eraseDecision = null
                            _assistantState.update { it.copy(eraseConfirm = null) }
                        }
                        if (!accepted) {
                            appendAssistantLog("Sideload stopped: data-erase warning was declined.")
                            _assistantState.update { it.copy(isRunning = false, errorMessage = "Cancelled - nothing was sent to the phone.") }
                            return@runExclusive
                        }
                        appendAssistantLog("User accepted the data-erase warning.")
                    }
                    appendAssistantLog("Server issued RSA Validate ticket (Erase=${verified.eraseFlag.ifBlank { "unknown" }}).")
                }

            // Use seekable FileChannel random-access block sideload when ParcelFileDescriptor is supported
            val pfd = withContext(Dispatchers.IO) {
                runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()
            }

            if (pfd != null) {
                val channelRes = pfd.use { fd ->
                    usbManager.sideloadZipChannel(
                        totalBytes = totalSize,
                        channelProvider = { java.io.FileInputStream(fd.fileDescriptor).channel },
                        validateToken = validateToken,
                        onProgress = { phaseLabel, p ->
                            val scaled = if (state.sideloadMode == SideloadProtocolMode.OFFICIAL_VALIDATED) {
                                0.2f + p * 0.8f
                            } else {
                                p
                            }
                            _assistantState.update {
                                it.copy(
                                    sideloadPhaseLabel = phaseLabel,
                                    progress = scaled.coerceIn(0f, 1f),
                                    statusMessage = "$phaseLabel (${(p * 100).toInt()}%)..."
                                )
                            }
                        },
                        isCancelled = { !isActive }
                    )
                }
                channelRes.fold(
                    onSuccess = { msg ->
                        appendAssistantLog("Sideload finished: $msg")
                        _assistantState.update {
                            it.copy(
                                isRunning = false,
                                isComplete = true,
                                progress = 1f,
                                sideloadPhaseLabel = "Complete",
                                statusMessage = msg
                            )
                        }
                    },
                    onFailure = { err ->
                        val msg = err.message ?: "Mi-Assistant sideload failed"
                        appendAssistantLog("Sideload error: $msg")
                        _assistantState.update { it.copy(isRunning = false, errorMessage = msg) }
                    }
                )
            } else {
                val result = usbManager.sideloadZipStream(
                    totalBytes = totalSize,
                    streamProvider = { resolver.openInputStream(uri) ?: error("Cannot open ROM stream") },
                    onProgress = { progress ->
                        _assistantState.update {
                            it.copy(
                                sideloadPhaseLabel = "Transferring",
                                progress = progress,
                                statusMessage = "Sideloading ROM package (${(progress * 100).toInt()}%)..."
                            )
                        }
                    },
                    isCancelled = { !isActive }
                )

                result.fold(
                    onSuccess = {
                        appendAssistantLog("Sideload stream finished cleanly.")
                        _assistantState.update {
                            it.copy(
                                isRunning = false,
                                isComplete = true,
                                progress = 1f,
                                sideloadPhaseLabel = "Complete",
                                statusMessage = "Recovery ROM sideloaded successfully."
                            )
                        }
                    },
                    onFailure = { err ->
                        val msg = err.message ?: "Mi-Assistant sideload failed"
                        appendAssistantLog("Sideload error: $msg")
                        _assistantState.update {
                            it.copy(isRunning = false, errorMessage = msg)
                        }
                    }
                )
            }
            }
            FlashForegroundService.stop(app)
            lockResult.onFailure { err ->
                _assistantState.update {
                    it.copy(isRunning = false, errorMessage = err.message ?: "Mi-Assistant sideload failed")
                }
            }
        }
    }

    fun cancelAssistantSideload() {
        sideloadJob?.cancel()
        sideloadJob = null
        FlashForegroundService.stop(getApplication())
        appendAssistantLog("Sideload cancelled by user.")
        _assistantState.update {
            it.copy(isRunning = false, sideloadPhaseLabel = "", statusMessage = "Sideload cancelled.", errorMessage = null)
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
        viewModelScope.launch {
            settingsRepo.saveCommunityToken(normalized)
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
                    appendApplyLog(ApplyLogLevel.WARNING, "NTP sync unreachable. Nothing was armed: choose \"Use Clock\" to accept the device clock, then arm again.")
                }
                // Stop here (audit T01): arming on an unconfirmed device clock is a decision only the user may take.
                if (_communityState.value.ntpFailedNeedsConfirm) return@launch
            }

            if (st.latency == null) {
                appendApplyLog(ApplyLogLevel.INFO, "Measuring API latency before computing trigger...")
                latencyProbe.measure(token, devId).onSuccess { lat ->
                    _communityState.update { it.copy(latency = lat) }
                    appendApplyLog(ApplyLogLevel.SUCCESS, "Measured avg latency: ${lat.avgLatencyMs} ms (${lat.quality.name}).")
                }
            }

            val nowBeijing = ntpClock.beijingNowMs()
            var plan = TriggerPlanner.plan(
                nowBeijingMs = nowBeijing,
                profile = settings.timingProfile,
                avgLatencyMs = _communityState.value.latency?.avgLatencyMs ?: 0L,
                customTimingsMs = settings.customTimingsMs
            )
            if (forceTomorrow && !plan.isTomorrow) {
                plan = TriggerPlanner.plan(
                    nowBeijingMs = plan.midnightBeijingMs + 60_000L,
                    profile = settings.timingProfile,
                    avgLatencyMs = _communityState.value.latency?.avgLatencyMs ?: 0L,
                    customTimingsMs = settings.customTimingsMs
                ).copy(isTomorrow = true)
            }

            val burstCount = settings.burstCount
            val primaryTrigger = plan.primaryTriggerBeijingMs
            val primaryDisplay = FormatUtils.formatBeijingDisplay(
                beijingEpochMs = primaryTrigger,
                use12Hour = settings.use12HourClock,
                showMillis = settings.showMilliseconds
            )

            _communityState.update {
                it.copy(
                    isArmed = true,
                    triggerPlan = plan,
                    runState = ApplyRunState.Armed(
                        triggerAtBeijingMs = primaryTrigger,
                        triggerMomentsBeijingMs = plan.triggerMomentsBeijingMs,
                        isTomorrow = plan.isTomorrow
                    ),
                    lastResultTitle = "Burst Armed (${settings.timingProfile.displayName})",
                    lastResultDetail = "First shot at $primaryDisplay UTC+8 ($burstCount shots @ ${settings.burstIntervalMs} ms)."
                )
            }
            appendApplyLog(
                ApplyLogLevel.INFO,
                "Armed ${settings.timingProfile.displayName} profile for $primaryDisplay UTC+8 (${plan.triggerMomentsBeijingMs.size} triggers × $burstCount shots)."
            )

            // T-60s NTP clock re-sync, T-30s DNS pre-resolve, T-10s TLS pre-warm, then T-2s precision window
            var resyncedAt60 = false
            var dnsWarmedAt30 = false
            var preWarmedAt10 = false
            while (isActive) {
                val remainingMs = primaryTrigger - ntpClock.beijingNowMs()
                if (remainingMs <= 2_000L) break
                if (!resyncedAt60 && remainingMs <= 60_000L) {
                    resyncedAt60 = true
                    launch {
                        ntpClock.sync(primary = settings.ntpServer).onSuccess { sync ->
                            _communityState.update { it.copy(ntpSync = sync) }
                            appendApplyLog(ApplyLogLevel.INFO, "T-60s NTP re-sync: ${sync.offsetMs} ms (${sync.serverUsed}).")
                        }
                    }
                }
                if (!dnsWarmedAt30 && remainingMs <= 30_000L) {
                    dnsWarmedAt30 = true
                    launch(Dispatchers.IO) {
                        runCatching { java.net.InetAddress.getAllByName(XiaomiCommunityClient.API_HOST) }
                        appendApplyLog(ApplyLogLevel.INFO, "T-30s DNS pre-resolved for ${XiaomiCommunityClient.API_HOST}.")
                    }
                }
                if (!preWarmedAt10 && remainingMs <= 10_000L) {
                    preWarmedAt10 = true
                    appendApplyLog(ApplyLogLevel.INFO, "T-10s Pre-warming TLS connection to ${XiaomiCommunityClient.API_HOST}...")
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
                onLog = { level, msg -> appendApplyLog(level, msg) }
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
                    profile = settings.timingProfile.name,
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

    // ---- Remote Firmware Extractor (fcetool + payload.bin) ----

    fun updateExtractorUrl(url: String) {
        _extractorState.update { it.copy(romUrl = url, errorMessage = null) }
    }

    fun updateExtractorSearch(query: String) {
        _extractorState.update { it.copy(searchQuery = query) }
    }

    fun updateExtractorFilter(filter: ExtractorFilter) {
        _extractorState.update { it.copy(quickFilter = filter) }
    }

    fun selectExtractorTab(tab: ExtractorSourceTab) {
        _extractorState.update { it.copy(activeTab = tab) }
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

    fun selectPayloadPartition(partitionName: String) {
        _extractorState.update { state ->
            state.copy(
                partitions = state.partitions.map { part ->
                    part.copy(isSelected = part.partitionName == partitionName && !part.isSelected)
                }
            )
        }
    }

    fun cancelExtractorOperation() {
        extractorJob?.cancel()
        extractorJob = null
        _extractorState.update {
            it.copy(
                isInspecting = false,
                isExtracting = false,
                extractProgress = 0f,
                statusMessage = "Operation cancelled"
            )
        }
    }

    fun inspectRemoteZip() {
        val url = _extractorState.value.romUrl.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            _extractorState.update { it.copy(errorMessage = "Enter a valid http:// or https:// firmware .zip or payload.bin URL") }
            return
        }
        extractorJob?.cancel()
        extractorJob = viewModelScope.launch {
            _extractorState.update {
                it.copy(
                    isInspecting = true,
                    errorMessage = null,
                    lastExtractedSummary = null,
                    archiveInfo = null,
                    entries = emptyList(),
                    partitions = emptyList(),
                    statusMessage = "Reading remote ZIP64 / payload.bin directory via HTTP Range requests..."
                )
            }
            val result = remoteZipExtractor.inspectRemoteArchive(url)
            result.fold(
                onSuccess = { inspection ->
                    val hasPartitions = inspection.partitions.isNotEmpty()
                    val defaultTab = if (hasPartitions) ExtractorSourceTab.PAYLOAD_PARTITIONS else ExtractorSourceTab.ZIP_ENTRIES
                    val summaryMsg = when {
                        hasPartitions && inspection.entries.isNotEmpty() ->
                            "Found ${inspection.partitions.size} OTA partitions inside payload.bin & ${inspection.entries.size} ZIP entries."
                        hasPartitions ->
                            "Found ${inspection.partitions.size} OTA partitions inside remote payload.bin."
                        else ->
                            "Found ${inspection.entries.size} files inside remote archive. Select a file to extract."
                    }
                    _extractorState.update {
                        it.copy(
                            isInspecting = false,
                            archiveInfo = inspection.archiveInfo,
                            entries = inspection.entries,
                            partitions = inspection.partitions,
                            activeTab = defaultTab,
                            statusMessage = summaryMsg
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) return@fold
                    _extractorState.update {
                        it.copy(
                            isInspecting = false,
                            errorMessage = err.message ?: "Failed to read remote archive"
                        )
                    }
                }
            )
        }
    }

    fun extractSelectedToUri(targetUri: Uri) {
        val st = _extractorState.value
        val activeTab = st.activeTab
        val selectedPartition = if (activeTab == ExtractorSourceTab.PAYLOAD_PARTITIONS) {
            st.partitions.firstOrNull { it.isSelected }
        } else null
        val selectedEntry = if (activeTab == ExtractorSourceTab.ZIP_ENTRIES) {
            st.entries.firstOrNull { it.isSelected }
        } else null

        if (selectedPartition == null && selectedEntry == null) {
            _snackbarMessage.value = "Select a partition or file from the list first"
            return
        }

        extractorJob?.cancel()
        extractorJob = viewModelScope.launch {
            val label = selectedPartition?.let { "${it.partitionName}.img" } ?: selectedEntry!!.fileName.substringAfterLast("/")
            _extractorState.update {
                it.copy(
                    isExtracting = true,
                    extractProgress = 0f,
                    errorMessage = null,
                    lastExtractedSummary = null,
                    statusMessage = "Streaming & extracting $label via HTTP Range..."
                )
            }
            val resolver = getApplication<Application>().contentResolver
            val result = runCatching {
                resolver.openOutputStream(targetUri)?.use { out ->
                    if (selectedPartition != null) {
                        val info = st.archiveInfo ?: error("Inspect the remote archive first.")
                        val extractRes = remoteZipExtractor.extractPayloadPartitionToStream(
                            zipUrl = st.romUrl.trim(),
                            partition = selectedPartition,
                            archiveInfo = info,
                            output = out
                        ) { progress ->
                            _extractorState.update { it.copy(extractProgress = progress) }
                        }.getOrThrow()
                        val shaTag = if (extractRes.sha256Verified) " • SHA-256 verified ✓" else ""
                        "$label (${FormatUtils.formatBytes(extractRes.bytesWritten)})$shaTag"
                    } else {
                        val entry = selectedEntry!!
                        val bytes = remoteZipExtractor.extractEntryToStream(
                            zipUrl = st.archiveInfo?.resolvedUrl?.ifBlank { st.romUrl.trim() } ?: st.romUrl.trim(),
                            entry = entry,
                            output = out
                        ) { progress ->
                            _extractorState.update { it.copy(extractProgress = progress) }
                        }.getOrThrow()
                        "$label (${FormatUtils.formatBytes(bytes)})"
                    }
                } ?: error("Could not open destination file for writing")
            }
            result.fold(
                onSuccess = { summaryText ->
                    _extractorState.update {
                        it.copy(
                            isExtracting = false,
                            extractProgress = 1f,
                            lastExtractedSummary = summaryText,
                            statusMessage = "Extracted $summaryText successfully!"
                        )
                    }
                    _snackbarMessage.value = "Saved $label"
                },
                onFailure = { err ->
                    if (err is CancellationException) return@fold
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

internal fun resolveValidContentLength(queriedSize: Long, descriptorSize: Long): Long = when {
    queriedSize > 0L -> queriedSize
    descriptorSize > 0L -> descriptorSize
    else -> -1L
}

internal fun validateMiFlashActions(actions: List<FastbootAction>) {
    for (action in actions) {
        when (action) {
            is FastbootAction.CreateLogical -> require(action.sizeBytes > 0L && action.partition.isNotBlank()) {
                "Invalid create-logical-partition size (${action.sizeBytes}) for ${action.partition}"
            }
            is FastbootAction.ResizeLogical -> require(action.sizeBytes > 0L && action.partition.isNotBlank()) {
                "Invalid resize-logical-partition size (${action.sizeBytes}) for ${action.partition}"
            }
            is FastbootAction.DeleteLogical -> require(action.partition.isNotBlank()) {
                "Missing partition name for delete-logical-partition"
            }
            is FastbootAction.SkippedNotice -> require(!action.reason.startsWith("Blocked", ignoreCase = true)) {
                action.reason
            }
            else -> Unit
        }
    }
}

internal fun handleMiFlashDeleteResult(partition: String, result: Result<String>) {
    if (result.isSuccess) return
    val msg = result.exceptionOrNull()?.message.orEmpty()
    val missingBenign = listOf("not found", "does not exist", "no such", "unknown partition", "failed to find")
        .any { msg.contains(it, ignoreCase = true) }
    if (!missingBenign) {
        result.getOrThrow()
    }
}
