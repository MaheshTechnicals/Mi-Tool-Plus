package com.maheshtechnicals.mitoolplus.usb

import android.app.Activity
import android.content.Context
import android.hardware.usb.UsbDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.universal.fastboot.AdbUsbDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.DeviceInfo
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootConstants
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootMode
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootResponse
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootUsbDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootUsbManager
import com.maheshtechnicals.mitoolplus.universal.fastboot.ReconnectIdentityMatcher
import com.maheshtechnicals.mitoolplus.universal.fastboot.ResponseType
import com.maheshtechnicals.mitoolplus.universal.fastboot.UsbPermissionState
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single process-wide owner of USB OTG Host discovery, permissions, connections,
 * and mutual exclusion lock ([OperationLock]) shared cleanly between Mi-specific tools
 * and the Universal Flasher suite.
 */
object UsbHub {

    const val XIAOMI_VENDOR_ID = 0x2717

    private val initialized = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var usbManagerField: FastbootUsbManager? = null

    val usbManager: FastbootUsbManager
        get() = usbManagerField ?: error("UsbHub.init(context) must be called before accessing usbManager")

    // Global operation lock preventing concurrent Mi Flash / Universal / Unlock / Sideload runs
    private val operationMutex = Mutex()
    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _busyReason = MutableStateFlow<String?>(null)
    val busyReason: StateFlow<String?> = _busyReason.asStateFlow()

    private val _miDeviceState = MutableStateFlow(ConnectedDevice())
    val miDeviceState: StateFlow<ConnectedDevice> = _miDeviceState.asStateFlow()

    // Cached lazy Xiaomi bootloader variables keyed by USB deviceId to avoid redundant queries
    private var lastMiQueryDeviceId: Int = -1
    private var cachedUnlocked: Boolean? = null
    private var cachedAnti: String = "—"
    private var cachedBoardVer: String = ""
    private var cachedSocId: String = ""

    // Lock state is probed off the USB collector so a slow bootloader cannot stall every other UI update.
    private var lockProbeJob: kotlinx.coroutines.Job? = null
    private var probeTarget: FastbootDevice? = null
    private var probeUserspace = false
    private val lastKnownLock = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    /** Anti-rollback index by serial: FastbootD does not report it, and one `getvar anti` can time out (audit E05). */
    private val lastKnownAnti = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Serial of the projected fastboot device; empty when it is a placeholder shared by different phones. */
    @Volatile private var lockSerialKey = ""

    private val _lockStateUnknown = MutableStateFlow(false)
    /** True once the lock probe gave up without an answer, so the card can stop showing "Checking…". */
    val lockStateUnknown: StateFlow<Boolean> = _lockStateUnknown.asStateFlow()

    private val _usbPermission = MutableStateFlow<UsbPermissionState?>(null)
    val usbPermission: StateFlow<UsbPermissionState?> = _usbPermission.asStateFlow()

    fun init(context: Context): FastbootUsbManager {
        val appCtx = context.applicationContext
        if (initialized.compareAndSet(false, true)) {
            UniLogger.init(appCtx)
            val mgr = FastbootUsbManager(appCtx).apply {
                onDiagnosticLog = { msg -> UniLogger.log(msg) }
                isSessionInUse = { _isBusy.value }
                onLockStateCommand = { invalidateLockState() }
            }
            usbManagerField = mgr

            ioScope.launch {
                combine(
                    mgr.modeFlow,
                    mgr.deviceFlow,
                    mgr.adbDeviceFlow,
                    mgr.deviceInfoFlow,
                    mgr.permissionFlow
                ) { mode, fbDev, adbDev, info, permission ->
                    Snapshot(mode, fbDev, adbDev, info, permission)
                }.collect { (mode, fbDev, adbDev, info, permission) ->
                    _usbPermission.value = permission
                    updateMiDeviceProjection(mode, fbDev, adbDev, info, permission)
                }
            }
        }
        return usbManager
    }

    fun start(context: Context) {
        val mgr = init(context)
        if (started.compareAndSet(false, true)) {
            mgr.start()
        }
    }

    fun stop() {
        if (started.compareAndSet(true, false)) {
            usbManagerField?.stop()
        }
    }

    fun attachActivity(activity: Activity) {
        init(activity).attachActivity(activity)
    }

    fun handleUsbAttached(device: UsbDevice) {
        usbManagerField?.onDeviceAttached(device)
    }

    /**
     * Manual lease for short device actions (reboot, slot switch, typed command) that must not interleave with a
     * running transfer (audit U04). Always pair a successful [tryAcquire] with [release] in a finally block.
     */
    fun tryAcquire(reason: String): Boolean {
        if (!operationMutex.tryLock()) return false
        _busyReason.value = reason
        _isBusy.value = true
        return true
    }

    fun release() {
        _busyReason.value = null
        _isBusy.value = false
        operationMutex.unlock()
    }

    suspend fun <T> runExclusive(reason: String, block: suspend () -> T): Result<T> {
        if (!operationMutex.tryLock()) {
            val active = _busyReason.value ?: "busy"
            return Result.failure(IllegalStateException("Another operation is running ($active)"))
        }
        return try {
            _busyReason.value = reason
            _isBusy.value = true
            Result.success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            _busyReason.value = null
            _isBusy.value = false
            operationMutex.unlock()
        }
    }

    val modeFlow: StateFlow<FastbootMode>
        get() = usbManager.modeFlow

    val deviceFlow: StateFlow<FastbootDevice?>
        get() = usbManager.deviceFlow

    val adbDeviceFlow: StateFlow<AdbUsbDevice?>
        get() = usbManager.adbDeviceFlow

    val adbAwaitingAuthFlow: StateFlow<Boolean>
        get() = usbManager.adbAwaitingAuthFlow

    val deviceInfoFlow: StateFlow<DeviceInfo?>
        get() = usbManager.deviceInfoFlow

    fun asMiDevice(): ConnectedDevice = _miDeviceState.value

    private suspend fun updateMiDeviceProjection(
        mode: FastbootMode,
        fbDev: FastbootDevice?,
        adbDev: AdbUsbDevice?,
        info: DeviceInfo?,
        permission: UsbPermissionState?
    ) {
        when (mode) {
            FastbootMode.RECONNECTING -> {
                // Keep transient UI without flipping Mi screens to DISCONNECTED mid-reboot
                return
            }
            FastbootMode.BOOTLOADER, FastbootMode.FASTBOOTD -> {
                val usbDev = (fbDev as? FastbootUsbDevice)?.usbDevice
                val devId = usbDev?.deviceId ?: -1
                val vid = usbDev?.vendorId ?: 0
                val pid = usbDev?.productId ?: 0
                val userspace = mode == FastbootMode.FASTBOOTD || info?.isUserspace == true

                if (devId != lastMiQueryDeviceId) {
                    lastMiQueryDeviceId = devId
                    cachedUnlocked = null
                    cachedAnti = "—"
                    cachedBoardVer = ""
                    cachedSocId = ""
                    // Lock state: any fastboot device can answer it. Keep the last known value across the
                    // Bootloader <-> FastbootD switch of the same phone, then confirm it with a fresh probe.
                    val serialKey = info?.serialNumber?.takeIf { it.isNotBlank() } ?: fbDev?.serialNumber.orEmpty()
                    // A placeholder serial ("Device", 0123456789ABCDEF...) is shared by different phones: never carry state by it.
                    lockSerialKey = if (ReconnectIdentityMatcher.isPlaceholderSerial(serialKey)) "" else serialKey
                    cachedUnlocked = lastKnownLock[lockSerialKey]
                    cachedAnti = lastKnownAnti[lockSerialKey] ?: "—"
                    if (fbDev != null) scheduleLockProbe(fbDev, devId, userspace, rereadAnti = false)
                    // Only query Xiaomi bootloader-only vars (anti/board/soc) on Xiaomi VID & non-userspace;
                    // `oem get_token` stays lazy until Mi Unlock explicitly requests it.
                    if (!userspace && vid == XIAOMI_VENDOR_ID && fbDev != null) {
                        queryAnti(fbDev)?.let { rememberAnti(it, lockSerialKey) }
                        cachedBoardVer = fbDev.getVariable("board_version").orEmpty().trim()
                        cachedSocId = fbDev.getVariable("soc_id").orEmpty().trim()
                    }
                }

                val slot = info?.currentSlot
                    ?.takeIf { it.isNotBlank() && it != "unknown" && it != "none" }
                    .orEmpty()
                _miDeviceState.value = ConnectedDevice(
                    mode = ConnectionMode.FASTBOOT,
                    usbDeviceName = usbDev?.productName ?: (info?.productName ?: "Fastboot Device"),
                    vendorId = vid,
                    productId = pid,
                    codename = info?.productName?.takeIf { it.isNotBlank() } ?: "—",
                    serialNumber = info?.serialNumber?.takeIf { it.isNotBlank() } ?: (fbDev?.serialNumber ?: "—"),
                    bootloaderUnlocked = cachedUnlocked,
                    antiRollbackVersion = cachedAnti,
                    boardVersion = cachedBoardVer,
                    socId = cachedSocId,
                    tokenAvailable = _miDeviceState.value.tokenAvailable && vid == XIAOMI_VENDOR_ID,
                    rawToken = if (vid == XIAOMI_VENDOR_ID) _miDeviceState.value.rawToken else "",
                    isUserspace = userspace,
                    slotCount = info?.slotCount ?: 0,
                    currentSlot = slot,
                    maxDownloadSize = info?.maxDownloadSize ?: 0L
                )
            }
            FastbootMode.ADB_SIDELOAD, FastbootMode.ADB_RECOVERY, FastbootMode.ADB -> {
                val usbDev = adbDev?.usbDevice
                val vid = usbDev?.vendorId ?: 0
                val pid = usbDev?.productId ?: 0
                val mappedMode = mapModeToConnectionMode(mode, isXiaomiVendor = vid == XIAOMI_VENDOR_ID)
                if (mappedMode == ConnectionMode.MI_ASSISTANT) {
                    val props = adbDev?.bannerProps.orEmpty()
                    val codename = props["ro.product.device"]?.takeIf { it.isNotBlank() }
                        ?: props["ro.product.model"]?.takeIf { it.isNotBlank() }
                        ?: info?.productName?.takeIf { it.isNotBlank() }
                        ?: usbDev?.productName
                        ?: "Xiaomi Recovery"
                    _miDeviceState.value = ConnectedDevice(
                        mode = ConnectionMode.MI_ASSISTANT,
                        usbDeviceName = usbDev?.productName ?: "Xiaomi Mi-Assistant",
                        vendorId = vid,
                        productId = pid,
                        codename = codename,
                        serialNumber = runCatching { usbDev?.serialNumber }.getOrNull() ?: "—"
                    )
                } else {
                    // A Xiaomi phone booted into Android is not usable by these tools; its name lets the card say why.
                    _miDeviceState.value = if (vid == XIAOMI_VENDOR_ID) {
                        ConnectedDevice(usbDeviceName = usbDev?.productName ?: "Xiaomi phone", vendorId = vid, productId = pid)
                    } else {
                        ConnectedDevice()
                    }
                }
            }
            FastbootMode.DISCONNECTED -> {
                lockProbeJob?.cancel()
                probeTarget = null
                lastMiQueryDeviceId = -1
                cachedUnlocked = null
                cachedAnti = "—"
                cachedBoardVer = ""
                cachedSocId = ""
                lockSerialKey = ""
                _lockStateUnknown.value = false
                _miDeviceState.value =
                    if (permission != null) ConnectedDevice(mode = ConnectionMode.PERMISSION_REQUIRED) else ConnectedDevice()
            }
        }
    }

    private suspend fun queryAnti(fb: FastbootDevice): String? = fb.getVariable("anti")?.trim()?.takeIf { it.isNotEmpty() }

    private fun rememberAnti(anti: String, serialKey: String) {
        cachedAnti = anti
        if (serialKey.isNotEmpty()) lastKnownAnti[serialKey] = anti
    }

    /**
     * Probes the bootloader lock state in the background (up to 3 tries while the answer is unknown) and publishes it
     * only if the same USB device is still connected. [rereadAnti] also asks for the anti-rollback index again.
     */
    private fun scheduleLockProbe(fb: FastbootDevice, deviceId: Int, userspace: Boolean, rereadAnti: Boolean) {
        probeTarget = fb
        probeUserspace = userspace
        val serialKey = lockSerialKey
        lockProbeJob?.cancel()
        _lockStateUnknown.value = false
        lockProbeJob = ioScope.launch {
            val xiaomi = (fb as? FastbootUsbDevice)?.usbDevice?.vendorId == XIAOMI_VENDOR_ID
            if (rereadAnti && !userspace && xiaomi) {
                while (_isBusy.value) delay(500)
                val anti = runCatching { queryAnti(fb) }.getOrNull()
                ensureActive()
                if (lastMiQueryDeviceId != deviceId) return@launch
                if (anti != null) {
                    rememberAnti(anti, serialKey)
                    _miDeviceState.update {
                        if (it.mode == ConnectionMode.FASTBOOT) it.copy(antiRollbackVersion = anti) else it
                    }
                }
            }
            repeat(3) { attempt ->
                while (_isBusy.value) delay(500)   // wait for the running transfer instead of talking over it (audit A10)
                val state = runCatching { BootloaderLockProbe.probe(fb, allowOem = !userspace) }.getOrNull()
                ensureActive()
                if (lastMiQueryDeviceId != deviceId) return@launch
                if (state != null) {
                    cachedUnlocked = state
                    if (serialKey.isNotEmpty()) lastKnownLock[serialKey] = state
                    _miDeviceState.update {
                        if (it.mode == ConnectionMode.FASTBOOT) it.copy(bootloaderUnlocked = state) else it
                    }
                    return@launch
                }
                if (attempt < 2) delay(1_500)
            }
            _lockStateUnknown.value = true
        }
    }

    /** Re-reads the lock state of the connected fastboot device (scan button, after typed lock/unlock commands). */
    fun refreshLockState() {
        val fb = probeTarget ?: return
        if (_miDeviceState.value.mode != ConnectionMode.FASTBOOT) return
        scheduleLockProbe(fb, lastMiQueryDeviceId, probeUserspace, rereadAnti = true)
    }

    /** A lock or unlock command was sent: the cached state is stale and only a fresh probe may answer (audit E26). */
    private fun invalidateLockState() {
        if (lockSerialKey.isNotEmpty()) lastKnownLock.remove(lockSerialKey)
        cachedUnlocked = null
        _miDeviceState.update {
            if (it.mode == ConnectionMode.FASTBOOT) it.copy(bootloaderUnlocked = null) else it
        }
        refreshLockState()
    }

    /**
     * Retrieves Xiaomi's hardware bootloader unlock token lazily via `oem get_token`
     * or `getvar:token` without invoking during routine device inspections.
     */
    suspend fun fetchXiaomiDeviceToken(fb: FastbootDevice): String = withContext(Dispatchers.IO) {
        val oemInfos = mutableListOf<String>()
        val oemResp = fb.sendCommand("oem get_token", timeoutMs = 15_000) { oemInfos.add(it) }
        if (oemResp.isSuccess) {
            val token = normalizeTokenLines(oemInfos, oemResp.payload)
            if (token.isNotBlank()) return@withContext token
        }
        val varInfos = mutableListOf<String>()
        val varResp = fb.sendCommand("getvar:token", timeoutMs = 15_000) { varInfos.add(it) }
        if (varResp.isSuccess) {
            val token = normalizeTokenLines(varInfos, varResp.payload)
            if (token.isNotBlank()) return@withContext token
        }
        ""
    }

    suspend fun stageAndUnlock(fb: FastbootDevice, encryptDataHex: String): FastbootResponse = withContext(Dispatchers.IO) {
        val signedBytes = runCatching { hexToBytes(encryptDataHex) }.getOrElse {
            return@withContext FastbootResponse(ResponseType.FAIL, it.message ?: "Invalid server unlock payload")
        }
        lockProbeJob?.cancelAndJoin()   // a probe already in flight must finish before the blob is staged
        val staged = fb.downloadData(ByteArrayInputStream(signedBytes), signedBytes.size.toLong())
        if (!staged.isSuccess) {
            refreshLockState()   // the probe cancelled above would otherwise never answer
            return@withContext staged
        }
        fb.sendCommand("oem unlock", timeoutMs = 60_000)
    }

    fun mapModeToConnectionMode(mode: FastbootMode, isXiaomiVendor: Boolean): ConnectionMode = when (mode) {
        FastbootMode.BOOTLOADER, FastbootMode.FASTBOOTD -> ConnectionMode.FASTBOOT
        FastbootMode.ADB_SIDELOAD, FastbootMode.ADB_RECOVERY ->
            if (isXiaomiVendor) ConnectionMode.MI_ASSISTANT else ConnectionMode.DISCONNECTED
        // Plain ADB means Android is booted: the recovery format and sideload tools do not work there.
        FastbootMode.ADB, FastbootMode.RECONNECTING, FastbootMode.DISCONNECTED -> ConnectionMode.DISCONNECTED
    }

    /**
     * Builds the bootloader token from `oem get_token` / `getvar token` output.
     * Matches the reference MiUnlockTool: only lines carrying a `token:` key are used, and when the
     * bootloader splits the token over several INFO lines (e.g. MTK devices) they are concatenated.
     * Unrelated INFO chatter such as "(bootloader) ..." lines is ignored.
     */
    fun normalizeTokenLines(infoMessages: List<String>, payload: String): String {
        val keyed = Regex("token:\\s*", RegexOption.IGNORE_CASE)
        val all = infoMessages + payload
        val keyedParts = all.mapNotNull { line ->
            val m = keyed.find(line) ?: return@mapNotNull null
            line.substring(m.range.last + 1).trim().takeIf { it.isNotEmpty() }
        }
        if (keyedParts.isNotEmpty()) return keyedParts.joinToString("").trim()

        // No explicit `token:` key (plain OKAY payload from getvar:token): use the raw value(s).
        return all.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("").trim()
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().replace(" ", "").replace("\n", "").replace("\r", "")
        require(clean.isNotEmpty() && clean.length % 2 == 0) {
            "Invalid signed unlock hex payload"
        }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun updateCachedMiUnlockToken(token: String) {
        _miDeviceState.update { current -> current.copy(
            tokenAvailable = token.isNotBlank(),
            rawToken = token
        ) }
    }

    fun markBootloaderUnlocked() {
        lockProbeJob?.cancel()   // a probe answering before the reboot could still say "locked"
        _lockStateUnknown.value = false
        cachedUnlocked = true
        if (lockSerialKey.isNotEmpty()) lastKnownLock[lockSerialKey] = true
        _miDeviceState.update { current -> current.copy(bootloaderUnlocked = true) }
    }

    fun updateMiAssistantDeviceMeta(codename: String, serial: String) {
        _miDeviceState.update { current -> current.copy(
            codename = codename.ifBlank { current.codename },
            serialNumber = serial.ifBlank { current.serialNumber }
        ) }
    }

    private data class Snapshot(
        val mode: FastbootMode,
        val fbDev: FastbootDevice?,
        val adbDev: AdbUsbDevice?,
        val info: DeviceInfo?,
        val permission: UsbPermissionState?
    )
}
