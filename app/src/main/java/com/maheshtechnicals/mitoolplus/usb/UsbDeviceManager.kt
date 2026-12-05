package com.maheshtechnicals.mitoolplus.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.data.model.MiAssistantDeviceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Manages USB OTG Host discovery, permissions, and Fastboot / Mi-Assistant sessions off the main thread.
 */
class UsbDeviceManager(private val context: Context) {

    companion object {
        const val ACTION_USB_PERMISSION = "com.maheshtechnicals.mitoolplus.USB_PERMISSION"
        private val SUPPORTED_VIDS = setOf(0x18D1, 0x2717, 0x05C6, 0x0E8D)
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val usbMutex = Mutex()

    private val _deviceState = MutableStateFlow(ConnectedDevice())
    val deviceState: StateFlow<ConnectedDevice> = _deviceState.asStateFlow()

    private var activeConnection: UsbDeviceConnection? = null
    private var activeInterface: UsbInterface? = null
    private var activeFastboot: FastbootProtocol? = null
    private var activeAdbSideload: AdbSideloadProtocol? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device = getParcelableDevice(intent)
                    if (granted && device != null) {
                        ioScope.launch { inspectDevice(device) }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanDevices()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    ioScope.launch {
                        usbMutex.withLock {
                            closeConnectionLocked()
                            _deviceState.value = ConnectedDevice()
                        }
                    }
                }
            }
        }
    }

    fun register() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            context,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        scanDevices()
    }

    fun unregister() {
        runCatching { context.unregisterReceiver(usbReceiver) }
        ioScope.launch {
            usbMutex.withLock { closeConnectionLocked() }
            ioScope.cancel()
        }
    }

    fun scanDevices() {
        ioScope.launch { scanDevicesAndInspect() }
    }

    suspend fun scanDevicesAndInspect(): ConnectedDevice = withContext(Dispatchers.IO) {
        val devices = usbManager.deviceList.values
        val target = devices.firstOrNull { isTargetXiaomiOrFastboot(it) }
        if (target == null) {
            usbMutex.withLock {
                closeConnectionLocked()
                _deviceState.value = ConnectedDevice()
            }
            return@withContext _deviceState.value
        }

        if (!usbManager.hasPermission(target)) {
            _deviceState.value = ConnectedDevice(
                mode = ConnectionMode.PERMISSION_REQUIRED,
                usbDeviceName = target.productName ?: target.deviceName,
                vendorId = target.vendorId,
                productId = target.productId
            )
            requestPermission(target)
            return@withContext _deviceState.value
        }

        inspectDevice(target)
        _deviceState.value
    }

    private fun requestPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val permissionIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
            flags
        )
        usbManager.requestPermission(device, permissionIntent)
    }

    private fun isTargetXiaomiOrFastboot(device: UsbDevice): Boolean {
        if (device.vendorId in SUPPORTED_VIDS) return true
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == 0xFF && intf.interfaceSubclass == 0x42) {
                return true
            }
        }
        return false
    }

    private suspend fun inspectDevice(device: UsbDevice) = usbMutex.withLock {
        closeConnectionLocked()
        val fastbootIntf = findInterface(device, protocol = 0x03)
        val adbIntf = findInterface(device, protocol = 0x01)

        val chosenIntf = fastbootIntf ?: adbIntf
        if (chosenIntf == null) {
            _deviceState.value = ConnectedDevice(
                mode = ConnectionMode.DISCONNECTED,
                usbDeviceName = device.productName ?: "Unknown USB Device"
            )
            return
        }

        val conn = usbManager.openDevice(device) ?: return
        if (!conn.claimInterface(chosenIntf, true)) {
            conn.close()
            return
        }

        activeConnection = conn
        activeInterface = chosenIntf

        val (inEp, outEp) = findBulkEndpoints(chosenIntf)
        if (fastbootIntf != null && inEp != null && outEp != null) {
            val fb = FastbootProtocol(conn, inEp, outEp)
            activeFastboot = fb
            val product = fb.getVar("product").ifBlank { device.productName ?: "Xiaomi" }
            val serial = fb.getVar("serialno").ifBlank { device.serialNumber ?: "—" }
            val unlockedStr = fb.getVar("unlocked")
            val anti = fb.getVar("anti").ifBlank { "1" }
            val boardVer = fb.getVar("board_version")
            val socId = fb.getVar("soc_id")
            val token = fb.fetchXiaomiDeviceToken()

            _deviceState.value = ConnectedDevice(
                mode = ConnectionMode.FASTBOOT,
                usbDeviceName = device.productName ?: "Xiaomi Fastboot",
                vendorId = device.vendorId,
                productId = device.productId,
                codename = product,
                serialNumber = serial,
                bootloaderUnlocked = unlockedStr.equals("yes", ignoreCase = true),
                antiRollbackVersion = anti,
                boardVersion = boardVer,
                socId = socId,
                tokenAvailable = token.isNotBlank(),
                rawToken = token
            )
        } else {
            var resolvedCodename = device.productName ?: "Xiaomi Recovery"
            var resolvedSerial = device.serialNumber ?: "—"
            if (inEp != null && outEp != null) {
                val adb = AdbSideloadProtocol(conn, inEp, outEp)
                activeAdbSideload = adb
                val banner = adb.ensureConnected().getOrNull()
                val modelOrDev = banner?.get("ro.product.device")?.takeIf { it.isNotBlank() }
                    ?: banner?.get("ro.product.model")?.takeIf { it.isNotBlank() }
                if (modelOrDev != null) resolvedCodename = modelOrDev
            }
            _deviceState.value = ConnectedDevice(
                mode = ConnectionMode.MI_ASSISTANT,
                usbDeviceName = device.productName ?: "Xiaomi Mi-Assistant",
                vendorId = device.vendorId,
                productId = device.productId,
                codename = resolvedCodename,
                serialNumber = resolvedSerial
            )
        }
    }

    suspend fun rebootDevice(target: String = ""): Result<String> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val fb = activeFastboot ?: return@withContext Result.failure(
                IllegalStateException("No Fastboot device connected over USB OTG")
            )
            val resp = fb.reboot(target)
            if (resp.isSuccess) Result.success("Reboot command accepted")
            else Result.failure(RuntimeException(resp.payload))
        }
    }

    suspend fun fetchUnlockToken(): Result<String> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val fb = activeFastboot ?: return@withContext Result.failure(
                IllegalStateException("Connect your Xiaomi phone in Fastboot mode first")
            )
            val token = fb.fetchXiaomiDeviceToken()
            if (token.isNotBlank()) {
                _deviceState.value = _deviceState.value.copy(tokenAvailable = true, rawToken = token)
                Result.success(token)
            } else {
                Result.failure(RuntimeException("Device did not return a bootloader token"))
            }
        }
    }

    suspend fun stageAndUnlockBootloader(encryptDataHex: String): Result<String> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val fb = activeFastboot ?: return@withContext Result.failure(
                IllegalStateException("Fastboot device disconnected before staging unlock signature")
            )
            val resp = fb.stageAndUnlock(encryptDataHex)
            if (resp.isSuccess) {
                val unlockedNow = fb.getVar("unlocked").equals("yes", ignoreCase = true)
                _deviceState.value = _deviceState.value.copy(bootloaderUnlocked = if (unlockedNow) true else true)
                Result.success(resp.payload.ifBlank { "Bootloader unlocked successfully" })
            } else {
                Result.failure(RuntimeException("Fastboot oem unlock failed: ${resp.payload}"))
            }
        }
    }

    suspend fun flashPartitionBytes(
        partition: String,
        imageBytes: ByteArray,
        onProgress: (Float) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val fb = activeFastboot ?: return@withContext Result.failure(
                IllegalStateException("Fastboot device disconnected")
            )
            val resp = fb.flashPartition(partition, imageBytes, onProgress)
            if (resp.isSuccess) Result.success(Unit)
            else Result.failure(RuntimeException("Fastboot failed flashing $partition: ${resp.payload}"))
        }
    }

    suspend fun getFastbootVar(name: String): String = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            activeFastboot?.getVar(name).orEmpty()
        }
    }

    suspend fun getMaxDownloadSizeBytes(): Long = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            activeFastboot?.getMaxDownloadSizeBytes() ?: (128L * 1024L * 1024L)
        }
    }

    suspend fun flashPartitionStream(
        partition: String,
        totalBytes: Long,
        stream: java.io.InputStream,
        onProgress: (Float) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val fb = activeFastboot ?: return@withContext Result.failure(
                IllegalStateException("Fastboot device disconnected")
            )
            val resp = fb.flashPartitionStream(partition, totalBytes, stream, onProgress)
            if (resp.isSuccess) Result.success(Unit)
            else Result.failure(RuntimeException("Fastboot failed flashing $partition: ${resp.payload}"))
        }
    }

    suspend fun executeErasePartition(partition: String): Result<Unit> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val fb = activeFastboot ?: return@withContext Result.failure(
                IllegalStateException("Fastboot device disconnected")
            )
            val resp = fb.erasePartition(partition)
            if (resp.isSuccess) Result.success(Unit)
            else Result.failure(RuntimeException("Erase $partition failed: ${resp.payload}"))
        }
    }

    suspend fun executeSetActiveSlot(slot: String): Result<Unit> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val fb = activeFastboot ?: return@withContext Result.failure(
                IllegalStateException("Fastboot device disconnected")
            )
            val resp = fb.setActiveSlot(slot)
            if (resp.isSuccess) Result.success(Unit)
            else Result.failure(RuntimeException("set_active $slot failed: ${resp.payload}"))
        }
    }

    suspend fun executeOemCommand(args: String): Result<Unit> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val fb = activeFastboot ?: return@withContext Result.failure(
                IllegalStateException("Fastboot device disconnected")
            )
            val resp = fb.oemCommand(args)
            if (resp.isSuccess) Result.success(Unit)
            else Result.failure(RuntimeException("oem $args failed: ${resp.payload}"))
        }
    }

    suspend fun readMiAssistantDeviceInfo(): Result<MiAssistantDeviceInfo> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val adb = activeAdbSideload ?: return@withContext Result.failure(
                IllegalStateException("Mi-Assistant / ADB Sideload device not connected")
            )
            adb.readMiAssistantInfo().onSuccess { info ->
                _deviceState.value = _deviceState.value.copy(
                    codename = info.device.ifBlank { _deviceState.value.codename },
                    serialNumber = info.serialNumber.ifBlank { _deviceState.value.serialNumber }
                )
            }
        }
    }

    suspend fun runMiAssistantCommand(command: String): Result<String> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val adb = activeAdbSideload ?: return@withContext Result.failure(
                IllegalStateException("Mi-Assistant / ADB Sideload device not connected")
            )
            adb.runRecoveryCommand(command)
        }
    }

    suspend fun sideloadZipChannel(
        totalBytes: Long,
        channelProvider: () -> java.nio.channels.FileChannel,
        validateToken: String?,
        onProgress: (phaseLabel: String, progress: Float) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): Result<String> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val adb = activeAdbSideload ?: return@withContext Result.failure(
                IllegalStateException("Mi-Assistant / ADB Sideload device not connected")
            )
            channelProvider().use { channel ->
                adb.sideloadChannel(
                    totalBytes = totalBytes,
                    channel = channel,
                    validateToken = validateToken,
                    onProgress = onProgress,
                    isCancelled = isCancelled
                )
            }
        }
    }

    suspend fun sideloadZipStream(
        totalBytes: Long,
        streamProvider: () -> java.io.InputStream,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Result<Unit> = withContext(Dispatchers.IO) {
        usbMutex.withLock {
            val adb = activeAdbSideload ?: return@withContext Result.failure(
                IllegalStateException("Mi-Assistant / ADB Sideload device not connected")
            )
            streamProvider().use { stream ->
                adb.sideloadStream(
                    totalBytes = totalBytes,
                    inputStream = stream,
                    onProgress = onProgress,
                    isCancelled = isCancelled
                )
            }
        }
    }

    fun getFastbootProtocol(): FastbootProtocol? = activeFastboot

    private fun findInterface(device: UsbDevice, protocol: Int): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == 0xFF &&
                intf.interfaceSubclass == 0x42 &&
                intf.interfaceProtocol == protocol
            ) {
                return intf
            }
        }
        return null
    }

    private fun findBulkEndpoints(intf: UsbInterface): Pair<UsbEndpoint?, UsbEndpoint?> {
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                else outEp = ep
            }
        }
        return inEp to outEp
    }

    private fun closeConnectionLocked() {
        activeFastboot = null
        activeAdbSideload = null
        activeInterface?.let { intf -> runCatching { activeConnection?.releaseInterface(intf) } }
        runCatching { activeConnection?.close() }
        activeInterface = null
        activeConnection = null
    }

    private fun getParcelableDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }
}
