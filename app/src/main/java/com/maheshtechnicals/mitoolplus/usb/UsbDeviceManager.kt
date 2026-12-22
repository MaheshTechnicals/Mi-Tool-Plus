package com.maheshtechnicals.mitoolplus.usb

import android.content.Context
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.MiAssistantDeviceInfo
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootConstants
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.channels.FileChannel

/**
 * Facade preserving Mi Tool Plus's existing [UsbDeviceManager] API while delegating all USB OTG
 * discovery, permission handling, and I/O exclusively to the single-owner [UsbHub].
 */
class UsbDeviceManager(private val context: Context) {

    val deviceState: StateFlow<ConnectedDevice> = UsbHub.miDeviceState

    fun register() {
        UsbHub.start(context)
    }

    fun unregister() {
        // Hub lifetime spans the application; keep shutdown safe without racing sibling VMs
    }

    fun scanDevices() {
        UsbHub.init(context).scanForConnectedDevices(userTriggered = true)
        UsbHub.refreshLockState()
    }

    suspend fun scanDevicesAndInspect(): ConnectedDevice = withContext(Dispatchers.IO) {
        val mgr = UsbHub.init(context)
        val prevMode = mgr.modeFlow.value
        if (prevMode.isBootloaderOrFastbootd) {
            UsbHub.refreshLockState()
            mgr.refreshDeviceInfo()
        } else {
            mgr.scanForConnectedDevices(userTriggered = true)
            delay(400)
        }
        UsbHub.asMiDevice()
    }

    suspend fun waitForFastbootTransition(
        expectUserspace: Boolean,
        timeoutMs: Long = 25_000L
    ): ConnectedDevice? = withContext(Dispatchers.IO) {
        val targetMode = if (expectUserspace) FastbootMode.FASTBOOTD else FastbootMode.BOOTLOADER
        val dev = UsbHub.usbManager.waitForReconnection(
            timeoutMs = timeoutMs,
            expectedMode = targetMode
        )
        if (dev != null) UsbHub.asMiDevice() else null
    }

    suspend fun rebootDevice(target: String = ""): Result<String> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("No Fastboot device connected over USB OTG")
        )
        val resp = fb.reboot(target)
        if (resp.isSuccess) Result.success("Reboot command accepted")
        else Result.failure(RuntimeException(resp.payload))
    }

    suspend fun fetchUnlockToken(): Result<String> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Connect your Xiaomi phone in Fastboot mode first")
        )
        val token = UsbHub.fetchXiaomiDeviceToken(fb)
        if (token.isNotBlank()) {
            UsbHub.updateCachedMiUnlockToken(token)
            Result.success(token)
        } else {
            Result.failure(RuntimeException("Device did not return a bootloader token"))
        }
    }

    suspend fun stageAndUnlockBootloader(encryptDataHex: String): Result<String> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Fastboot device disconnected before staging unlock signature")
        )
        val resp = UsbHub.stageAndUnlock(fb, encryptDataHex)
        if (resp.isSuccess) {
            UsbHub.markBootloaderUnlocked()
            Result.success(resp.payload.ifBlank { "Bootloader unlocked successfully" })
        } else {
            Result.failure(RuntimeException("Fastboot oem unlock failed: ${resp.payload}"))
        }
    }

    suspend fun flashPartitionBytes(
        partition: String,
        imageBytes: ByteArray,
        onProgress: (Float) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Fastboot device disconnected")
        )
        val resp = fb.flashPartition(
            partition = partition,
            stream = ByteArrayInputStream(imageBytes),
            totalBytes = imageBytes.size.toLong(),
            progressCallback = { sent, total ->
                onProgress(sent.toFloat() / total.coerceAtLeast(1L).toFloat())
            }
        )
        if (resp.isSuccess) Result.success(Unit)
        else Result.failure(RuntimeException("Fastboot failed flashing $partition: ${resp.payload}"))
    }

    suspend fun getFastbootVar(name: String): String = withContext(Dispatchers.IO) {
        UsbHub.deviceFlow.value?.getVariable(name).orEmpty()
    }

    suspend fun getMaxDownloadSizeBytes(): Long = withContext(Dispatchers.IO) {
        val reported = UsbHub.deviceInfoFlow.value?.maxDownloadSize ?: 0L
        if (reported > 0L) reported else (255L * 1024L * 1024L)
    }

    suspend fun flashPartitionStream(
        partition: String,
        totalBytes: Long,
        stream: InputStream,
        onProgress: (Float) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Fastboot device disconnected")
        )
        val resp = fb.flashPartition(
            partition = partition,
            stream = stream,
            totalBytes = totalBytes,
            progressCallback = { sent, total ->
                onProgress((sent.toFloat() / total.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f))
            }
        )
        if (resp.isSuccess) Result.success(Unit)
        else Result.failure(RuntimeException("Fastboot failed flashing $partition: ${resp.payload}"))
    }

    suspend fun flashPartitionChunked(
        partition: String,
        totalBytes: Long,
        openStream: () -> InputStream?,
        onProgress: (Float) -> Unit = {},
        onInfo: (String) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Fastboot device disconnected")
        )
        val resp = fb.flashPartitionChunked(
            partition = partition,
            totalBytes = totalBytes,
            openStream = openStream,
            progressCallback = { sent, total ->
                onProgress((sent.toFloat() / total.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f))
            },
            infoCallback = onInfo
        )
        if (resp.isSuccess) Result.success(Unit)
        else Result.failure(RuntimeException("Fastboot failed flashing $partition: ${resp.payload}"))
    }

    suspend fun executeErasePartition(partition: String): Result<Unit> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Fastboot device disconnected")
        )
        val resp = fb.erasePartition(partition)
        if (resp.isSuccess) Result.success(Unit)
        else Result.failure(RuntimeException("Erase $partition failed: ${resp.payload}"))
    }

    suspend fun executeSetActiveSlot(slot: String): Result<Unit> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Fastboot device disconnected")
        )
        val resp = fb.setActiveSlot(slot)
        if (resp.isSuccess) Result.success(Unit)
        else Result.failure(RuntimeException("set_active $slot failed: ${resp.payload}"))
    }

    suspend fun executeOemCommand(args: String): Result<Unit> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Fastboot device disconnected")
        )
        val resp = fb.sendCommand("oem ${args.trim()}", timeoutMs = 60_000)
        if (resp.isSuccess) Result.success(Unit)
        else Result.failure(RuntimeException("oem $args failed: ${resp.payload}"))
    }

    suspend fun executeFastbootRawCommand(command: String): Result<String> = withContext(Dispatchers.IO) {
        val fb = UsbHub.deviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Fastboot device disconnected")
        )
        val resp = fb.sendCommand(command, timeoutMs = FastbootConstants.FLASH_TIMEOUT_MS)
        if (resp.isSuccess) Result.success(resp.payload)
        else Result.failure(RuntimeException("$command failed: ${resp.payload}"))
    }

    suspend fun readMiAssistantDeviceInfo(): Result<MiAssistantDeviceInfo> = withContext(Dispatchers.IO) {
        val adb = UsbHub.adbDeviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Mi-Assistant / ADB Sideload device not connected")
        )
        adb.readMiAssistantInfo().onSuccess { info ->
            UsbHub.updateMiAssistantDeviceMeta(info.device, info.serialNumber)
        }
    }

    suspend fun runMiAssistantCommand(command: String): Result<String> = withContext(Dispatchers.IO) {
        val adb = UsbHub.adbDeviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Mi-Assistant / ADB Sideload device not connected")
        )
        adb.runRecoveryQuery(command)
    }

    suspend fun sideloadZipChannel(
        totalBytes: Long,
        channelProvider: () -> FileChannel,
        validateToken: String?,
        onProgress: (phaseLabel: String, progress: Float) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): Result<String> = withContext(Dispatchers.IO) {
        val adb = UsbHub.adbDeviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Mi-Assistant / ADB Sideload device not connected")
        )
        channelProvider().use { channel ->
            adb.sideloadChannelWithToken(
                totalBytes = totalBytes,
                channel = channel,
                validateToken = validateToken,
                onProgress = onProgress,
                isCancelled = isCancelled
            )
        }
    }

    suspend fun sideloadZipStream(
        totalBytes: Long,
        streamProvider: () -> InputStream,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Result<Unit> = withContext(Dispatchers.IO) {
        // Delegate sequential stream requests safely through cache temp FileChannel if needed
        val adb = UsbHub.adbDeviceFlow.value ?: return@withContext Result.failure(
            IllegalStateException("Mi-Assistant / ADB Sideload device not connected")
        )
        val tempFile = java.io.File.createTempFile("sideload_buf_", ".zip", context.cacheDir)
        try {
            // A multi-GB package copy must fail early when it cannot fit, and stop when the user cancels (audit A22).
            val free = context.cacheDir.usableSpace
            if (totalBytes > 0L && free in 1 until totalBytes + 64L * 1024 * 1024) {
                return@withContext Result.failure(RuntimeException(
                    "Not enough free space to buffer the package: ${totalBytes / (1024 * 1024)} MB needed, ${free / (1024 * 1024)} MB free"
                ))
            }
            streamProvider().use { inp ->
                tempFile.outputStream().use { out ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        if (isCancelled()) return@withContext Result.failure(RuntimeException("Sideload cancelled by user"))
                        val n = inp.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                }
            }
            java.io.RandomAccessFile(tempFile, "r").use { raf ->
                val pair = adb.sideloadZip(
                    fileName = tempFile.name,
                    totalBytes = tempFile.length(),
                    openSeekableChannel = { null to raf.channel },
                    isCancelled = isCancelled,
                    onProgress = { p -> onProgress((p.percent / 100f).coerceIn(0f, 1f)) }
                )
                if (pair.first) Result.success(Unit)
                else Result.failure(RuntimeException(pair.second))
            }
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    fun getActiveFastbootDevice(): FastbootDevice? = UsbHub.deviceFlow.value
}
