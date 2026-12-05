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

    companion object {
        /**
         * Normalizes multi-line `INFOtoken: ...` / `OKAY...` Fastboot token output
         * returned by `fastboot oem get_token` or `fastboot getvar token`.
         */
        fun normalizeTokenLines(infoMessages: List<String>, payload: String): String {
            val cleanedInfo = infoMessages.mapNotNull { line ->
                val stripped = line
                    .replaceFirst(Regex("^token:\\s*", RegexOption.IGNORE_CASE), "")
                    .trim()
                stripped.takeIf { it.isNotEmpty() }
            }.joinToString("")

            val cleanedPayload = payload
                .replaceFirst(Regex("^token:\\s*", RegexOption.IGNORE_CASE), "")
                .trim()

            return (cleanedInfo + cleanedPayload).trim()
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
    }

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

    fun getMaxDownloadSizeBytes(): Long {
        val raw = getVar("max-download-size").trim()
        if (raw.isBlank()) return 128L * 1024L * 1024L
        val parsed = if (raw.startsWith("0x", ignoreCase = true)) {
            raw.substring(2).toLongOrNull(16)
        } else {
            raw.toLongOrNull()
        }
        return (parsed ?: (128L * 1024L * 1024L)).coerceIn(16L * 1024L * 1024L, 512L * 1024L * 1024L)
    }

    fun erasePartition(partition: String): FastbootResponse =
        sendCommand("erase:$partition", timeoutMs = 60_000)

    fun setActiveSlot(slot: String): FastbootResponse =
        sendCommand("set_active:${slot.trim()}", timeoutMs = 15_000)

    fun oemCommand(args: String): FastbootResponse =
        sendCommand("oem ${args.trim()}", timeoutMs = 60_000)

    /**
     * Retrieves Xiaomi's hardware bootloader unlock token using both modern `oem get_token`
     * (used on HyperOS / MediaTek / recent Qualcomm bootloaders) and `getvar:token`.
     */
    fun fetchXiaomiDeviceToken(): String {
        val oemResp = sendCommand("oem get_token", timeoutMs = 15_000)
        if (oemResp.isSuccess) {
            val token = normalizeTokenLines(oemResp.infoMessages, oemResp.payload)
            if (token.isNotBlank()) return token
        }
        val varResp = sendCommand("getvar:token", timeoutMs = 15_000)
        if (varResp.isSuccess) {
            val token = normalizeTokenLines(varResp.infoMessages, varResp.payload)
            if (token.isNotBlank()) return token
        }
        return ""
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

    /**
     * Stages Xiaomi server-signed `encryptData` hex bytes into bootloader memory (`fastboot stage`)
     * and issues `fastboot oem unlock` with a 60s timeout for userdata erasure.
     */
    fun stageAndUnlock(encryptDataHex: String): FastbootResponse {
        val signedBytes = runCatching { hexToBytes(encryptDataHex) }.getOrElse {
            return FastbootResponse(false, it.message ?: "Invalid server unlock payload")
        }
        val staged = downloadData(signedBytes)
        if (!staged.isSuccess) return staged
        return sendCommand("oem unlock", timeoutMs = 60_000)
    }

    fun downloadStream(
        totalBytes: Long,
        stream: java.io.InputStream,
        onProgress: (Float) -> Unit = {}
    ): FastbootResponse {
        val hexSize = String.format("%08x", totalBytes)
        val headerResp = sendCommand("download:$hexSize")
        if (!headerResp.payload.startsWith("DATA") && !headerResp.isSuccess) {
            return FastbootResponse(false, "Device rejected download size: ${headerResp.payload}")
        }

        val chunkBuf = ByteArray(16 * 1024)
        var remaining = totalBytes
        var sentTotal = 0L
        while (remaining > 0L) {
            val toRead = minOf(chunkBuf.size.toLong(), remaining).toInt()
            val n = stream.read(chunkBuf, 0, toRead)
            if (n <= 0) {
                return FastbootResponse(false, "Unexpected EOF streaming image at byte $sentTotal")
            }
            var off = 0
            while (off < n) {
                val sent = connection.bulkTransfer(outEndpoint, chunkBuf, off, n - off, 20_000)
                if (sent < 0) {
                    return FastbootResponse(false, "USB transfer interrupted at byte ${sentTotal + off}")
                }
                off += sent
            }
            sentTotal += n
            remaining -= n
            onProgress(sentTotal.toFloat() / totalBytes.coerceAtLeast(1L).toFloat())
        }
        return readResponse(45_000)
    }

    fun flashPartitionStream(
        partition: String,
        totalBytes: Long,
        stream: java.io.InputStream,
        onProgress: (Float) -> Unit = {}
    ): FastbootResponse {
        val dl = downloadStream(totalBytes, stream) { onProgress(it * 0.85f) }
        if (!dl.isSuccess) return dl
        val flashResp = sendCommand("flash:$partition", timeoutMs = 120_000)
        onProgress(1f)
        return flashResp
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
