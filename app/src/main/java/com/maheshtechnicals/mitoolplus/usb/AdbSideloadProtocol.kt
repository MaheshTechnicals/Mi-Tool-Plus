package com.maheshtechnicals.mitoolplus.usb

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import com.maheshtechnicals.mitoolplus.data.model.MiAssistantDeviceInfo
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * Native Kotlin implementation of Xiaomi Mi-Assistant & AOSP Recovery ADB USB transport:
 * - Persistent `CNXN` handshake parsing `sideload::ro.product.*` properties
 * - Recovery device commands (`getsn:`, `getdevice:`, `getversion:`, `format-data:`, `reboot:*`, etc.)
 * - Random-access seekable block sideload (`sideload-host:<size>:<chunk>:<validate>:0` & AOSP `sideload-host:<size>:<chunk>`)
 *   tracking Two-Phase progress (`Step 1/2 Transferring` and `Step 2/2 Installing`).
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
        private const val A_VERSION = 0x01000001
        private const val MAX_PAYLOAD = 1024 * 1024
        private const val DEFAULT_CHUNK_SIZE = 64 * 1024
    }

    private data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    private val nextLocalId = AtomicInteger(1)
    private var handshakeDone = false
    private var negotiatedMaxData = DEFAULT_CHUNK_SIZE
    private val bannerProps = linkedMapOf<String, String>()

    @Synchronized
    fun ensureConnected(): Result<Map<String, String>> = runCatching {
        if (handshakeDone) return@runCatching bannerProps.toMap()

        val hostBanner = "host::\u0000".toByteArray(StandardCharsets.UTF_8)
        sendPacket(A_CNXN, A_VERSION, MAX_PAYLOAD, hostBanner)

        var matched: AdbPacket? = null
        repeat(10) {
            val pkt = runCatching { readPacket(6_000) }.getOrNull() ?: return@repeat
            if (pkt.command == A_CNXN) {
                matched = pkt
                return@repeat
            }
        }
        val cnxn = matched ?: error("Recovery device did not answer ADB CNXN handshake.")
        negotiatedMaxData = cnxn.arg1.coerceIn(4096, MAX_PAYLOAD)

        val bannerStr = String(cnxn.payload, StandardCharsets.UTF_8).trimEnd('\u0000')
        val propsPart = bannerStr.substringAfter("::", "")
        bannerProps.clear()
        propsPart.split(';').forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                bannerProps[pair.substring(0, eq).trim()] = pair.substring(eq + 1).trim()
            }
        }
        handshakeDone = true
        bannerProps.toMap()
    }

    @Synchronized
    fun runRecoveryCommand(command: String, timeoutMs: Int = 12_000): Result<String> = runCatching {
        ensureConnected().getOrThrow()
        val localId = nextLocalId.getAndIncrement()
        sendPacket(A_OPEN, localId, 0, "$command\u0000".toByteArray(StandardCharsets.UTF_8))

        var reply: ByteArray? = null
        for (attempt in 0 until 12) {
            val pkt = runCatching { readPacket(timeoutMs) }.getOrNull() ?: continue
            if (pkt.arg1 != localId) continue

            when (pkt.command) {
                A_CLSE -> {
                    sendPacket(A_CLSE, localId, pkt.arg0, ByteArray(0))
                    break
                }
                A_OKAY -> {
                    sendPacket(A_OKAY, localId, pkt.arg0, ByteArray(0))
                }
                A_WRTE -> {
                    if (pkt.payload.isNotEmpty()) {
                        reply = pkt.payload
                    }
                    sendPacket(A_OKAY, localId, pkt.arg0, ByteArray(0))
                }
            }
        }

        val payloadBytes = reply
        if (payloadBytes == null) {
            if (command.startsWith("reboot") || command.startsWith("shutdown")) {
                return@runCatching "Command sent ($command)"
            }
            error("No response for recovery command: $command")
        }
        String(payloadBytes, StandardCharsets.UTF_8).trimEnd('\u0000', '\n', '\r')
    }

    @Synchronized
    fun readMiAssistantInfo(): Result<MiAssistantDeviceInfo> = runCatching {
        val props = ensureConnected().getOrThrow()
        fun q(cmd: String): String = runRecoveryCommand("$cmd:", timeoutMs = 4_000).getOrDefault("")
        MiAssistantDeviceInfo(
            isLoaded = true,
            model = props["ro.product.model"].orEmpty(),
            productDevice = props["ro.product.device"].orEmpty(),
            productName = props["ro.product.name"].orEmpty(),
            device = q("getdevice").ifBlank { props["ro.product.device"].orEmpty() },
            version = q("getversion"),
            serialNumber = q("getsn"),
            codebase = q("getcodebase"),
            branch = q("getbranch"),
            language = q("getlanguage"),
            region = q("getregion"),
            romZone = q("getromzone").ifBlank { "2" },
            miToken = q("getmitoken"),
            carrier = q("getcarrier"),
            recoveryVersion = q("getrecoveryversion")
        )
    }

    /**
     * Executes Android / Xiaomi Recovery random-access block sideload over [FileChannel]
     * with ZERO full-file buffering in memory.
     */
    @Synchronized
    fun sideloadChannel(
        totalBytes: Long,
        channel: FileChannel,
        validateToken: String?,
        onProgress: (phaseLabel: String, progress: Float) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): Result<String> = runCatching {
        ensureConnected().getOrThrow()
        val chunkSize = negotiatedMaxData.coerceIn(4096, MAX_PAYLOAD)
        val service = if (!validateToken.isNullOrBlank()) {
            "sideload-host:$totalBytes:$chunkSize:$validateToken:0\u0000"
        } else {
            "sideload-host:$totalBytes:$chunkSize\u0000"
        }

        val localId = nextLocalId.getAndIncrement()
        sendPacket(A_OPEN, localId, 0, service.toByteArray(StandardCharsets.UTF_8))

        val totalBlocks = ((totalBytes + chunkSize - 1L) / chunkSize).coerceAtLeast(1L).toInt()
        val pass1Blocks = HashSet<Long>(minOf(totalBlocks, 8192))
        val pass2Blocks = HashSet<Long>(minOf(totalBlocks, 8192))
        var phase = 1
        var finalMessage = ""
        val readBuf = ByteBuffer.allocate(chunkSize)

        while (true) {
            if (isCancelled()) error("Sideload cancelled by user")

            val pkt = readPacket(60_000)
            if (pkt.arg1 != localId) continue

            if (pkt.command == A_CLSE) {
                if (pkt.payload.isNotEmpty() && finalMessage.isBlank()) {
                    finalMessage = String(pkt.payload, StandardCharsets.UTF_8).trimEnd('\u0000')
                }
                break
            }

            if (pkt.command == A_OKAY) {
                sendPacket(A_OKAY, localId, pkt.arg0, ByteArray(0))
                continue
            }

            if (pkt.command != A_WRTE) continue

            val msg = String(pkt.payload, StandardCharsets.UTF_8).trimEnd('\u0000')
            if (msg == "DONEDONE") {
                sendPacket(A_OKAY, localId, pkt.arg0, ByteArray(0))
                sendPacket(A_CLSE, localId, pkt.arg0, ByteArray(0))
                onProgress("Complete", 1f)
                return@runCatching "Package transferred and verified successfully"
            }
            if (msg == "FAILFAIL") {
                sendPacket(A_OKAY, localId, pkt.arg0, ByteArray(0))
                sendPacket(A_CLSE, localId, pkt.arg0, ByteArray(0))
                error("Recovery rejected sideload package (FAILFAIL)")
            }
            if (pkt.payload.size > 8 && msg.any { !it.isDigit() }) {
                finalMessage = msg
                sendPacket(A_OKAY, localId, pkt.arg0, ByteArray(0))
                break
            }

            val blockIndex = msg.trim().toLongOrNull() ?: 0L
            val offset = blockIndex * chunkSize.toLong()
            if (offset >= totalBytes) {
                sendPacket(A_CLSE, localId, pkt.arg0, ByteArray(0))
                break
            }

            val bytesToSend = minOf(chunkSize.toLong(), totalBytes - offset).toInt()
            readBuf.clear()
            readBuf.limit(bytesToSend)
            channel.position(offset)
            var filled = 0
            while (filled < bytesToSend) {
                val n = channel.read(readBuf)
                if (n <= 0) break
                filled += n
            }
            val payload = ByteArray(filled)
            readBuf.flip()
            readBuf.get(payload)

            sendPacket(A_WRTE, localId, pkt.arg0, payload)
            sendPacket(A_OKAY, localId, pkt.arg0, ByteArray(0))

            if (pass1Blocks.add(blockIndex)) {
                val p = (pass1Blocks.size.toFloat() / totalBlocks.toFloat()).coerceIn(0f, 1f)
                onProgress("Step 1/2 · Transferring", p * 0.5f)
                if (pass1Blocks.size >= totalBlocks) {
                    phase = 2
                }
            } else if (phase == 2 || pass2Blocks.add(blockIndex)) {
                pass2Blocks.add(blockIndex)
                val p = (pass2Blocks.size.toFloat() / totalBlocks.toFloat()).coerceIn(0f, 0.99f)
                onProgress("Step 2/2 · Installing", 0.5f + p * 0.5f)
            }
        }

        if (finalMessage.contains("fail", ignoreCase = true) ||
            finalMessage.contains("error", ignoreCase = true) ||
            finalMessage.contains("abort", ignoreCase = true)
        ) {
            error(finalMessage)
        }
        onProgress("Complete", 1f)
        finalMessage.ifBlank { "Recovery ROM sideload completed" }
    }

    /** Legacy sequential push fallback when a seekable channel is not available. */
    @Synchronized
    fun sideloadStream(
        totalBytes: Long,
        inputStream: InputStream,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Result<Unit> = runCatching {
        ensureConnected().getOrThrow()
        val localId = nextLocalId.getAndIncrement()
        val service = "sideload-host:$totalBytes\u0000".toByteArray(StandardCharsets.UTF_8)
        sendPacket(A_OPEN, localId, 0, service)
        val openResp = readPacket(15_000)
        require(openResp.command == A_OKAY) { "Recovery device rejected sideload stream." }
        val remoteId = openResp.arg0

        val buf = ByteArray(minOf(negotiatedMaxData, 64 * 1024))
        var sentTotal = 0L
        while (true) {
            if (isCancelled()) error("Sideload cancelled by user")
            val read = inputStream.read(buf)
            if (read == -1) break
            val chunk = if (read == buf.size) buf else buf.copyOf(read)
            sendPacket(A_WRTE, localId, remoteId, chunk)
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
        sendPacket(A_CLSE, localId, remoteId, ByteArray(0))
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
        val magic = buf.getInt(20)
        require(magic == (cmd xor -1)) { "Invalid ADB packet magic (cmd=0x${cmd.toString(16)})" }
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
