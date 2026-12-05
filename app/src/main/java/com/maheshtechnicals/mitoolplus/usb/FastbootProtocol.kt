package com.maheshtechnicals.mitoolplus.usb

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import java.nio.charset.StandardCharsets

/**
 * Native Kotlin implementation of the Android Fastboot USB bulk protocol.
 * Replaces external CLI fastboot binaries with direct USB Host transfers over OTG.
 */
class FastbootProtocol(
    private val connection: UsbDeviceConnection,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint
) {
    data class FastbootResponse(
        val isSuccess: Boolean,
        val payload: String,
        val infoMessages: List<String> = emptyList()
    )

    fun getVar(variable: String): String {
        val response = sendCommand("getvar:$variable")
        if (!response.isSuccess) return ""
        val combined = buildString {
            if (response.infoMessages.isNotEmpty()) {
                append(response.infoMessages.joinToString(""))
            }
            append(response.payload)
        }
        return combined.trim()
    }

    fun sendCommand(command: String, timeoutMs: Int = 10_000): FastbootResponse {
        val cmdBytes = command.toByteArray(StandardCharsets.UTF_8)
        val written = connection.bulkTransfer(outEndpoint, cmdBytes, cmdBytes.size, timeoutMs)
        if (written < 0) {
            return FastbootResponse(false, "USB write failed for command: $command")
        }
        return readResponse(timeoutMs)
    }

    fun downloadData(data: ByteArray, onProgress: (Float) -> Unit = {}): FastbootResponse {
        val hexSize = String.format("%08x", data.size)
        val headerResp = sendCommand("download:$hexSize")
        if (!headerResp.payload.startsWith("DATA") && !headerResp.isSuccess) {
            return FastbootResponse(false, "Device rejected download size: ${headerResp.payload}")
        }

        val chunkSize = 16 * 1024
        var offset = 0
        while (offset < data.size) {
            val len = minOf(chunkSize, data.size - offset)
            val sent = connection.bulkTransfer(outEndpoint, data, offset, len, 15_000)
            if (sent < 0) {
                return FastbootResponse(false, "USB transfer interrupted at byte $offset")
            }
            offset += sent
            onProgress(offset.toFloat() / data.size.coerceAtLeast(1).toFloat())
        }
        return readResponse(30_000)
    }

    fun flashPartition(partition: String, imageBytes: ByteArray, onProgress: (Float) -> Unit = {}): FastbootResponse {
        val dl = downloadData(imageBytes) { onProgress(it * 0.8f) }
        if (!dl.isSuccess) return dl
        val flashResp = sendCommand("flash:$partition", timeoutMs = 120_000)
        onProgress(1f)
        return flashResp
    }

    fun reboot(target: String = ""): FastbootResponse {
        val cmd = if (target.isBlank()) "reboot" else "reboot-$target"
        return sendCommand(cmd)
    }

    private fun readResponse(timeoutMs: Int): FastbootResponse {
        val buffer = ByteArray(4096)
        val infoList = mutableListOf<String>()

        while (true) {
            val read = connection.bulkTransfer(inEndpoint, buffer, buffer.size, timeoutMs)
            if (read < 4) {
                return FastbootResponse(false, "No response from Fastboot device", infoList)
            }
            val text = String(buffer, 0, read, StandardCharsets.UTF_8)
            val status = text.substring(0, 4)
            val body = if (text.length > 4) text.substring(4) else ""

            when (status) {
                "OKAY" -> return FastbootResponse(true, body, infoList)
                "DATA" -> return FastbootResponse(true, "DATA$body", infoList)
                "FAIL" -> return FastbootResponse(false, body, infoList)
                "INFO" -> infoList.add(body.trim())
                else -> return FastbootResponse(false, "Unexpected response: $text", infoList)
            }
        }
    }
}
