/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.fastboot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.InputStream

class FastbootSimulatedDevice(
    private val hasDynamicPartitions: Boolean = true,
    private val commandResponses: Map<String, FastbootResponse> = emptyMap(),
    private val fastbootdReconnectTimesOut: Boolean = false,
    override val serialNumber: String = "SIM-PONG-007",
    private val maxDownloadSizeBytes: Long = 512 * 1024 * 1024L
) : FastbootDevice {

    val commands = java.util.concurrent.CopyOnWriteArrayList<String>()

    private var connected = true
    private var isUserspaceMode = false
    private var activeSlot = "a"
    private var productName = "Universal Android Device"
    private var bootloaderVersion = "UNIVERSAL-BOOTLOADER"

    override val isConnected: Boolean
        get() = connected

    override val currentMode: FastbootMode
        get() = if (!connected) FastbootMode.DISCONNECTED
        else if (isUserspaceMode) FastbootMode.FASTBOOTD
        else FastbootMode.BOOTLOADER

    fun reconnect(expectedMode: FastbootMode): FastbootDevice? =
        if (expectedMode == FastbootMode.FASTBOOTD && fastbootdReconnectTimesOut) null
        else takeIf { it.currentMode == expectedMode }

    fun simulateRebootToFastbootd() {
        isUserspaceMode = true
    }

    fun simulateRebootToBootloader() {
        isUserspaceMode = false
    }

    override suspend fun sendCommand(
        command: String,
        timeoutMs: Int,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        if (!connected) return@withContext FastbootResponse(ResponseType.ERROR, "Device disconnected")

        val cmd = command.trim()
        commands.add(cmd)
        commandResponses[cmd]?.let { return@withContext it }
        delay(20)

        when {
            cmd.startsWith(FastbootConstants.CMD_GETVAR) -> {
                val varName = cmd.removePrefix(FastbootConstants.CMD_GETVAR)
                val value = when (varName) {
                    "product" -> productName
                    "version" -> "0.5"
                    "version-bootloader" -> bootloaderVersion
                    "current-slot" -> activeSlot
                    "slot-count" -> "2"
                    "is-userspace" -> if (isUserspaceMode) "yes" else "no"
                    "super-partition-name" -> if (hasDynamicPartitions) "super" else ""
                    "partition-size:super" -> if (hasDynamicPartitions) "0x40000000" else ""
                    "partition-type:system" -> if (hasDynamicPartitions) "" else "raw"
                    "partition-size:system" -> if (hasDynamicPartitions) "" else "0x80000000"
                    "max-download-size" -> "0x" + maxDownloadSizeBytes.toString(16)
                    "unlocked" -> "yes"
                    "secure" -> "no"
                    else -> ""
                }
                FastbootResponse(ResponseType.OKAY, value)
            }
            cmd.startsWith(FastbootConstants.CMD_DOWNLOAD) -> {
                val hexSize = cmd.removePrefix(FastbootConstants.CMD_DOWNLOAD)
                val size = hexSize.toLongOrNull(16) ?: 0L
                FastbootResponse(ResponseType.DATA, hexSize, size)
            }
            cmd.startsWith(FastbootConstants.CMD_FLASH) -> {
                val partition = cmd.removePrefix(FastbootConstants.CMD_FLASH)
                infoCallback("Sending '$partition' (OKAY)...")
                infoCallback("Writing '$partition'...")
                FastbootResponse(ResponseType.OKAY, "Finished. Total time: 0.050s")
            }
            cmd.startsWith(FastbootConstants.CMD_ERASE) -> {
                val partition = cmd.removePrefix(FastbootConstants.CMD_ERASE)
                infoCallback("Erasing '$partition'...")
                FastbootResponse(ResponseType.OKAY, "Finished. Total time: 0.020s")
            }
            cmd.startsWith(FastbootConstants.CMD_SET_ACTIVE) -> {
                val slot = cmd.removePrefix(FastbootConstants.CMD_SET_ACTIVE)
                activeSlot = slot
                infoCallback("Setting current slot to '$slot'...")
                FastbootResponse(ResponseType.OKAY, "Slot switched to $slot")
            }
            cmd == FastbootConstants.CMD_REBOOT_FASTBOOT || cmd == "reboot fastboot" -> {
                infoCallback("Rebooting device into userspace fastboot (fastbootd)...")
                isUserspaceMode = true
                FastbootResponse(ResponseType.OKAY, "Rebooting")
            }
            cmd == FastbootConstants.CMD_REBOOT_BOOTLOADER || cmd == "reboot bootloader" -> {
                infoCallback("Rebooting device into bootloader...")
                isUserspaceMode = false
                FastbootResponse(ResponseType.OKAY, "Rebooting")
            }
            cmd == FastbootConstants.CMD_REBOOT || cmd == "reboot" -> {
                infoCallback("Rebooting target device to system...")
                FastbootResponse(ResponseType.OKAY, "Rebooting")
            }
            cmd.startsWith("delete-logical-partition") -> FastbootResponse(ResponseType.OKAY, "Partition deleted")
            cmd.startsWith("create-logical-partition") -> FastbootResponse(ResponseType.OKAY, "Partition created")
            cmd.startsWith("resize-logical-partition") -> FastbootResponse(ResponseType.OKAY, "Partition resized")
            else -> FastbootResponse(ResponseType.OKAY, "Command succeeded")
        }
    }

    override suspend fun downloadData(
        stream: InputStream,
        totalBytes: Long,
        progressCallback: (bytesSent: Long, totalBytes: Long) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        val buffer = ByteArray(FastbootConstants.BULK_CHUNK_SIZE)
        var sent = 0L
        while (sent < totalBytes) {
            val toRead = minOf(buffer.size.toLong(), totalBytes - sent).toInt()
            val read = stream.read(buffer, 0, toRead)
            sent += if (read <= 0) toRead else read
            progressCallback(sent, totalBytes)
        }
        FastbootResponse(ResponseType.OKAY, "Download complete")
    }

    override suspend fun flashPartition(
        partition: String,
        stream: InputStream,
        totalBytes: Long,
        progressCallback: (bytesSent: Long, totalBytes: Long) -> Unit,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        commands.add("flash:$partition")
        val dlResp = downloadData(stream, totalBytes, progressCallback)
        if (!dlResp.isSuccess) return@withContext dlResp
        FastbootResponse(ResponseType.OKAY, "Writing '$partition' OKAY")
    }

    override suspend fun flashPartitionChunked(
        partition: String,
        totalBytes: Long,
        openStream: () -> InputStream?,
        progressCallback: (bytesSent: Long, totalBytes: Long) -> Unit,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        val stream = openStream() ?: return@withContext FastbootResponse(ResponseType.ERROR, "Cannot open stream for $partition")
        try {
            flashPartition(partition, stream, totalBytes, progressCallback, infoCallback)
        } finally {
            try { stream.close() } catch (_: Exception) {}
        }
    }

    override suspend fun erasePartition(
        partition: String,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        commands.add("erase:$partition")
        FastbootResponse(ResponseType.OKAY, "Erasing '$partition' OKAY")
    }

    override suspend fun reboot(
        target: String,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        val cmd = when (target.lowercase().trim()) {
            "fastboot", "fastbootd" -> FastbootConstants.CMD_REBOOT_FASTBOOT
            "bootloader" -> FastbootConstants.CMD_REBOOT_BOOTLOADER
            "recovery" -> FastbootConstants.CMD_REBOOT_RECOVERY
            else -> FastbootConstants.CMD_REBOOT
        }
        sendCommand(cmd, infoCallback = infoCallback)
    }

    override suspend fun setActiveSlot(slot: String): FastbootResponse = withContext(Dispatchers.IO) {
        sendCommand("${FastbootConstants.CMD_SET_ACTIVE}$slot")
    }

    override suspend fun getVariable(name: String): String? = withContext(Dispatchers.IO) {
        val resp = sendCommand("${FastbootConstants.CMD_GETVAR}$name")
        if (resp.isSuccess) resp.payload else null
    }

    override suspend fun fetchDeviceInfo(): DeviceInfo = withContext(Dispatchers.IO) {
        DeviceInfo(
            productName = productName,
            bootloaderVersion = bootloaderVersion,
            currentSlot = activeSlot,
            slotCount = 2,
            isUserspace = isUserspaceMode,
            maxDownloadSize = maxDownloadSizeBytes,
            serialNumber = serialNumber,
            isVerifiedFastboot = true
        )
    }

    override fun close() {
        connected = false
    }
}
