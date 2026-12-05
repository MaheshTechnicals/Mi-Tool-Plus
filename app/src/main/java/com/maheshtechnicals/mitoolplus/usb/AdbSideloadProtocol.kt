package com.maheshtechnicals.mitoolplus.usb

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Native Kotlin implementation of the ADB USB Sideload transport (`CNXN`, `OPEN`, `WRTE`, `OKAY`, `CLSE`)
 * used by Xiaomi Mi-Assistant / Android Recovery sideload mode over USB OTG.
 */
class AdbSideloadProtocol(
    private val connection: UsbDeviceConnection,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint
) {
    companion object {
        private const val A_CNXN = 0x4E584E43
        private const val A_OPEN = 0x4E45504F
        private const val A_OKAY = 0x59414B4F
        private const val A_CLSE = 0x45534C43
        private const val A_WRTE = 0x45545257
        private const val A_VERSION = 0x01000000
        private const val MAX_PAYLOAD = 256 * 1024
        private const val LOCAL_STREAM_ID = 1
    }

    private data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    fun sideloadStream(
        totalBytes: Long,
        inputStream: InputStream,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Result<Unit> = runCatching {
        // 1. Handshake
        val hostBanner = "host::features=cmd,shell_v2".toByteArray(StandardCharsets.UTF_8)
        sendPacket(A_CNXN, A_VERSION, MAX_PAYLOAD, hostBanner)
        val cnxn = readPacket(15_000)
        require(cnxn.command == A_CNXN) { "Device did not accept ADB CNXN handshake." }
        val maxData = cnxn.arg1.coerceIn(4096, MAX_PAYLOAD)

        // 2. Open sideload-host stream
        val service = "sideload-host:$totalBytes\u0000".toByteArray(StandardCharsets.UTF_8)
        sendPacket(A_OPEN, LOCAL_STREAM_ID, 0, service)
        val openResp = readPacket(15_000)
        require(openResp.command == A_OKAY) { "Recovery device rejected sideload stream." }
        val remoteId = openResp.arg0

        // 3. Stream ZIP bytes in ADB WRTE chunks
        val buf = ByteArray(minOf(maxData, 64 * 1024))
        var sentTotal = 0L
        while (true) {
            if (isCancelled()) error("Sideload cancelled by user")
            val read = inputStream.read(buf)
            if (read == -1) break
            val chunk = if (read == buf.size) buf else buf.copyOf(read)
            sendPacket(A_WRTE, LOCAL_STREAM_ID, remoteId, chunk)
            val ack = readPacket(30_000)
            require(ack.command == A_OKAY || ack.command == A_CLSE) {
                "Unexpected ADB response during sideload: 0x${ack.command.toString(16)}"
            }
            sentTotal += read
            if (totalBytes > 0) {
                onProgress((sentTotal.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
            }
            if (ack.command == A_CLSE) break
        }

        // 4. Close stream cleanly
        sendPacket(A_CLSE, LOCAL_STREAM_ID, remoteId, ByteArray(0))
        onProgress(1f)
    }

    private fun sendPacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val checksum = payload.fold(0) { acc, b -> acc + (b.toInt() and 0xFF) }
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(command)
            putInt(arg0)
            putInt(arg1)
            putInt(payload.size)
            putInt(checksum)
            putInt(command xor -1)
        }.array()

        val writtenHeader = connection.bulkTransfer(outEndpoint, header, header.size, 15_000)
        require(writtenHeader == 24) { "Failed to write ADB packet header." }
        if (payload.isNotEmpty()) {
            val writtenPayload = connection.bulkTransfer(outEndpoint, payload, payload.size, 15_000)
            require(writtenPayload == payload.size) { "Failed to write ADB packet payload." }
        }
    }

    private fun readPacket(timeoutMs: Int): AdbPacket {
        val headerBytes = ByteArray(24)
        val read = connection.bulkTransfer(inEndpoint, headerBytes, 24, timeoutMs)
        require(read == 24) { "Timed out reading ADB packet header from device." }
        val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = buf.getInt(0)
        val arg0 = buf.getInt(4)
        val arg1 = buf.getInt(8)
        val dataLen = buf.getInt(12)
        val payload = if (dataLen > 0) {
            ByteArray(dataLen).also { dest ->
                var offset = 0
                while (offset < dataLen) {
                    val n = connection.bulkTransfer(inEndpoint, dest, offset, dataLen - offset, timeoutMs)
                    require(n > 0) { "Interrupted reading ADB payload." }
                    offset += n
                }
            }
        } else {
            ByteArray(0)
        }
        return AdbPacket(cmd, arg0, arg1, payload)
    }
}
