package com.maheshtechnicals.mitoolplus.viewmodel

import android.app.Application
import android.net.Uri
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.CookieManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.maheshtechnicals.mitoolplus.core.FlashPreflight
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.core.displayLabel
import com.maheshtechnicals.mitoolplus.core.MiAssistantClient
import com.maheshtechnicals.mitoolplus.core.MiFlashRomManager
import com.maheshtechnicals.mitoolplus.core.RecoveryRomInspector
import com.maheshtechnicals.mitoolplus.core.RemoteZipExtractor
import com.maheshtechnicals.mitoolplus.core.TgzRomParser
import com.maheshtechnicals.mitoolplus.core.UnifiedRomInspection
import com.maheshtechnicals.mitoolplus.core.XiaomiCommunityClient
import com.maheshtechnicals.mitoolplus.core.XiaomiCookieParser
import com.maheshtechnicals.mitoolplus.core.XiaomiProfileClient
import com.maheshtechnicals.mitoolplus.core.XiaomiUnlockClient
import com.maheshtechnicals.mitoolplus.core.timing.ApplyArmRequest
import com.maheshtechnicals.mitoolplus.core.timing.ApplyArmSession
import com.maheshtechnicals.mitoolplus.core.timing.ApplyArmSnapshot
import com.maheshtechnicals.mitoolplus.core.timing.LiveApplyArmBackend
import com.maheshtechnicals.mitoolplus.core.timing.BurstEngine
import com.maheshtechnicals.mitoolplus.core.timing.LatencyProbe
import com.maheshtechnicals.mitoolplus.core.timing.NtpClock
import com.maheshtechnicals.mitoolplus.core.timing.TriggerPlanner
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.ApplyHistoryRun
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogEntry
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogLevel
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
import com.maheshtechnicals.mitoolplus.data.model.FastbootConnectionTracker
import com.maheshtechnicals.mitoolplus.data.model.FastbootFlashStep
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.data.model.FlashTaskState
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.data.model.MiApplySettings
import com.maheshtechnicals.mitoolplus.data.model.MiAssistantDeviceInfo
import com.maheshtechnicals.mitoolplus.data.model.NtpServerOption
import com.maheshtechnicals.mitoolplus.data.model.RomPackageType
import com.maheshtechnicals.mitoolplus.data.model.SideloadProtocolMode
import com.maheshtechnicals.mitoolplus.data.model.TimingProfile
import com.maheshtechnicals.mitoolplus.data.model.UnlockStepState
import com.maheshtechnicals.mitoolplus.data.repository.ApplyHistoryRepository
import com.maheshtechnicals.mitoolplus.data.repository.SettingsRepository
import com.maheshtechnicals.mitoolplus.ui.theme.AppThemeMode
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootConstants
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.ResponseType
import com.maheshtechnicals.mitoolplus.universal.fastboot.SparseChunkHelper
import com.maheshtechnicals.mitoolplus.universal.script.FlashScriptParser
import com.maheshtechnicals.mitoolplus.universal.script.partitionSlot
import com.maheshtechnicals.mitoolplus.universal.service.FlashForegroundService
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import com.maheshtechnicals.mitoolplus.usb.UsbDeviceManager
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

private const val ACCOUNT_CHANGED_DURING_UNLOCK =
    "The Xiaomi account changed while unlocking. Nothing was erased; start again."

private const val SIDELOAD_NOTIFICATION_TITLE = "Mi Assistant Sideload"

class MiToolViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepo = SettingsRepository(application.applicationContext)
    private val historyRepo = ApplyHistoryRepository.get(application.applicationContext)
    private val usbManager = UsbDeviceManager(application.applicationContext)
    private val remoteZipExtractor = RemoteZipExtractor()
    private val communityClient = XiaomiCommunityClient()
    private val unlockClient = XiaomiUnlockClient()
    private val profileClient = XiaomiProfileClient()
    private val assistantClient = MiAssistantClient()
    private val ntpClock = NtpClock()
    private val latencyProbe = LatencyProbe(application.applicationContext, communityClient)
    private val burstEngine = BurstEngine(ntpClock, communityClient)
    // Process-wide: an armed burst outlives this ViewModel.
    private val armSession = ApplyArmSession.get(application.applicationContext)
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
    private var eraseDecision: CompletableDeferred<Boolean>? = null
    fun resolveAssistantErase(accept: Boolean) { eraseDecision?.complete(accept) }

    private val _communityState = MutableStateFlow(CommunityApplyState())
    val communityState: StateFlow<CommunityApplyState> = _communityState.asStateFlow()

    private val _extractorState = MutableStateFlow(ExtractorState())
    val extractorState: StateFlow<ExtractorState> = _extractorState.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private var flashJob: Job? = null
    @Volatile
    private var flashPaused: Boolean = false
    @Volatile
    private var flashCancelRequested: Boolean = false
    private var flashStopReason: String? = null
    private var selectedRom: SelectedRom? = null
    private var romInspectionJob: Job? = null
    private var sideloadJob: Job? = null
    private var inspectJob: Job? = null
    private var revealTokenJob: Job? = null
    private var extractorJob: Job? = null

    private var currentDeviceId: String = ""

    // Bumped by every sign-in and sign-out, so a network result of an earlier account is never stored or used.
    private var accountGeneration = 0
    private var loginJob: Job? = null
    private var sessionRefreshJob: Job? = null

    init {
        usbManager.register()
        cleanUpFlashLeftovers()
        viewModelScope.launch {
            historyRepo.load()
            val saved = settingsRepo.settingsFlow.first()
            currentDeviceId = saved.deviceId.ifBlank { settingsRepo.ensureDeviceId() }
            _themeMode.value = saved.themeMode
            _account.value = saved.account.copy(deviceId = currentDeviceId)
            if (saved.account.isSignedIn) {
                val effRegion = saved.account.effectiveUnlockRegion
                _unlockState.update {
                    it.copy(
                        currentStep = 1,
                        statusMessage = if (saved.account.hasUnlockServiceSession) {
                            "Persistent session ready (${effRegion.displayName})."
                        } else if (saved.account.hasPassportSession) {
                            "WebView Passport session active (${effRegion.displayName})."
                        } else {
                            "Session restored. Tap Sign In via WebView to link the Unlock API if needed."
                        }
                    )
                }
                if (saved.account.hasPassportSession) {
                    // One after the other: both use the passToken, and Xiaomi may replace it on any use.
                    sessionRefreshJob = launch {
                        if (!saved.account.hasUnlockServiceSession) ensureUnlockServiceSession(silent = true)
                        loadAccountName()
                    }
                }
            }
            launch {
                val connections = FastbootConnectionTracker()
                deviceState.collect { device ->
                    val samePhone = connections.onDevice(device) ?: return@collect
                    if (_unlockState.value.isWorking) return@collect
                    UsbHub.updateCachedMiUnlockToken("") // a bootloader token is only valid for the boot it was read in
                    _unlockState.update { it.forNewConnection(samePhone, _account.value.isSignedIn) }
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
                armSession.logs.collect { appendApplyLogEntry(it.beijingMs, it.level, it.message) }
            }
            launch {
                var previous = ApplyArmSnapshot()
                armSession.state.collect { snapshot ->
                    applyArmSnapshot(previous, snapshot)
                    previous = snapshot
                }
            }
            launch {
                // A token pasted or refreshed while armed is the one the burst sends.
                _communityState.map { it.cookieToken }.distinctUntilChanged().collect { armSession.updateToken(it) }
            }
            armSession.reportInterrupted(historyRepo::recordRun)
            launch {
                // Every new (or lost) ADB connection may be another phone.
                UsbHub.adbDeviceFlow.collect { clearAssistantIdentity() }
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
                    cancelExtractionFromNotification()
                    if (_flashState.value.isRunning) cancelFastbootFlash()
                    if (_assistantState.value.isRunning) cancelSideloadFromNotification()
                }
            }
            launch {
                FlashForegroundService.timeoutRequests.collect {
                    cancelExtractionFromNotification()
                    if (_flashState.value.isRunning) {
                        // The write in progress still finishes; the flash job reports the outcome.
                        flashStopReason = "Foreground service time limit reached."
                        cancelFastbootFlash()
                    }
                    if (_assistantState.value.isRunning) {
                        cancelAssistantSideload()
                        // The sideload job clears isRunning once the USB transfer has really stopped.
                        _assistantState.update {
                            it.copy(errorMessage = "Foreground service time limit reached — sideload stopped safely.")
                        }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        flashJob?.cancel()
        sideloadJob?.cancel()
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
        // A manual scan re-handshakes the device, which would cut off whatever is using it now (audit E02).
        if (UsbHub.isBusy.value) {
            _snackbarMessage.value = "Busy: ${UsbHub.busyReason.value ?: "another operation is running"}"
            return
        }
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
            // Never reboot the phone while a transfer owns it (audit A10). A phone in Mi-Assistant mode is an ADB device,
            // so it takes the recovery "reboot:" service; the fastboot command could only fail there.
            val assistant = deviceState.value.mode == ConnectionMode.MI_ASSISTANT
            val result = UsbHub.runExclusive("Reboot") {
                if (assistant) {
                    usbManager.runMiAssistantCommand("reboot:$target").getOrThrow()
                    "Reboot command sent"
                } else {
                    usbManager.rebootDevice(target).getOrThrow()
                }
            }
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
        val previous = _account.value
        val session = previous.afterSignIn(
            userId = auth.userId,
            passToken = auth.passToken,
            communityToken = auth.communityToken,
            passportDeviceId = auth.deviceId,
            unlockServiceToken = auth.unlockServiceToken,
            deviceId = currentDeviceId
        )
        val resolvedName = session.userId
        val resolvedPassportDeviceId = session.passportDeviceId
        val cleanCommunity = session.communityToken
        val cleanPass = session.passToken
        val maskedName = XiaomiCookieParser.maskUserId(resolvedName)
        val capturedCommunity = !auth.communityToken.isNullOrBlank()

        val generation = ++accountGeneration
        loginJob?.cancel()
        sessionRefreshJob?.cancel()
        // The previous account's Mi Apply token (and a burst armed with it) must not carry over.
        if (previous.isDifferentAccount(resolvedName)) {
            forgetCommunityToken()
            clearUnlockWait()
        }
        _account.value = session

        _unlockState.update {
            it.copy(
                currentStep = 1,
                isCheckingAuth = cleanPass.isNotBlank(),
                waitHoursRemaining = null,
                errorMessage = null,
                isUnlockedSuccess = false,
                deviceWillWipe = null,
                serverNotice = null,
                statusMessage = if (cleanPass.isNotBlank()) {
                    "WebView sign-in succeeded. Auto-linking Unlock API & server region..."
                } else {
                    "Signed in. Connect device in Fastboot mode."
                }
            )
        }
        appendUnlockLog("WebView SSO completed for $maskedName (passToken=${cleanPass.isNotBlank()}, community=${cleanCommunity.isNotBlank()}).")

        if (cleanCommunity.isNotBlank()) {
            _communityState.update {
                it.copy(
                    cookieToken = cleanCommunity,
                    accountState = AccountApplyState.NotChecked,
                    errorMessage = null,
                    lastResultTitle = "Xiaomi Account Connected",
                    lastResultDetail = "Unlock token ${if (capturedCommunity) "auto-captured" else "kept"} (${XiaomiCookieParser.maskTokenPreview(cleanCommunity)}). Ready to check status or arm burst."
                )
            }
            appendApplyLog(
                ApplyLogLevel.SUCCESS,
                "WebView SSO succeeded ($maskedName); community token ${if (capturedCommunity) "captured" else "kept"}."
            )
            _snackbarMessage.value = "Signed in to Xiaomi Account"
        } else {
            val note = "Signed in, but Xiaomi issued no Mi Apply community token for this account " +
                "(common for China-region accounts). Unlock & Flash work normally; for Mi Apply tap Paste and import new_bbs_serviceToken."
            _communityState.update {
                it.copy(lastResultTitle = "Mi Apply token not issued", lastResultDetail = note)
            }
            appendApplyLog(ApplyLogLevel.WARNING, note)
            _snackbarMessage.value = "Signed in. Mi Apply token wasn't issued for this account — use Paste in Mi Apply."
        }

        loginJob = viewModelScope.launch {
            settingsRepo.saveAccountSession(session)
            if (cleanPass.isNotBlank()) {
                val detected = unlockClient.detectAccountRegion(cleanPass, resolvedName, resolvedPassportDeviceId)
                if (generation != accountGeneration) return@launch
                if (detected != null) {
                    _account.update { it.copy(detectedRegion = detected) }
                    appendUnlockLog("Auto-detected account Data Center Zone: ${detected.displayName}.")
                }
                val svcResult = unlockClient.exchangeServiceSession(cleanPass, resolvedName, resolvedPassportDeviceId)
                if (generation != accountGeneration) return@launch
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
                                statusMessage = "Signed in. Unlock session will retry on demand."
                            )
                        }
                    }
                )
                loadAccountName()
                if (generation != accountGeneration) return@launch
            } else {
                _unlockState.update { it.copy(isCheckingAuth = false) }
            }
            // Not when the token was cleared while the Unlock session was being linked.
            if (cleanCommunity.isNotBlank() && _communityState.value.cookieToken.isNotBlank()) {
                checkCommunityStatus()
            }
        }
    }

    fun refreshUnlockSession() {
        sessionRefreshJob?.cancel()
        sessionRefreshJob = viewModelScope.launch {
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
        val generation = accountGeneration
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
        if (generation != accountGeneration) return null
        if (detected != null && acc.detectedRegion == null) {
            _account.update { it.copy(detectedRegion = detected) }
        }

        val result = unlockClient.exchangeServiceSession(acc.passToken, acc.userId, devId)
        // Signed out or signed in again while waiting: this ticket belongs to the old account.
        if (generation != accountGeneration) return null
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

    private suspend fun dropUnlockTicket() {
        _account.update { it.copy(unlockServiceToken = "", unlockSsecurity = "", unlockCookiesJson = "") }
        settingsRepo.clearUnlockTicket()
    }

    private fun forgetCommunityToken() {
        cancelArmedAutoSubmit()
        revealTokenJob?.cancel()
        _communityState.update {
            it.copy(
                cookieToken = "",
                revealedToken = null,
                accountState = AccountApplyState.NotChecked,
                runState = ApplyRunState.Idle,
                isApproved = false,
                isArmed = false,
                armedCountdown = "",
                errorMessage = null,
                lastResultTitle = "No request submitted yet",
                lastResultDetail = "Quota resets daily at 00:00 Beijing Time (UTC+8)"
            )
        }
    }

    /** Removes only the Mi Apply token; the Xiaomi account and its unlock session stay signed in. */
    fun clearCommunityToken() {
        forgetCommunityToken()
        _account.update { it.copy(communityToken = "") }
        runCatching {
            val cookies = CookieManager.getInstance()
            XiaomiCookieParser.expireCookies(
                names = listOf("new_bbs_serviceToken"),
                getCookie = { cookies.getCookie(it) },
                setCookie = { url, value -> cookies.setCookie(url, value) }
            )
            cookies.flush()
        }
        viewModelScope.launch { settingsRepo.saveCommunityToken("") }
        appendApplyLog(ApplyLogLevel.INFO, "Community token removed.")
        _snackbarMessage.value = "Mi Apply token cleared"
    }

    /**
     * Fills in the account's name so the screens need not show its numeric ID. Best effort: without it they say
     * "Xiaomi User".
     */
    private suspend fun loadAccountName() {
        val account = _account.value
        if (!account.isSignedIn || !account.hasPassportSession || account.nickname.isNotBlank()) return
        val generation = accountGeneration
        profileClient.fetchNickname(
            passToken = account.passToken,
            userId = account.userId,
            deviceId = account.passportDeviceId.ifBlank { currentDeviceId },
            onPassTokenRotated = { rotated ->
                if (generation == accountGeneration) {
                    _account.update { it.copy(passToken = rotated) }
                    settingsRepo.saveAccountSession(_account.value)
                }
            }
        ).onSuccess { name ->
            if (generation != accountGeneration) return
            _account.update { it.copy(nickname = name) }
            settingsRepo.saveAccountSession(_account.value)
        }.onFailure { UniLogger.log("[MiUnlock] Account name not available: ${it.message}") }
    }

    fun signOutMiAccount() {
        // The pipeline ends in a data wipe; signing out must not look like it stopped that.
        if (_unlockState.value.isWorking) {
            _snackbarMessage.value = "Wait for the bootloader unlock to finish before signing out."
            return
        }
        accountGeneration++
        loginJob?.cancel()
        sessionRefreshJob?.cancel()
        forgetCommunityToken()
        clearUnlockWait()
        _account.value = MiAccountSession(deviceId = currentDeviceId, region = _account.value.region)
        _unlockState.value = UnlockStepState()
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
                val generation = accountGeneration
                _unlockState.update {
                    it.copy(
                        currentStep = 2,
                        isWorking = true,
                        activeStageLabel = "Checking Fastboot device...",
                        waitHoursRemaining = null,
                        errorMessage = null,
                        isUnlockedSuccess = false,
                        statusMessage = "Checking the connected phone..."
                    )
                }
                appendUnlockLog("Starting end-to-end bootloader unlock pipeline...")

                // Step 2: the device comes first, so nothing is sent to Xiaomi for a phone that cannot be unlocked.
                var currentDevice = deviceState.value
                if (currentDevice.mode != ConnectionMode.FASTBOOT || currentDevice.unlockProduct == null) {
                    _unlockState.update {
                        it.copy(activeStageLabel = "Scanning USB OTG for Fastboot device...")
                    }
                    currentDevice = usbManager.scanDevicesAndInspect()
                }
                if (currentDevice.mode == ConnectionMode.FASTBOOT && currentDevice.bootloaderUnlocked == true) {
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
                val blocker = currentDevice.unlockBlocker()
                if (blocker != null) {
                    stopUnlockPipeline(blocker)
                    return@runExclusive
                }
                val product = currentDevice.unlockProduct.orEmpty()

                _unlockState.update {
                    it.copy(
                        activeStageLabel = "Checking Xiaomi Unlock session...",
                        statusMessage = "Validating persistent Xiaomi WebView Unlock session..."
                    )
                }
                var session = ensureUnlockServiceSession(forceRefresh = false, silent = false)
                if (session == null) {
                    stopUnlockPipeline(ACCOUNT_CHANGED_DURING_UNLOCK.takeIf { generation != accountGeneration })
                    return@runExclusive
                }

                val baseUrl = _account.value.effectiveUnlockRegion.unlockBaseUrl
                appendUnlockLog("Target device: $product (Serial: ${currentDevice.serialNumber}) -> $baseUrl")

                // Step 3A: Request Nonce #1 & check device clear / wipe notice (with automatic 401 session refresh retry)
                _unlockState.update {
                    it.copy(
                        activeStageLabel = "Querying Xiaomi server & wipe policy...",
                        statusMessage = "Requesting nonce & unlock policy from ${_account.value.effectiveUnlockRegion.host}..."
                    )
                }
                var nonce1Res = unlockClient.fetchNonce(baseUrl, session)
                if (nonce1Res.exceptionOrNull() is XiaomiUnlockClient.UnauthorizedSessionException) {
                    dropUnlockTicket()
                    val refreshed = ensureUnlockServiceSession(forceRefresh = true, silent = false)
                    if (refreshed == null) {
                        stopUnlockPipeline() // keeps the "please Re-Sign In" message of the failed refresh
                        return@runExclusive
                    }
                    session = refreshed
                    nonce1Res = unlockClient.fetchNonce(baseUrl, session)
                }
                val nonce1 = nonce1Res.getOrElse { err ->
                    failUnlockRequest("Nonce #1", err, "Failed to fetch Xiaomi unlock nonce")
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
                        failUnlockRequest("Device clear", err, "Device clear policy check failed")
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
                appendUnlockLog("Read Fastboot unlock token (${deviceToken.length} chars).")

                // Step 3C: Fresh single-use Nonce #2 & /api/v3/ahaUnlock
                _unlockState.update {
                    it.copy(
                        activeStageLabel = "Requesting signed unlock certificate...",
                        statusMessage = "Submitting signed device token to Xiaomi Unlock Server..."
                    )
                }
                val nonce2 = unlockClient.fetchNonce(baseUrl, session).getOrElse { err ->
                    failUnlockRequest("Nonce #2", err, "Failed to fetch second unlock nonce")
                    return@runExclusive
                }

                if (generation != accountGeneration) {
                    stopUnlockPipeline(ACCOUNT_CHANGED_DURING_UNLOCK)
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
                    failUnlockRequest("ahaUnlock", err, "Unlock server request failed")
                    return@runExclusive
                }

                if (!ahaRes.success) {
                    ahaRes.waitHours?.takeIf { it > 0 }?.let(::startUnlockWait)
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
                // Last check before the wipe: the certificate must still be for the signed-in account.
                if (generation != accountGeneration) {
                    stopUnlockPipeline(ACCOUNT_CHANGED_DURING_UNLOCK)
                    return@runExclusive
                }
                val unlockExec = usbManager.stageAndUnlockBootloader(ahaRes.encryptDataHex)
                unlockExec.fold(
                    onSuccess = { msg ->
                        appendUnlockLog("Bootloader UNLOCKED: $msg")
                        clearUnlockWait()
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

    /** Ends the unlock pipeline with [message]; null keeps the message that is already shown. */
    private fun stopUnlockPipeline(message: String? = null) {
        if (message != null) appendUnlockLog(message)
        _unlockState.update {
            it.copy(isWorking = false, activeStageLabel = "", errorMessage = message ?: it.errorMessage)
        }
    }

    /** A rejected service ticket is thrown away, so the next attempt asks Xiaomi for a new one. */
    private suspend fun failUnlockRequest(step: String, error: Throwable, fallback: String) {
        val message = if (error is XiaomiUnlockClient.UnauthorizedSessionException) {
            dropUnlockTicket()
            "Xiaomi rejected the Unlock session (${error.message}). Tap Verify Ticket or Re-Sign In, then try again."
        } else {
            error.message ?: fallback
        }
        appendUnlockLog("$step error: $message")
        _unlockState.update { it.copy(isWorking = false, activeStageLabel = "", errorMessage = message) }
    }

    // ---- Mi Flash ----

    /** The inspected package together with the document it was read from: one can never be flashed as the other. */
    private data class SelectedRom(val uri: Uri, val inspection: UnifiedRomInspection)

    /** The phone that passed the pre-flash checks. */
    private data class FlashTarget(val serial: String, val product: String)

    /** Thrown between two steps after Cancel, never while the phone is being written. */
    private class FlashStopped(val partlyWritten: Boolean, message: String) : Exception(message)

    /** Rebuilds the step list, validity and status banner for the current mode and partition. */
    private fun applyFlashPlan() {
        val inspection = selectedRom?.inspection ?: return
        if (inspection.isRecoveryOta) return
        val state = _flashState.value
        val actions = MiFlashRomManager.resolveActions(inspection, state.flashMode, state.singlePartitionName)
        val problem = MiFlashRomManager.planProblem(inspection, actions, state.flashMode, state.singlePartitionName)
        val flashes = actions.filterIsInstance<FastbootAction.Flash>()
        val totalBytes = flashes.sumOf { it.sizeBytes }
        val ready = buildString {
            append("Ready (${inspection.packageType.label}): ${actions.size} step(s)")
            if (inspection.targetProductCodename.isNotBlank()) append(" • Device: ${inspection.targetProductCodename}")
            if (totalBytes > 0L) append(" • ${FormatUtils.formatBytes(totalBytes)}")
        }
        _flashState.update {
            it.copy(
                romValid = problem == null,
                errorMessage = problem,
                statusMessage = problem ?: ready,
                detectedSteps = flashes.map { step -> FastbootFlashStep(step.partition, step.imageFileName) },
                plannedActions = actions,
                totalPartitions = actions.size,
                totalRomBytes = totalBytes,
                currentPartition = "",
                completedPartitions = 0,
                progress = 0f,
                isComplete = false
            )
        }
    }

    fun selectFastbootRom(uri: Uri, displayName: String, isTreeUri: Boolean = false) {
        if (_flashState.value.isRunning) {
            _snackbarMessage.value = "A flash is running. Pick another ROM after it ends."
            return
        }
        // A slower, earlier inspection must never overwrite this selection.
        romInspectionJob?.cancel()
        selectedRom = null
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
                totalPartitions = 0,
                completedPartitions = 0,
                totalRomBytes = 0L,
                currentPartition = "",
                progress = 0f,
                activityEvents = emptyList(),
                statusMessage = if (isTreeUri) "Scanning extracted Fastboot ROM folder..." else "Inspecting Xiaomi ROM package...",
                errorMessage = null,
                isComplete = false
            )
        }
        romInspectionJob = viewModelScope.launch {
            val resolver = getApplication<Application>().contentResolver
            // withContext throws if this job was cancelled meanwhile, so a stale result is never applied.
            val inspectionResult = withContext(Dispatchers.IO) {
                runCatching {
                    MiFlashRomManager.inspectUri(resolver, uri, displayName, isTreeUri, isCancelled = { !isActive })
                }
            }
            inspectionResult.fold(
                onSuccess = { inspection ->
                    selectedRom = SelectedRom(uri, inspection)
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
                    } else {
                        val isSingle = inspection.packageType == RomPackageType.SINGLE_IMAGE
                        _flashState.update {
                            it.copy(
                                isInspecting = false,
                                romType = inspection.packageType,
                                targetProductCodename = inspection.targetProductCodename,
                                antiRollbackRequired = inspection.antiRollbackRequired,
                                detectedScripts = inspection.scripts.keys.sorted(),
                                singlePartitionName = if (isSingle) inspection.defaultSinglePartition else it.singlePartitionName,
                                autoReboot = !isSingle
                            )
                        }
                        applyFlashPlan()
                    }
                },
                onFailure = { err ->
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
        if (_flashState.value.isRunning) return
        _flashState.update { it.copy(flashMode = mode) }
        applyFlashPlan()
    }

    fun setAutoReboot(enabled: Boolean) {
        _flashState.update { it.copy(autoReboot = enabled) }
    }

    fun setSinglePartitionName(name: String) {
        if (_flashState.value.isRunning) return
        _flashState.update { it.copy(singlePartitionName = name) }
        applyFlashPlan()
    }

    fun startFastbootFlash() {
        val state = _flashState.value
        if (state.isRunning) return
        val rom = selectedRom
        if (state.isInspecting || rom == null) {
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
        val inspection = rom.inspection
        // Immediate codename check. Anti-rollback and mode are read live from the phone before anything is written.
        FlashPreflight.blockReason(inspection.targetProductCodename, "", dev.codename, "", relocks = false)?.let { reason ->
            _flashState.update { it.copy(errorMessage = reason) }
            return
        }
        if (UsbHub.isBusy.value) {
            _flashState.update {
                it.copy(errorMessage = "Another USB operation is running (${UsbHub.busyReason.value ?: "busy"}).")
            }
            return
        }
        val app = getApplication<Application>()
        val opTitle = if (inspection.packageType == RomPackageType.SINGLE_IMAGE) {
            "Flash ${state.singlePartitionName.trim()}"
        } else {
            "Mi Flash (${state.flashMode.title})"
        }

        flashPaused = false
        flashCancelRequested = false
        flashStopReason = null
        // Marked running before anything suspends, so a second tap or a ROM pick cannot slip in.
        _flashState.update {
            it.copy(
                isRunning = true,
                isPaused = false,
                errorMessage = null,
                isComplete = false,
                completedPartitions = 0,
                progress = 0f,
                currentPartition = "",
                statusMessage = "Checking the phone & preparing the ROM...",
                activityEvents = listOf("Connected: ${dev.codename} (${dev.serialNumber}) • Source: ${inspection.packageType.label}")
            )
        }
        flashJob = viewModelScope.launch {
            try {
                UsbHub.runExclusive(opTitle) {
                    FlashForegroundService.start(app, opTitle, "Preparing ROM stream...", 0)
                    try {
                        withContext(Dispatchers.IO) { runMiFlash(rom, state, opTitle) }
                    } finally {
                        // Also when the ViewModel is cleared mid-flash (audit B-22).
                        FlashForegroundService.stop(app)
                    }
                }.fold(
                    onSuccess = { message ->
                        val count = _flashState.value.totalPartitions
                        _flashState.update {
                            it.copy(
                                isRunning = false,
                                isComplete = true,
                                completedPartitions = count,
                                progress = 1f,
                                currentPartition = "Complete",
                                statusMessage = message,
                                activityEvents = it.activityEvents + "All $count Fastboot step(s) completed."
                            )
                        }
                    },
                    onFailure = { err ->
                        val message = err.message ?: "Fastboot flashing failed"
                        val harmless = err is FlashStopped && !err.partlyWritten
                        _flashState.update {
                            it.copy(
                                isRunning = false,
                                errorMessage = if (harmless) null else message,
                                statusMessage = message,
                                activityEvents = it.activityEvents + message
                            )
                        }
                    }
                )
            } finally {
                _flashState.update { it.copy(isRunning = false, isPaused = false) }
            }
        }
    }

    /** Checks the phone, stages the images, then runs the plan. @return the success message. */
    private suspend fun runMiFlash(rom: SelectedRom, state: FlashTaskState, opTitle: String): String {
        val app = getApplication<Application>()
        val inspection = rom.inspection
        val fullRom = inspection.packageType != RomPackageType.SINGLE_IMAGE
        val relocks = fullRom && state.flashMode == FlashMode.CLEAN_ALL_AND_LOCK
        val job = currentCoroutineContext().job
        fun stopRequested() = flashCancelRequested || !job.isActive
        var writtenSteps = 0
        fun stopped() = FlashStopped(
            partlyWritten = writtenSteps > 0,
            message = flashStopReason?.let { "$it " }.orEmpty() + if (writtenSteps == 0) {
                "Flashing cancelled. Nothing was written."
            } else {
                "Flashing cancelled after $writtenSteps step(s). The phone is only partly flashed: run the whole flash again before rebooting it."
            }
        )

        val target = verifyMiFlashTarget(inspection, relocks, fullRom)

        // A failed getvar must not be read as "not A/B" (audit B-08).
        val isAbDevice = if (fullRom) readAbLayout() else null
        val actions = MiFlashRomManager.resolveActions(inspection, state.flashMode, state.singlePartitionName, isAbDevice)
            .let { raw ->
                if (state.autoReboot) raw
                else raw.filterNot { it is FastbootAction.RebootTarget && it.target.isBlank() }
            }
        validateMiFlashActions(actions)
        if (fullRom && isAbDevice == null) {
            check(actions.none { it.namesSlot() }) {
                "Could not read whether the phone has A/B slots, and this ROM depends on it. Nothing was written. Replug the phone and try again."
            }
        }
        val maxDownloadSize = usbManager.getMaxDownloadSizeBytes()
        _flashState.update {
            it.copy(
                totalPartitions = actions.size,
                activityEvents = it.activityEvents + "Fastboot max-download-size=${FormatUtils.formatBytes(maxDownloadSize)}, A/B=${isAbDevice ?: "n/a"} (${actions.size} actions)"
            )
        }

        val neededImages = actions.mapNotNullTo(LinkedHashSet<String>()) { it.imageName() }
        val stageDir = File(app.noBackupFilesDir, MIFLASH_STAGE_DIR)
        stageDir.deleteRecursively()
        try {
            val staged = if (inspection.packageType == RomPackageType.TGZ_FASTBOOT ||
                inspection.packageType == RomPackageType.ZIP_FASTBOOT
            ) {
                try {
                    stageMiFlashImages(rom, neededImages, stageDir, ::stopRequested)
                } catch (e: Exception) {
                    if (stopRequested()) throw stopped()
                    throw e
                }
            } else {
                emptyMap()
            }
            // Every image must be complete before the first write (audit B-10).
            requireImagesReady(inspection, neededImages, staged)

            val baseOffset = if (staged.isNotEmpty()) 0.25f else 0f
            actions.forEachIndexed { idx, action ->
                // Pause and Cancel act only between steps: a running write is never cut (audit B-03).
                if (flashPaused && !stopRequested()) {
                    _flashState.update { it.copy(statusMessage = "Flashing paused between steps.") }
                }
                while (flashPaused && !stopRequested()) delay(150L)
                if (stopRequested()) throw stopped()

                fun updateStepProgress(stepFraction: Float) {
                    val overall = baseOffset + (1f - baseOffset) * ((idx + stepFraction) / actions.size.coerceAtLeast(1).toFloat())
                    val clamped = overall.coerceIn(0f, 1f)
                    _flashState.update { it.copy(progress = clamped) }
                    FlashForegroundService.update(
                        app,
                        opTitle,
                        "${_flashState.value.currentPartition} (${(clamped * 100f).toInt()}%)",
                        (clamped * 100f).toInt()
                    )
                }

                if (action is FastbootAction.SkippedNotice) {
                    _flashState.update {
                        it.copy(completedPartitions = idx, activityEvents = it.activityEvents + "Note: ${action.reason}")
                    }
                } else {
                    // The phone may have been swapped while extracting, paused or rebooting (audit B-18).
                    requireSameTarget(target)
                    // Not even a cleared ViewModel cuts a command the phone is already executing.
                    withContext(NonCancellable) {
                        runMiFlashAction(action, idx, actions, inspection, staged, ::updateStepProgress)
                    }
                    if (action !is FastbootAction.RebootTarget) writtenSteps++
                }
                updateStepProgress(1f)
            }

            if (state.autoReboot && actions.none { it is FastbootAction.RebootTarget && it.target.isBlank() }) {
                if (stopRequested()) return "All steps had already run when Cancel was pressed. The phone was not rebooted."
                _flashState.update {
                    it.copy(
                        currentPartition = "Rebooting",
                        statusMessage = "Rebooting target device to system...",
                        activityEvents = it.activityEvents + "reboot"
                    )
                }
                usbManager.rebootDevice("")
            }
            return if (fullRom) "ROM flashing completed successfully (${state.flashMode.title})."
            else "Flashed ${state.singlePartitionName.trim()} successfully."
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private suspend fun runMiFlashAction(
        action: FastbootAction,
        step: Int,
        actions: List<FastbootAction>,
        inspection: UnifiedRomInspection,
        staged: Map<String, File>,
        onProgress: (Float) -> Unit
    ) {
        val resolver = getApplication<Application>().contentResolver
        fun announce(partition: String, status: String) {
            _flashState.update {
                it.copy(
                    currentPartition = partition,
                    completedPartitions = step,
                    statusMessage = if (flashCancelRequested) it.statusMessage else status,
                    activityEvents = it.activityEvents + action.displayLabel()
                )
            }
        }
        fun openImage(name: String): () -> InputStream? = {
            staged[name]?.inputStream() ?: inspection.imageDocumentUris[name]?.let { resolver.openInputStream(it) }
        }

        when (action) {
            is FastbootAction.Flash -> {
                announce(action.partition, "Flashing ${action.partition}...")
                val size = staged[action.imageFileName]?.length() ?: action.sizeBytes
                val open = openImage(action.imageFileName)
                var partition = action.partition
                // FastbootD neither resolves slots nor grows logical partitions by itself (audit B-19).
                if (isUserspaceFastboot()) {
                    partition = slotTarget(partition)
                    if (usbManager.getFastbootVar("is-logical:$partition").trim().equals("yes", ignoreCase = true)) {
                        val expanded = (open() ?: error("Unable to open ${action.imageFileName}")).use {
                            SparseChunkHelper.computeTargetPartitionSize(it, size)
                        }
                        usbManager.executeFastbootRawCommand("resize-logical-partition:$partition:$expanded").getOrThrow()
                    }
                }
                // Splits by the limit of the device as it is now: bootloader and FastbootD differ (audit B-07).
                usbManager.flashPartitionChunked(
                    partition = partition,
                    totalBytes = size,
                    openStream = FlashScriptParser.wrapStreamWithAvbPatch(open, action.disableVerity, action.disableVerification),
                    onProgress = onProgress,
                    onInfo = { info -> if (!flashCancelRequested) _flashState.update { it.copy(statusMessage = info) } }
                ).getOrThrow()
                // Free the staged copy once no later step needs it (A/B scripts flash both _a and _b).
                if (actions.drop(step + 1).none { it.imageName() == action.imageFileName }) staged[action.imageFileName]?.delete()
            }

            is FastbootAction.Erase -> {
                announce("erase ${action.partition}", "Erasing ${action.partition}...")
                val partition = if (isUserspaceFastboot()) slotTarget(action.partition) else action.partition
                usbManager.executeErasePartition(partition).getOrThrow()
            }

            is FastbootAction.SetActiveSlot -> {
                announce("slot ${action.slot}", "Setting active slot '${action.slot}'...")
                usbManager.executeSetActiveSlot(action.slot).getOrThrow()
            }

            is FastbootAction.OemCommand -> {
                announce(action.displayLabel(), "Running fastboot ${action.displayLabel()}...")
                // `flashing lock` is its own command; sent as `oem flashing lock` the bootloader rejects it.
                if (TgzRomParser.isFlashingCommand(action.command)) {
                    usbManager.executeFastbootRawCommand(action.command.trim()).getOrThrow()
                } else {
                    usbManager.executeOemCommand(action.command).getOrThrow()
                }
            }

            is FastbootAction.RebootTarget -> {
                announce(action.summaryLabel(), "Executing ${action.summaryLabel()}...")
                rebootAndWait(action.target)
            }

            is FastbootAction.DeleteLogical -> {
                announce("delete-logical ${action.partition}", "Deleting logical partition ${action.partition}...")
                val result = usbManager.executeFastbootRawCommand("delete-logical-partition:${action.partition}")
                handleMiFlashDeleteResult(action.partition, result)
            }

            is FastbootAction.CreateLogical -> {
                announce("create-logical ${action.partition}", "Creating logical partition ${action.partition}...")
                usbManager.executeFastbootRawCommand("create-logical-partition:${action.partition}:${action.sizeBytes}").getOrThrow()
            }

            is FastbootAction.ResizeLogical -> {
                announce("resize-logical ${action.partition}", "Resizing logical partition ${action.partition}...")
                val partition = if (isUserspaceFastboot()) slotTarget(action.partition) else action.partition
                usbManager.executeFastbootRawCommand("resize-logical-partition:$partition:${action.sizeBytes}").getOrThrow()
            }

            is FastbootAction.WipeSuper -> {
                announce("wipe-super", "Wiping super dynamic partition...")
                // `update-super` exists only in FastbootD (AOSP UpdateSuperTask): the image is uploaded, not flashed.
                val fromBootloader = !isUserspaceFastboot()
                if (fromBootloader) rebootAndWait("fastboot")
                val superName = usbManager.getFastbootVar("super-partition-name").trim().ifBlank { "super" }
                val fb = usbManager.getActiveFastbootDevice() ?: error("The phone disconnected before the super wipe.")
                val size = staged[action.imageFileName]?.length() ?: action.sizeBytes
                val stream = openImage(action.imageFileName)() ?: error("Cannot open ${action.imageFileName}")
                val upload = stream.use {
                    fb.downloadData(it, size) { sent, total -> onProgress(sent.toFloat() / total.coerceAtLeast(1L).toFloat()) }
                }
                check(upload.isSuccess) { "Could not upload the super layout: ${upload.payload}" }
                usbManager.executeFastbootRawCommand("update-super:$superName:wipe").getOrThrow()
                // The script carries on where it was: its next flashes may be bootloader partitions.
                if (fromBootloader && actions.getOrNull(step + 1) !is FastbootAction.RebootTarget) rebootAndWait("bootloader")
            }

            FastbootAction.SnapshotCancel -> {
                announce("snapshot-update", "Cancelling pending virtual A/B snapshot...")
                usbManager.executeFastbootRawCommand("snapshot-update:cancel")
            }

            is FastbootAction.SkippedNotice -> Unit
        }
    }

    private suspend fun rebootAndWait(target: String) {
        usbManager.rebootDevice(target).getOrThrow()
        val userspace = target.equals("fastboot", ignoreCase = true)
        if (!userspace && !target.equals("bootloader", ignoreCase = true)) return
        if (!flashCancelRequested) {
            _flashState.update {
                it.copy(statusMessage = if (userspace) "Waiting for FastbootD reconnection..." else "Waiting for Bootloader reconnection...")
            }
        }
        usbManager.waitForFastbootTransition(expectUserspace = userspace, timeoutMs = 45_000L)
            ?: error("Timed out waiting for USB OTG reconnection after reboot-$target")
    }

    /** Codename, FastbootD and anti-rollback checks against the phone as it answers right now. */
    private suspend fun verifyMiFlashTarget(
        inspection: UnifiedRomInspection,
        relocks: Boolean,
        fullRom: Boolean
    ): FlashTarget {
        val fb = usbManager.getActiveFastbootDevice() ?: error("The phone is no longer connected in Fastboot mode.")
        val product = fb.getVariable("product").orEmpty().trim().ifBlank { deviceState.value.codename }
        val fastbootd = fullRom && fb.getVariable("is-userspace").orEmpty().trim().equals("yes", ignoreCase = true)
        var arb = ""
        if (inspection.antiRollbackRequired.isNotBlank() || relocks) {
            var answer = fb.sendCommand("getvar:anti", FastbootConstants.FAST_QUERY_TIMEOUT_MS)
            if (answer.type != ResponseType.OKAY && answer.type != ResponseType.FAIL) {
                answer = fb.sendCommand("getvar:anti", FastbootConstants.FAST_QUERY_TIMEOUT_MS)
            }
            arb = FlashPreflight.deviceArbFrom(
                answered = answer.type == ResponseType.OKAY || answer.type == ResponseType.FAIL,
                value = if (answer.isSuccess) answer.payload else "",
                relocks = relocks
            )
        }
        FlashPreflight.blockReason(
            inspection.targetProductCodename, inspection.antiRollbackRequired, product, arb, relocks, fastbootd
        )?.let { error(it) }
        return FlashTarget(readSerial(fb), product)
    }

    private suspend fun requireSameTarget(target: FlashTarget) {
        val fb = usbManager.getActiveFastbootDevice() ?: error("The phone disconnected. Reconnect it and start again.")
        val product = fb.getVariable("product").orEmpty().trim()
        check(FlashPreflight.isSameTarget(target.serial, target.product, readSerial(fb), product)) {
            "A different phone is connected now. Flashing stopped before writing to it."
        }
    }

    private suspend fun readSerial(fb: FastbootDevice): String =
        fb.getVariable("serialno").orEmpty().trim().ifBlank { fb.serialNumber }

    /** True, false, or null when the phone would not say whether it has A/B slots. */
    private suspend fun readAbLayout(): Boolean? {
        val count = usbManager.getFastbootVar("slot-count").trim().toIntOrNull()
            ?: usbManager.getFastbootVar("slot-count").trim().toIntOrNull()
        if (count != null) return count >= 2
        return when (usbManager.getFastbootVar("has-slot:boot").trim().lowercase()) {
            "yes" -> true
            "no" -> false
            else -> null
        }
    }

    private suspend fun isUserspaceFastboot(): Boolean =
        usbManager.getFastbootVar("is-userspace").trim().equals("yes", ignoreCase = true)

    /** What PC fastboot does in FastbootD: an unsuffixed slotted partition means the current slot. */
    private suspend fun slotTarget(partition: String): String {
        if (partitionSlot(partition) != null ||
            !usbManager.getFastbootVar("has-slot:$partition").trim().equals("yes", ignoreCase = true)
        ) return partition
        val slot = usbManager.getFastbootVar("current-slot").trim().removePrefix("_").lowercase()
        check(slot == "a" || slot == "b") { "Could not read the active slot for $partition." }
        return "${partition}_$slot"
    }

    private fun FastbootAction.imageName(): String? = when (this) {
        is FastbootAction.Flash -> imageFileName
        is FastbootAction.WipeSuper -> imageFileName
        else -> null
    }

    private fun FastbootAction.namesSlot(): Boolean = when (this) {
        is FastbootAction.SetActiveSlot -> true
        is FastbootAction.Flash -> partitionSlot(partition) != null
        is FastbootAction.Erase -> partitionSlot(partition) != null
        else -> false
    }

    private fun stageMiFlashImages(
        rom: SelectedRom,
        neededImages: Set<String>,
        stageDir: File,
        isCancelled: () -> Boolean
    ): Map<String, File> {
        val inspection = rom.inspection
        stageDir.mkdirs()
        val neededBytes = neededImages.sumOf { inspection.imageEntries[it] ?: 0L }
        reserveStagingSpace(stageDir, neededBytes)
        _flashState.update {
            it.copy(
                currentPartition = "Extracting",
                statusMessage = if (flashCancelRequested) it.statusMessage else "Streaming archive images safely to scratch storage...",
                activityEvents = it.activityEvents + "Staging ${neededImages.size} partition image(s)..."
            )
        }

        val total = neededBytes.coerceAtLeast(1L).toFloat()
        var finishedBytes = 0L
        var lastName = ""
        var lastWritten = 0L
        var shownStep = -1
        val onFile: (String, Long, Long) -> Unit = { name, written, _ ->
            if (name != lastName) {
                finishedBytes += lastWritten
                lastName = name
            }
            lastWritten = written
            val fraction = ((finishedBytes + written) / total).coerceIn(0f, 1f)
            val step = (fraction * 400).toInt()
            if (step != shownStep) {
                shownStep = step
                _flashState.update {
                    it.copy(currentPartition = "Staging ${name.substringAfterLast('/')}", progress = fraction * 0.25f)
                }
            }
        }
        val stream = getApplication<Application>().contentResolver.openInputStream(rom.uri)
            ?: error("Could not reopen Fastboot ROM archive")
        return stream.use {
            if (inspection.packageType == RomPackageType.ZIP_FASTBOOT) {
                MiFlashRomManager.extractZipSelectedToDirectory(it, neededImages, stageDir, isCancelled, onFile)
            } else {
                TgzRomParser.extractSelectedToDirectory(it, neededImages, stageDir, isCancelled, onFile)
            }
        }
    }

    /** Staging lives in non-purgeable storage; the space is checked and reserved before extraction starts. */
    private fun reserveStagingSpace(dir: File, neededBytes: Long) {
        if (neededBytes <= 0L) return
        val storage = getApplication<Application>().getSystemService(StorageManager::class.java)
        val volume = storage.getUuidForPath(dir)
        val wanted = neededBytes + STAGING_MARGIN_BYTES
        val free = storage.getAllocatableBytes(volume)
        check(free >= wanted) {
            "Insufficient free space (${FormatUtils.formatBytes(free)} free, need ${FormatUtils.formatBytes(wanted)}). Pick an extracted ROM folder instead."
        }
        // Drops cached files of other apps now if that is what makes the room.
        storage.allocateBytes(volume, wanted)
    }

    private fun requireImagesReady(
        inspection: UnifiedRomInspection,
        neededImages: Set<String>,
        staged: Map<String, File>
    ) {
        val resolver = getApplication<Application>().contentResolver
        for (name in neededImages) {
            val size = inspection.imageEntries[name] ?: 0L
            val uri = inspection.imageDocumentUris[name]
            val ready = size > 0L && if (uri == null) {
                staged[name]?.length() == size
            } else {
                runCatching { resolver.openInputStream(uri)?.use { true } == true }.getOrDefault(false)
            }
            check(ready) { "Image ${name.substringAfterLast('/')} is missing or incomplete. Nothing was written." }
        }
    }

    /** Staging copies (gigabytes) left behind by a killed process. */
    private fun cleanUpFlashLeftovers() {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            if (UsbHub.isBusy.value) return@launch
            File(app.noBackupFilesDir, MIFLASH_STAGE_DIR).deleteRecursively()
            File(app.cacheDir, MIFLASH_STAGE_DIR).deleteRecursively() // where earlier versions staged
        }
    }

    fun pauseFastbootFlash() {
        if (!_flashState.value.isRunning || flashCancelRequested) return
        flashPaused = true
        _flashState.update { it.copy(isPaused = true, statusMessage = "Will pause after this step...") }
    }

    fun resumeFastbootFlash() {
        if (!_flashState.value.isRunning) return
        flashPaused = false
        _flashState.update { it.copy(isPaused = false, statusMessage = "Resuming flashing...") }
    }

    fun cancelFastbootFlash() {
        if (!_flashState.value.isRunning) return
        // The job is never cancelled: a write in progress finishes on the phone anyway, so the lock, the notification
        // and the "do not unplug" protection stay until it has, and nothing after it is started (audit B-03).
        flashCancelRequested = true
        flashPaused = false
        _flashState.update {
            it.copy(isPaused = false, statusMessage = "Cancelling after the current step… Keep the cable connected.")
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

    private fun clearAssistantIdentity() {
        _assistantState.update {
            if (!it.deviceInfo.isLoaded && it.allowedRoms.isEmpty()) {
                it
            } else {
                it.copy(
                    deviceInfo = MiAssistantDeviceInfo(),
                    allowedRoms = emptyList(),
                    deviceCodename = "—",
                    deviceMiuiVersion = "—",
                    statusMessage = if (it.isRunning || it.isComplete) it.statusMessage else AssistantTaskState().statusMessage
                )
            }
        }
    }

    /** Always asks the phone: a cached identity may belong to another phone or to the ROM before an update. */
    private suspend fun readFreshAssistantInfo(): MiAssistantDeviceInfo {
        val info = MiAssistantClient.requireUsableInfo(usbManager.readMiAssistantDeviceInfo().getOrThrow())
        _assistantState.update {
            it.copy(deviceInfo = info, deviceCodename = info.device, deviceMiuiVersion = info.version)
        }
        return info
    }

    /** The Validate ticket is bound to one serial number, and hashing plus the erase dialog take minutes. */
    private suspend fun isStillSamePhone(connection: Any?, info: MiAssistantDeviceInfo): Boolean {
        if (connection == null || UsbHub.adbDeviceFlow.value !== connection) return false
        if (info.serialNumber.isBlank()) return true
        return usbManager.runMiAssistantCommand("getsn:").getOrNull()?.trim() == info.serialNumber.trim()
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
            UsbHub.runExclusive("Reading device info") { readFreshAssistantInfo() }.fold(
                onSuccess = { info ->
                    appendAssistantLog("Read device info: ${info.device} • ${info.version} (Zone ${info.romZone}, SN ${info.serialNumber})")
                    _assistantState.update {
                        it.copy(
                            isLoadingInfo = false,
                            statusMessage = "Connected: ${info.device.uppercase()} • ${info.version}"
                        )
                    }
                },
                onFailure = { err ->
                    val msg = err.message ?: "Could not read Mi-Assistant device info"
                    appendAssistantLog("Read info failed: $msg")
                    clearAssistantIdentity()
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
            _assistantState.update { it.copy(isCheckingRoms = true, errorMessage = null, allowedRoms = emptyList()) }
            val connection = UsbHub.adbDeviceFlow.value
            val info = UsbHub.runExclusive("Reading device info") { readFreshAssistantInfo() }.getOrElse { err ->
                clearAssistantIdentity()
                _assistantState.update {
                    it.copy(isCheckingRoms = false, errorMessage = err.message ?: "Failed reading device telemetry")
                }
                return@launch
            }
            appendAssistantLog("Checking permitted official Recovery ROMs on update.miui.com for ${info.device}...")
            val found = assistantClient.findFlashableRoms(info)
            if (UsbHub.adbDeviceFlow.value !== connection) {
                _assistantState.update {
                    it.copy(isCheckingRoms = false, errorMessage = "The phone changed while checking. Run the check again.")
                }
                return@launch
            }
            found.fold(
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
            _assistantState.update {
                // A blank phase label marks a command (not a transfer): no progress bar or Cancel Sideload.
                it.copy(isRunning = true, isComplete = false, sideloadPhaseLabel = "", errorMessage = null, statusMessage = "Executing $label...")
            }
            appendAssistantLog("Sending Mi-Assistant command: $command")
            UsbHub.runExclusive(label) { usbManager.runMiAssistantCommand(command).getOrThrow() }.fold(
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
        // The progress card and erase dialog name the file being sent; it must not change under them.
        if (_assistantState.value.isRunning) {
            _snackbarMessage.value = "A Mi Assistant operation is running. Pick the ROM again when it ends."
            return
        }
        inspectJob?.cancel()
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
        inspectJob = viewModelScope.launch {
            val resolver = getApplication<Application>().contentResolver
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    resolver.openInputStream(uri)?.use { stream ->
                        RecoveryRomInspector.inspect(stream)
                    } ?: error("Unable to open selected ZIP")
                }
            }
            // A newer selection replaced this one while it was being read.
            if (_assistantState.value.selectedRomUri != uri.toString()) return@launch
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
        val refusal = when {
            !state.romValid -> state.errorMessage ?: "Selected file is not a valid Recovery ROM (.zip)."
            deviceState.value.mode != ConnectionMode.MI_ASSISTANT ->
                "Connect phone in Mi-Assistant mode (Volume Up + Power -> Connect with MiAssistant)."
            UsbHub.isBusy.value -> "Another USB operation is running (${UsbHub.busyReason.value ?: "busy"})."
            else -> null
        }
        if (refusal != null) {
            // Also as a snackbar: the card with the error is at the top, out of sight from the button.
            _assistantState.update { it.copy(errorMessage = refusal) }
            _snackbarMessage.value = refusal
            return
        }

        val app = getApplication<Application>()
        val uri = Uri.parse(state.selectedRomUri)
        sideloadJob?.cancel()
        sideloadJob = viewModelScope.launch {
            var bufferedCopy: java.io.File? = null
            var notified = ""
            fun notifyProgress(phase: String, percent: Int) {
                val key = "$phase|$percent"
                if (key == notified || !isActive) return
                notified = key
                FlashForegroundService.update(app, SIDELOAD_NOTIFICATION_TITLE, if (percent < 0) phase else "$phase • $percent%", percent)
            }
            FlashForegroundService.start(app, SIDELOAD_NOTIFICATION_TITLE, "Inspecting Recovery ROM...", 0)
            try {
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
                    val queriedSize = withContext(Dispatchers.IO) {
                        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                            val idx = c.getColumnIndex(OpenableColumns.SIZE)
                            if (c.moveToFirst() && idx >= 0 && !c.isNull(idx)) c.getLong(idx) else -1L
                        } ?: -1L
                    }

                    // Some document providers hand out a pipe (or no descriptor at all). Buffer those into a cache
                    // file: the block-addressed sideload and Xiaomi's Validate ticket both need a seekable file.
                    val seekable = withContext(Dispatchers.IO) {
                        runCatching { resolver.openFileDescriptor(uri, "r")?.use { it.statSize >= 0L } }.getOrNull() == true
                    }
                    if (!seekable) {
                        _assistantState.update {
                            it.copy(sideloadPhaseLabel = "Buffering package", statusMessage = "Copying the package to app storage...")
                        }
                        val target = java.io.File(app.cacheDir, "assistant_sideload.zip")
                        bufferedCopy = target
                        try {
                            MiAssistantClient.copyToFile(
                                open = { resolver.openInputStream(uri) ?: error("Cannot open ROM stream") },
                                target = target,
                                expectedBytes = queriedSize
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ensureActive()
                            _assistantState.update { it.copy(isRunning = false, errorMessage = e.message ?: "Could not copy the ROM") }
                            return@runExclusive
                        }
                    }

                    val totalSize = bufferedCopy?.length() ?: withContext(Dispatchers.IO) {
                        val descriptorSize = if (queriedSize > 0L) -1L else {
                            resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                        }
                        resolveValidContentLength(queriedSize, descriptorSize)
                    }
                    if (totalSize <= 0L) {
                        _assistantState.update {
                            it.copy(isRunning = false, errorMessage = "Unable to determine ROM file size for sideloading.")
                        }
                        return@runExclusive
                    }

                    var validateToken: String? = null
                    if (state.sideloadMode == SideloadProtocolMode.OFFICIAL_VALIDATED) {
                        _assistantState.update {
                            it.copy(sideloadPhaseLabel = "Reading Device Info", statusMessage = "Reading Mi-Assistant telemetry...")
                        }
                        val connection = UsbHub.adbDeviceFlow.value
                        val devInfo = try {
                            readFreshAssistantInfo()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val msg = e.message ?: "Failed reading device info from Mi-Recovery"
                            appendAssistantLog("Error: $msg")
                            clearAssistantIdentity()
                            _assistantState.update { it.copy(isRunning = false, errorMessage = msg) }
                            return@runExclusive
                        }

                        _assistantState.update {
                            it.copy(sideloadPhaseLabel = "Computing MD5 / SHA-1", statusMessage = "Calculating MD5 & SHA-1 checksums (${FormatUtils.formatBytes(totalSize)})...")
                        }
                        appendAssistantLog("Computing MD5 + SHA-1 for ${state.selectedRomName}...")
                        val hashes = try {
                            (bufferedCopy?.inputStream() ?: resolver.openInputStream(uri))?.use { stream ->
                                assistantClient.computeMd5AndSha1(
                                    stream = stream,
                                    totalBytes = totalSize,
                                    onProgress = { hp ->
                                        if (isActive) {
                                            _assistantState.update {
                                                it.copy(
                                                    progress = hp * 0.2f,
                                                    statusMessage = "Hashing Recovery ZIP (${(hp * 100).toInt()}%)..."
                                                )
                                            }
                                            notifyProgress("Checking package", (hp * 20).toInt())
                                        }
                                    },
                                    isCancelled = { !isActive }
                                )
                            } ?: error("Unable to open ROM stream for checksum verification")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ensureActive()
                            _assistantState.update { it.copy(isRunning = false, errorMessage = e.message ?: "Checksum failed") }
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
                        if (!isStillSamePhone(connection, devInfo)) {
                            val msg = "The phone was disconnected or swapped while preparing. Nothing was sent; start again."
                            appendAssistantLog(msg)
                            _assistantState.update { it.copy(isRunning = false, errorMessage = msg) }
                            return@runExclusive
                        }
                        appendAssistantLog("Server issued RSA Validate ticket (Erase=${verified.eraseFlag.ifBlank { "unknown" }}).")
                    }

                    // Seekable FileChannel random-access block sideload.
                    val copy = bufferedCopy
                    val pfd = if (copy != null) null else withContext(Dispatchers.IO) {
                        runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()
                    }
                    if (copy == null && pfd == null) {
                        _assistantState.update { it.copy(isRunning = false, errorMessage = "Cannot reopen the selected ROM file.") }
                        return@runExclusive
                    }
                    val channelRes = try {
                        usbManager.sideloadZipChannel(
                            totalBytes = totalSize,
                            channelProvider = { (copy?.inputStream() ?: java.io.FileInputStream(pfd!!.fileDescriptor)).channel },
                            validateToken = validateToken,
                            onProgress = { phaseLabel, p ->
                                // After Cancel the label stays "Cancelling" while the current block finishes.
                                if (isActive) {
                                    val scaled = if (state.sideloadMode == SideloadProtocolMode.OFFICIAL_VALIDATED) {
                                        0.2f + p * 0.8f
                                    } else {
                                        p
                                    }.coerceIn(0f, 1f)
                                    // Without Xiaomi's token recovery reports nothing while it installs: no percentage to show (C-14).
                                    val blindInstall = validateToken.isNullOrBlank() && phaseLabel.contains("Installing")
                                    _assistantState.update {
                                        it.copy(
                                            sideloadPhaseLabel = phaseLabel,
                                            progress = scaled,
                                            statusMessage = if (blindInstall) "$phaseLabel..." else "$phaseLabel (${(p * 100).toInt()}%)..."
                                        )
                                    }
                                    notifyProgress(phaseLabel, if (blindInstall) -1 else (scaled * 100).toInt())
                                }
                            },
                            isCancelled = { !isActive }
                        )
                    } finally {
                        runCatching { pfd?.close() }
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
                }
                lockResult.onFailure { err ->
                    _assistantState.update {
                        it.copy(isRunning = false, errorMessage = err.message ?: "Mi-Assistant sideload failed")
                    }
                }
            } finally {
                bufferedCopy?.delete()
                // Also reached on cancel and when the Activity is finished, so the service never outlives the job.
                FlashForegroundService.stop(app)
                if (!isActive) {
                    appendAssistantLog("Sideload cancelled.")
                    _assistantState.update {
                        it.copy(isRunning = false, sideloadPhaseLabel = "", eraseConfirm = null, statusMessage = "Sideload cancelled.")
                    }
                }
            }
        }
    }

    fun cancelAssistantSideload() {
        val job = sideloadJob?.takeIf { it.isActive } ?: return
        appendAssistantLog("Cancel requested.")
        _assistantState.update {
            it.copy(
                sideloadPhaseLabel = MiAssistantClient.CANCELLING_LABEL,
                statusMessage = "Cancelling... waiting for the USB transfer to stop",
                errorMessage = null
            )
        }
        // The job's finally block clears isRunning and stops the service once the transfer has really ended.
        job.cancel()
    }

    /** The notification's Cancel cannot ask first, so it never aborts an install that is writing the phone. */
    private fun cancelSideloadFromNotification() {
        if (sideloadJob?.isActive != true) return
        if (_assistantState.value.sideloadPhaseLabel.contains("Install", ignoreCase = true)) {
            appendAssistantLog("Notification Cancel ignored during install; cancel from Mi Assistant.")
            _snackbarMessage.value = "The phone is installing. Cancel from Mi Assistant if you really need to."
            // Replaces the service's "Cancelling..." notification and clears its stop timer.
            FlashForegroundService.update(getApplication(), SIDELOAD_NOTIFICATION_TITLE, "Installing: open the app to cancel", -1)
        } else {
            cancelAssistantSideload()
        }
    }

    // ---- Mi Community Apply (UnlockPilot-grade) ----

    fun currentBeijingMs(): Long = ntpClock.beijingNowMs()

    fun appendApplyLog(level: ApplyLogLevel, message: String) =
        appendApplyLogEntry(ntpClock.beijingNowMs(), level, message)

    private fun appendApplyLogEntry(nowMs: Long, level: ApplyLogLevel, message: String) {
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
        armSession.clearLogs()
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
        // The account keeps its own copy (Settings, Unlock chip, next sign-in); it must not hold the old token.
        _account.update { it.copy(communityToken = normalized) }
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
        val current = _communityState.value.applySettings
        val updated = transform(current)
        // The armed schedule was built from the current settings: changing them would only change what is shown.
        if (armSession.isActive && updated.changesScheduleComparedTo(current)) {
            _snackbarMessage.value = "Cancel the armed schedule to change burst settings."
            return
        }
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
        if (armSession.isActive) return // the targets on screen stay the ones that will fire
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
                    accountState = resp.accountState ?: it.accountState,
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
        val st = _communityState.value
        val token = st.cookieToken.trim()
        if (token.isBlank()) {
            _snackbarMessage.value = "Sign in via Xiaomi WebView or paste token first"
            return
        }
        armSession.arm(
            ApplyArmRequest(
                token = token,
                deviceId = currentDeviceId.ifBlank { XiaomiCookieParser.generateDeviceId() },
                settings = st.applySettings,
                latency = st.latency,
                skipLastMidnight = forceTomorrow
            ),
            LiveApplyArmBackend(ntpClock, latencyProbe, communityClient, burstEngine, historyRepo)
        )
    }

    /** Copies what changed in the armed session into the screen state, leaving other edits alone. */
    private fun applyArmSnapshot(previous: ApplyArmSnapshot, next: ApplyArmSnapshot) {
        _communityState.update {
            var state = it
            if (next.runState != previous.runState) {
                state = state.copy(
                    runState = next.runState,
                    isArmed = next.runState is ApplyRunState.Armed || next.runState is ApplyRunState.Preparing
                )
            }
            if (next.countdown != previous.countdown) state = state.copy(armedCountdown = next.countdown)
            if (next.plan != previous.plan && next.plan != null) state = state.copy(triggerPlan = next.plan)
            if (next.resultTitle != previous.resultTitle || next.resultDetail != previous.resultDetail) {
                if (next.resultTitle.isNotBlank()) {
                    state = state.copy(lastResultTitle = next.resultTitle, lastResultDetail = next.resultDetail)
                }
            }
            if (next.accountState != previous.accountState && next.accountState != null) {
                state = state.copy(
                    accountState = next.accountState,
                    isApproved = next.accountState is AccountApplyState.Approved
                )
            }
            if (next.latency != previous.latency && next.latency != null) state = state.copy(latency = next.latency)
            if (next.ntpSync != previous.ntpSync && next.ntpSync != null) {
                state = state.copy(ntpSync = next.ntpSync, ntpFailedNeedsConfirm = false)
            }
            if (next.ntpNeedsConfirm && !previous.ntpNeedsConfirm) state = state.copy(ntpFailedNeedsConfirm = true)
            state
        }
    }

    fun toggleArmedAutoSubmit() {
        if (armSession.isActive) {
            cancelArmedAutoSubmit()
        } else {
            armApplyBurst(forceTomorrow = false)
        }
    }

    fun cancelArmedAutoSubmit() {
        if (armSession.isActive) {
            armSession.cancel()
            recomputeTriggerPlan()
        } else {
            armSession.dismissResult()
        }
    }

    fun dismissApplyResult() {
        armSession.dismissResult()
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
        // The keyboard's "Go" works while the button is disabled: never cancel a running extraction that way.
        if (_extractorState.value.isExtracting) {
            _snackbarMessage.value = "Wait for the extraction to finish, or cancel it first"
            return
        }
        val typed = _extractorState.value.romUrl.trim()
        if (!typed.startsWith("http://", ignoreCase = true) && !typed.startsWith("https://", ignoreCase = true)) {
            _extractorState.update { it.copy(errorMessage = "Enter a valid http:// or https:// firmware .zip or payload.bin URL") }
            return
        }
        // Cleartext is blocked on the device (update.miui.com excepted): ask for https instead.
        val url = RemoteZipExtractor.toHttps(typed)
        extractorJob?.cancel()
        extractorJob = viewModelScope.launch {
            _extractorState.update {
                it.copy(
                    romUrl = url,
                    isInspecting = true,
                    isExtracting = false,
                    extractProgress = 0f,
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
                            statusMessage = summaryMsg,
                            errorMessage = inspection.payloadError?.let { why -> "Partitions unavailable: $why" }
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

    /** Counts extractions, so a cancelled one that ends late cannot stop the service of the next. */
    private var extractionRun = 0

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
            // The picker has already created the (empty) file.
            viewModelScope.launch { deleteExtractedDocument(targetUri) }
            return
        }

        extractorJob?.cancel()
        val run = ++extractionRun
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
            val app = getApplication<Application>()
            val resolver = app.contentResolver
            // Keeps a long download alive with the screen off. It has its own owner: it holds no USB lease.
            FlashForegroundService.start(app, EXTRACTOR_NOTIFICATION_TITLE, "Extracting $label", 0, EXTRACTOR_SERVICE_OWNER)
            var shownPercent = 0
            val onProgress: (Float) -> Unit = { progress ->
                _extractorState.update { it.copy(extractProgress = progress) }
                val percent = (progress * 100f).toInt()
                // A running USB operation keeps the notification text to itself.
                if (percent != shownPercent && !UsbHub.isBusy.value) {
                    shownPercent = percent
                    FlashForegroundService.update(app, EXTRACTOR_NOTIFICATION_TITLE, "$label ($percent%)", percent, EXTRACTOR_SERVICE_OWNER)
                }
            }
            var saved = false
            try {
                val summaryText = withContext(Dispatchers.IO) {
                    // "wt" truncates: no bytes of a longer file that was there before may survive.
                    resolver.openOutputStream(targetUri, "wt")?.use { out ->
                        if (selectedPartition != null) {
                            val info = st.archiveInfo ?: error("Inspect the remote archive first.")
                            val extractRes = remoteZipExtractor.extractPayloadPartitionToStream(
                                zipUrl = st.romUrl.trim(),
                                partition = selectedPartition,
                                archiveInfo = info,
                                output = out,
                                onProgress = onProgress
                            ).getOrThrow()
                            val shaTag = if (extractRes.sha256Verified) " • SHA-256 verified ✓" else ""
                            "$label (${FormatUtils.formatBytes(extractRes.bytesWritten)})$shaTag"
                        } else {
                            val bytes = remoteZipExtractor.extractEntryToStream(
                                zipUrl = st.archiveInfo?.resolvedUrl?.ifBlank { st.romUrl.trim() } ?: st.romUrl.trim(),
                                entry = selectedEntry!!,
                                output = out,
                                onProgress = onProgress
                            ).getOrThrow()
                            "$label (${FormatUtils.formatBytes(bytes)}) • CRC-32 verified ✓"
                        }
                    } ?: error("Could not open destination file for writing")
                }
                saved = true
                _extractorState.update {
                    it.copy(
                        isExtracting = false,
                        extractProgress = 1f,
                        lastExtractedSummary = summaryText,
                        statusMessage = "Extracted $summaryText successfully!"
                    )
                }
                _snackbarMessage.value = "Saved $label"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _extractorState.update {
                    it.copy(isExtracting = false, errorMessage = e.message ?: "Extraction failed")
                }
            } finally {
                // A partial or unverified image must never stay behind under a real name (audit B-13).
                if (!saved) deleteExtractedDocument(targetUri)
                if (run == extractionRun) FlashForegroundService.stop(app, EXTRACTOR_SERVICE_OWNER)
            }
        }
    }

    private suspend fun deleteExtractedDocument(uri: Uri) {
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, uri) }
        }
    }

    /** The notification's Cancel also covers an extraction, when no USB operation is what it was meant for. */
    private fun cancelExtractionFromNotification() {
        // isBusy also covers the Universal Flasher.
        if (!UsbHub.isBusy.value && !_flashState.value.isRunning && !_assistantState.value.isRunning &&
            _extractorState.value.isExtracting
        ) {
            cancelExtractorOperation()
        }
    }
}

private const val MIFLASH_STAGE_DIR = "miflash_stage"
private const val STAGING_MARGIN_BYTES = 256L * 1024L * 1024L
private const val EXTRACTOR_NOTIFICATION_TITLE = "Firmware Extractor"
private const val EXTRACTOR_SERVICE_OWNER = "extractor"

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
