/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.fastboot

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

class FastbootUsbDevice(
    val usbDevice: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint,
    /** Called after a lock or unlock command went to the device: any cached lock state is stale then. */
    private val onLockStateCommand: () -> Unit = {}
) : FastbootDevice {

    companion object {
        private val LOCK_STATE_COMMAND = Regex("""^\s*(oem|flashing)\s+(un)?lock(?![a-z])""", RegexOption.IGNORE_CASE)

        /** `oem lock/unlock` and `flashing lock/unlock[_critical]` may change the bootloader lock state. */
        internal fun changesLockState(command: String): Boolean = LOCK_STATE_COMMAND.containsMatchIn(command)

        /**
         * Skips [count] bytes from the stream's current position. A file-backed stream may be a window into a larger file
         * (`AssetFileDescriptor`), so it is moved relative to where it is, never to an absolute offset; a pipe cannot seek
         * and is read through instead. @return false when the stream ended first.
         */
        internal fun skipExactly(stream: InputStream, count: Long): Boolean {
            if (count <= 0L) return true
            if (stream is FileInputStream &&
                runCatching { stream.channel.let { it.position(it.position() + count) } }.isSuccess
            ) {
                return true
            }
            var skipped = 0L
            val discard = ByteArray(128 * 1024)
            while (skipped < count) {
                val jumped = runCatching { stream.skip(count - skipped) }.getOrDefault(0L)
                if (jumped > 0L) {
                    skipped += jumped
                    continue
                }
                val read = stream.read(discard, 0, minOf(discard.size.toLong(), count - skipped).toInt())
                if (read <= 0) return false
                skipped += read
            }
            return true
        }

        /**
         * Adaptive USB bulk packet fallback schedule (`16 KB -> 4 KB -> endpoint maxPacketSize`),
         * allowing strict/custom-kernel Qualcomm xHCI host controllers to step down cleanly on OTG errors
         * without sending raw `CLEAR_FEATURE(ENDPOINT_HALT)` packets that desync DATA0/DATA1 toggles.
         */
        fun nextFallbackChunkSize(currentSize: Int, maxPacketSize: Int): Int? {
            val minChunk = maxOf(maxPacketSize, 512)
            return when {
                currentSize > 4096 -> 4096
                currentSize > minChunk -> minChunk
                else -> null
            }
        }
    }

    private val wire = FastbootWire(AndroidBulkLink(connection, inEndpoint, outEndpoint))
    private val mutex get() = wire.mutex
    private var connected: Boolean
        get() = wire.connected
        set(value) { wire.connected = value }
    private val activeBulkChunkSize: Int get() = wire.activeBulkChunkSize
    private val lastUsbFailureDetail: String get() = wire.lastUsbFailureDetail

    private fun sendCommandPacket(cmdBytes: ByteArray, timeoutMs: Int): Int = wire.sendCommandPacket(cmdBytes, timeoutMs)
    private fun writeBulkBuffer(buffer: ByteArray, startOffset: Int, length: Int): Boolean = wire.writeBulkBuffer(buffer, startOffset, length)
    private fun readFullyUpTo(stream: InputStream, dest: ByteArray, offset: Int, maxBytes: Int): Int = wire.readFullyUpTo(stream, dest, offset, maxBytes)

    override val isConnected: Boolean
        get() = connected

    private var cachedDeviceInfo: DeviceInfo? = null

    override val currentMode: FastbootMode
        get() {
            if (!connected) return FastbootMode.DISCONNECTED
            return cachedDeviceInfo?.mode ?: FastbootMode.DISCONNECTED
        }

    override val serialNumber: String
        get() = try {
            val s = connection.serial
            if (!s.isNullOrBlank()) s else (usbDevice.serialNumber ?: "Device")
        } catch (_: Exception) {
            try {
                usbDevice.serialNumber ?: "Device"
            } catch (_: Exception) {
                "Device"
            }
        }

    override suspend fun sendCommand(
        command: String,
        timeoutMs: Int,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        mutex.withLock {
            val ctx = currentCoroutineContext()
            try {
                wire.sendCommandLocked(command, timeoutMs, { !ctx.isActive }, infoCallback)
            } finally {
                // Also after a failure or cancellation: the device may have acted on it anyway.
                if (changesLockState(command)) onLockStateCommand()
            }
        }
    }

    override suspend fun downloadData(
        stream: InputStream,
        totalBytes: Long,
        progressCallback: (bytesSent: Long, totalBytes: Long) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        mutex.withLock { wire.downloadLocked(stream, totalBytes, progressCallback) }
    }

    override suspend fun flashPartition(
        partition: String,
        stream: InputStream,
        totalBytes: Long,
        progressCallback: (bytesSent: Long, totalBytes: Long) -> Unit,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        // One lock for download + flash: nothing else may touch the device's download buffer in between (audit A10).
        mutex.withLock {
            val downloadResp = wire.downloadLocked(stream, totalBytes, progressCallback)
            if (!downloadResp.isSuccess) {
                return@withLock downloadResp
            }
            val ctx = currentCoroutineContext()
            wire.sendCommandLocked("${FastbootConstants.CMD_FLASH}$partition", FastbootConstants.FLASH_TIMEOUT_MS, { !ctx.isActive }, infoCallback)
        }
    }

    override suspend fun flashPartitionChunked(
        partition: String,
        totalBytes: Long,
        openStream: () -> InputStream?,
        progressCallback: (bytesSent: Long, totalBytes: Long) -> Unit,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        val queriedLimit = (cachedDeviceInfo?.maxDownloadSize?.takeIf { it > 0 }
            ?: parseHexOrDec(try { getVariable("max-download-size") } catch (_: Exception) { null }))

        // Respect the hardware buffer limit (up to 1GB safe upper bound for USB), or default to 255MB
        // (matching AOSP fastbootd kMaxDownloadSizeDefault = 0x10000000 / 256MB)
        val maxChunkLimit = SparseChunkHelper.effectiveChunkLimit(queriedLimit)
            ?: return@withContext FastbootResponse(ResponseType.ERROR, "Device reports an unusable max-download-size ($queriedLimit bytes)")

        // Probe if image is already an Android sparse file (0xed26ff3a). null = the header could not be read.
        val sparseProbe: Boolean? = try {
            val probeStream = openStream()
            val probeHdr = ByteArray(4)
            // A single read() may legally return fewer than 4 bytes: loop until the signature is complete.
            val readBytes = probeStream?.use { st ->
                var n = 0
                while (n < 4) { val r = st.read(probeHdr, n, 4 - n); if (r < 0) break; n += r }
                n
            } ?: 0
            if (readBytes >= 4) SparseChunkHelper.isSparse(probeHdr) else null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }

        // If file fits within hardware download limit, flash directly!
        if (totalBytes <= maxChunkLimit) {
            val stream = openStream() ?: return@withContext FastbootResponse(ResponseType.ERROR, "Cannot open stream for $partition")
            return@withContext try {
                flashPartition(partition, stream, totalBytes, progressCallback, infoCallback)
            } finally {
                try { stream.close() } catch (_: Exception) {}
            }
        }

        // File genuinely exceeds max download size!
        // An unreadable header must not default to "raw": slicing a sparse container as raw data corrupts the partition.
        if (sparseProbe == null) {
            return@withContext FastbootResponse(ResponseType.ERROR, "Cannot read the image header of $partition - nothing was flashed")
        }
        // If image is already an Android sparse file, use chunk-aware sparse resparsing
        // rather than raw slicing to prevent corrupting the sparse container.
        if (sparseProbe) {
            val sparsePlan = SparseChunkHelper.buildSparseResparsePlan(openStream, maxChunkLimit)
            if (sparsePlan != null && sparsePlan.isNotEmpty()) {
                return@withContext flashSparsePlan(partition, sparsePlan, totalBytes, openStream, progressCallback, infoCallback)
            }
            // Invalid sparse data must never be re-sliced as if it were a raw image.
            return@withContext FastbootResponse(ResponseType.ERROR, "Sparse image is invalid or cannot be split to fit the device limit - nothing was flashed")
        }

        // File genuinely exceeds max download size! Split raw image into sparse chunks
        val sliceSize = ((maxChunkLimit - 64) / SparseChunkHelper.BLOCK_SIZE) * SparseChunkHelper.BLOCK_SIZE
        if (sliceSize <= 0L) return@withContext FastbootResponse(ResponseType.ERROR, "Device download limit is too small for sparse slices")
        val numSlices = ((totalBytes + sliceSize - 1) / sliceSize).toInt()

        var totalSentAcrossChunks = 0L
        var lastProgressEmitMs = 0L

        for (sliceIndex in 0 until numSlices) {
            if (!connected) return@withContext FastbootResponse(ResponseType.ERROR, "Device disconnected during chunk flash")

            val sliceOffset = sliceIndex * sliceSize
            val sliceDataBytes = minOf(sliceSize, totalBytes - sliceOffset)
            val startBlock = sliceOffset / SparseChunkHelper.BLOCK_SIZE
            val chunkBlocks = (sliceDataBytes + SparseChunkHelper.BLOCK_SIZE - 1) / SparseChunkHelper.BLOCK_SIZE
            val chunkAlignedDataBytes = chunkBlocks * SparseChunkHelper.BLOCK_SIZE

            val chunkHeader = SparseChunkHelper.createRawSliceHeader(startBlock, chunkBlocks, sliceDataBytes)
            val chunkTotalWireBytes = chunkHeader.size.toLong() + chunkAlignedDataBytes

            // Open stream and seek/skip BEFORE locking & sending download command
            val inStream = openStream() ?: return@withContext FastbootResponse(ResponseType.ERROR, "Cannot open stream at chunk ${sliceIndex + 1}")
            val dlAckResp: FastbootResponse = try {
                if (!skipExactly(inStream, sliceOffset)) {
                    throw IOException("The image ended before offset $sliceOffset")
                }

                val bufferedStream = if (inStream is BufferedInputStream) inStream else BufferedInputStream(inStream, FastbootConstants.STREAM_BUFFER_SIZE)

                // Preload first buffer with header + initial data.
                // Coalescing header into first buffer prevents premature USB Short Packet termination!
                val buffer = ByteArray(FastbootConstants.BULK_CHUNK_SIZE)
                val headerLen = chunkHeader.size
                System.arraycopy(chunkHeader, 0, buffer, 0, headerLen)

                val firstDataToRead = minOf((buffer.size - headerLen).toLong(), sliceDataBytes).toInt()
                val firstDataRead = if (firstDataToRead > 0) readFullyUpTo(bufferedStream, buffer, headerLen, firstDataToRead) else 0
                val initialSendSize = headerLen + maxOf(0, firstDataRead)

                val ctx = currentCoroutineContext()
                val cancelled = { !ctx.isActive }
                mutex.withLock {
                    if (!connected) {
                        return@withLock FastbootResponse(ResponseType.ERROR, "Device disconnected")
                    }

                    // 1. download:<size> for this chunk; the device must answer DATA for exactly that size
                    val dlResp = wire.startDownloadLocked(chunkTotalWireBytes, cancelled)
                    if (dlResp.type != ResponseType.DATA) {
                        return@withLock dlResp
                    }

                    // 2. Upload coalesced initial buffer (header + first data)
                    if (!writeBulkBuffer(buffer, 0, initialSendSize)) {
                        wire.abandonDataPhase()
                        val detail = lastUsbFailureDetail.ifBlank { "transfer interrupted" }
                        return@withLock FastbootResponse(ResponseType.ERROR, "Failed writing initial sparse block of chunk ${sliceIndex + 1} ($detail)")
                    }

                    var bytesUploadedThisSlice = maxOf(0, firstDataRead).toLong()
                    totalSentAcrossChunks += maxOf(0, firstDataRead).toLong()

                    val initNow = System.currentTimeMillis()
                    if (initNow - lastProgressEmitMs >= 100L || totalSentAcrossChunks >= totalBytes) {
                        lastProgressEmitMs = initNow
                        progressCallback(totalSentAcrossChunks, totalBytes)
                    }

                    // 3. Upload remainder of slice data
                    while (bytesUploadedThisSlice < sliceDataBytes && connected) {
                        ctx.ensureActive()
                        val toRead = minOf(buffer.size.toLong(), sliceDataBytes - bytesUploadedThisSlice).toInt()
                        val r = readFullyUpTo(bufferedStream, buffer, 0, toRead)
                        if (r <= 0) break

                        if (!writeBulkBuffer(buffer, 0, r)) {
                            wire.abandonDataPhase()
                            return@withLock FastbootResponse(ResponseType.ERROR, "Failed streaming chunk ${sliceIndex + 1} to USB")
                        }
                        bytesUploadedThisSlice += r
                        totalSentAcrossChunks += r

                        val now = System.currentTimeMillis()
                        if (now - lastProgressEmitMs >= 100L || totalSentAcrossChunks >= totalBytes) {
                            lastProgressEmitMs = now
                            progressCallback(totalSentAcrossChunks, totalBytes)
                        }
                    }

                    // A short read means the source ended early. Padding that gap with zeros would flash a
                    // truncated image as if it were complete (audit U02): only the alignment tail may be padded.
                    if (bytesUploadedThisSlice != sliceDataBytes) {
                        wire.abandonDataPhase()
                        return@withLock FastbootResponse(ResponseType.ERROR,
                            "Source ended early in chunk ${sliceIndex + 1}: read $bytesUploadedThisSlice of $sliceDataBytes bytes - nothing was committed")
                    }
                    // Pad remaining bytes up to chunkAlignedDataBytes with zeros (per AOSP libsparse format)
                    if (bytesUploadedThisSlice < chunkAlignedDataBytes && connected) {
                        val zeroPad = ByteArray(minOf(FastbootConstants.BULK_CHUNK_SIZE.toLong(), chunkAlignedDataBytes - bytesUploadedThisSlice).toInt())
                        while (bytesUploadedThisSlice < chunkAlignedDataBytes && connected) {
                            val toPad = minOf(zeroPad.size.toLong(), chunkAlignedDataBytes - bytesUploadedThisSlice).toInt()
                            if (!writeBulkBuffer(zeroPad, 0, toPad)) {
                                wire.abandonDataPhase()
                                return@withLock FastbootResponse(ResponseType.ERROR, "Failed streaming chunk padding ${sliceIndex + 1} to USB")
                            }
                            bytesUploadedThisSlice += toPad
                        }
                    }

                    if (bytesUploadedThisSlice != chunkAlignedDataBytes) {
                        wire.abandonDataPhase()
                        return@withLock FastbootResponse(ResponseType.ERROR, "Incomplete sparse slice ${sliceIndex + 1}")
                    }

                    // 4. Acknowledge download, then flash it under the SAME lock: nothing may change the device's
                    //    download buffer between the two commands (audit A10).
                    val ack = wire.finishDownloadLocked(cancelled)
                    if (!ack.isSuccess) {
                        return@withLock ack
                    }
                    wire.sendCommandLocked("${FastbootConstants.CMD_FLASH}$partition", FastbootConstants.FLASH_TIMEOUT_MS, cancelled, infoCallback)
                }
            } catch (e: CancellationException) {
                wire.abandonDataPhase()
                throw e
            } catch (e: Exception) {
                wire.abandonDataPhase()
                FastbootResponse(ResponseType.ERROR, "Chunk ${sliceIndex + 1} error: ${e.message}")
            } finally {
                try { inStream.close() } catch (_: Exception) {}
            }

            if (!dlAckResp.isSuccess) {
                return@withContext dlAckResp
            }
        }

        FastbootResponse(ResponseType.OKAY, "Chunked flash successful")
    }

    private class UsbBulkOutputStream(
        private val bufferSize: Int = FastbootConstants.BULK_CHUNK_SIZE,
        private val onBytesSent: (Int) -> Unit = {},
        private val writeBlock: (buffer: ByteArray, offset: Int, length: Int) -> Boolean
    ) : OutputStream() {
        private val buf = ByteArray(bufferSize)
        private var count = 0

        override fun write(b: Int) {
            buf[count++] = b.toByte()
            if (count == bufferSize) {
                flushBuffer()
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var currOff = off
            var rem = len
            while (rem > 0) {
                val space = bufferSize - count
                val toCopy = minOf(space, rem)
                System.arraycopy(b, currOff, buf, count, toCopy)
                count += toCopy
                currOff += toCopy
                rem -= toCopy
                if (count == bufferSize) {
                    flushBuffer()
                }
            }
        }

        private fun flushBuffer() {
            if (count > 0) {
                val toWrite = count
                count = 0
                val ok = writeBlock(buf, 0, toWrite)
                if (!ok) {
                    throw IOException("USB bulk write failed ($toWrite bytes)")
                }
                onBytesSent(toWrite)
            }
        }

        override fun flush() {
            flushBuffer()
        }
    }

    private suspend fun flashSparsePlan(
        partition: String,
        slices: List<SparseChunkHelper.SparseSlicePlan>,
        totalBytes: Long,
        openStream: () -> InputStream?,
        progressCallback: (bytesSent: Long, totalBytes: Long) -> Unit,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        UniLogger.log("flashSparsePlan START: partition=$partition, totalBytes=$totalBytes, slices=${slices.size}")
        var totalSentAcrossChunks = 0L
        var lastProgressEmitMs = 0L

        for (slice in slices) {
            if (!connected) {
                val err = "Device disconnected during chunk flash"
                UniLogger.logError(err)
                return@withContext FastbootResponse(ResponseType.ERROR, err)
            }

            infoCallback("Flashing chunk ${slice.sliceIndex + 1}/${slices.size} of $partition...")
            UniLogger.log("Flashing slice ${slice.sliceIndex + 1}/${slices.size}: wireBytes=${slice.wireBytes}, startBlock=${slice.startBlock}, sliceBlocks=${slice.sliceBlocks}, chunkCount=${slice.chunks.size}")

            val sliceHeaderBytes = SparseChunkHelper.createSliceSparseHeader(
                totalBlks = slice.startBlock + slice.sliceBlocks,
                totalChunks = slice.chunks.size + (if (slice.startBlock > 0L) 1 else 0),
                blkSz = slice.blkSz,
                startBlock = slice.startBlock
            )

            val inStream = openStream() ?: run {
                val err = "Cannot open stream at chunk ${slice.sliceIndex + 1}"
                UniLogger.logError(err)
                return@withContext FastbootResponse(ResponseType.ERROR, err)
            }

            val dlAckResp: FastbootResponse = try {
                val bufferedStream = if (inStream is BufferedInputStream) inStream else BufferedInputStream(inStream, FastbootConstants.STREAM_BUFFER_SIZE)

                val ctx = currentCoroutineContext()
                val cancelled = { !ctx.isActive }
                mutex.withLock {
                    if (!connected) {
                        return@withLock FastbootResponse(ResponseType.ERROR, "Device disconnected")
                    }

                    // 1. download:<size> for this slice; the device must answer DATA for exactly that size
                    val dlResp = wire.startDownloadLocked(slice.wireBytes, cancelled)
                    UniLogger.log("Slice ${slice.sliceIndex + 1} download response: [${dlResp.type}] ${dlResp.payload}")
                    if (dlResp.type != ResponseType.DATA) {
                        return@withLock dlResp
                    }

                    // 2. Stream data continuously through UsbBulkOutputStream to prevent premature short packets
                    var sliceBytesSent = 0L
                    val usbOut = UsbBulkOutputStream(
                        bufferSize = FastbootConstants.BULK_CHUNK_SIZE,
                        onBytesSent = { written ->
                            sliceBytesSent += written
                            totalSentAcrossChunks += written
                            val now = System.currentTimeMillis()
                            if (now - lastProgressEmitMs >= 100L || totalSentAcrossChunks >= totalBytes) {
                                lastProgressEmitMs = now
                                progressCallback(totalSentAcrossChunks, totalBytes)
                            }
                        },
                        writeBlock = { buf, off, len ->
                            ctx.ensureActive()
                            writeBulkBuffer(buf, off, len)
                        }
                    )

                    // Write sparse header into output stream buffer
                    usbOut.write(sliceHeaderBytes)

                    var currentStreamPos = 0L
                    val readBuffer = ByteArray(FastbootConstants.BULK_CHUNK_SIZE)
                    val skipScratch = ByteArray(16 * 1024)

                    // 3. For each planned chunk in slice:
                    for ((chunkIdx, chunk) in slice.chunks.withIndex()) {
                        // Write 12-byte chunk header
                        val chunkHdr = SparseChunkHelper.createChunkHeader(chunk.chunkType, chunk.chunkBlocks, chunk.totalSz)
                        usbOut.write(chunkHdr)

                        // Seek/skip to chunk data offset if needed
                        if (currentStreamPos < chunk.dataStreamOffset) {
                            val toSkip = chunk.dataStreamOffset - currentStreamPos
                            var skipped = 0L
                            while (skipped < toSkip) {
                                val s = bufferedStream.skip(toSkip - skipped)
                                if (s <= 0) {
                                    val r = bufferedStream.read(skipScratch, 0, minOf(skipScratch.size.toLong(), toSkip - skipped).toInt())
                                    if (r <= 0) {
                                        throw IOException("Stream EOF during skip to offset ${chunk.dataStreamOffset} (skipped $skipped / $toSkip)")
                                    }
                                    skipped += r
                                } else {
                                    skipped += s
                                }
                            }
                            currentStreamPos = chunk.dataStreamOffset
                        }

                        // Stream chunk data bytes
                        var chunkBytesSent = 0L
                        while (chunkBytesSent < chunk.dataLength && connected) {
                            val toRead = minOf(readBuffer.size.toLong(), chunk.dataLength - chunkBytesSent).toInt()
                            val r = readFullyUpTo(bufferedStream, readBuffer, 0, toRead)
                            if (r <= 0) {
                                throw IOException("Stream EOF reading chunk data: read $chunkBytesSent of ${chunk.dataLength} bytes in chunk $chunkIdx")
                            }
                            usbOut.write(readBuffer, 0, r)
                            chunkBytesSent += r
                            currentStreamPos += r
                        }
                    }

                    // Flush all remaining buffered bytes to USB
                    usbOut.flush()

                    UniLogger.log("Slice ${slice.sliceIndex + 1} stream complete. Uploaded $sliceBytesSent wire bytes. Awaiting fastboot ack...")

                    // 4. Acknowledge download, then flash it under the SAME lock (audit A10)
                    val ackResp = wire.finishDownloadLocked(cancelled)
                    UniLogger.log("Slice ${slice.sliceIndex + 1} ack: [${ackResp.type}] ${ackResp.payload}")
                    if (!ackResp.isSuccess) {
                        return@withLock ackResp
                    }
                    UniLogger.log("CMD >> ${FastbootConstants.CMD_FLASH}$partition")
                    val flashResp = wire.sendCommandLocked("${FastbootConstants.CMD_FLASH}$partition", FastbootConstants.FLASH_TIMEOUT_MS, cancelled, infoCallback)
                    UniLogger.log("CMD << [${flashResp.type}] ${flashResp.payload}")
                    flashResp
                }
            } catch (e: CancellationException) {
                wire.abandonDataPhase()
                throw e
            } catch (e: Exception) {
                wire.abandonDataPhase()
                val detail = lastUsbFailureDetail.ifBlank { e.message ?: "unknown" }
                val errMsg = "Chunk ${slice.sliceIndex + 1} error: $detail"
                UniLogger.logError(errMsg, e)
                FastbootResponse(ResponseType.ERROR, errMsg)
            } finally {
                try { inStream.close() } catch (_: Exception) {}
            }

            if (!dlAckResp.isSuccess) {
                return@withContext dlAckResp
            }
        }

        UniLogger.log("flashSparsePlan completed successfully for $partition")
        FastbootResponse(ResponseType.OKAY, "Chunked flash successful")
    }

    override suspend fun erasePartition(
        partition: String,
        infoCallback: (String) -> Unit
    ): FastbootResponse = withContext(Dispatchers.IO) {
        sendCommand("${FastbootConstants.CMD_ERASE}$partition", FastbootConstants.ERASE_TIMEOUT_MS, infoCallback)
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
        sendCommand(cmd, FastbootConstants.DEFAULT_TIMEOUT_MS, infoCallback)
    }

    override suspend fun setActiveSlot(slot: String): FastbootResponse = withContext(Dispatchers.IO) {
        val cleanSlot = slot.removePrefix("_").lowercase()
        sendCommand("${FastbootConstants.CMD_SET_ACTIVE}$cleanSlot", FastbootConstants.DEFAULT_TIMEOUT_MS)
    }

    override suspend fun getVariable(name: String): String? = withContext(Dispatchers.IO) {
        val resp = sendCommand("${FastbootConstants.CMD_GETVAR}$name", FastbootConstants.FAST_QUERY_TIMEOUT_MS)
        if (resp.isSuccess) resp.payload else null
    }

    override suspend fun fetchDeviceInfo(): DeviceInfo = withContext(Dispatchers.IO) {
        var protocolReplied = false

        suspend fun queryVar(name: String): String? {
            val resp = try {
                sendCommand("${FastbootConstants.CMD_GETVAR}$name", FastbootConstants.FAST_QUERY_TIMEOUT_MS)
            } catch (ce: CancellationException) {
                throw ce   // a cancelled probe must stop here, not go on to publish the device
            } catch (_: Exception) {
                return null
            }
            if (resp.type == ResponseType.OKAY || resp.type == ResponseType.FAIL) {
                protocolReplied = true
            }
            return if (resp.isSuccess) resp.payload else null
        }

        val isUserspaceStr = queryVar("is-userspace")
        val product = queryVar("product") ?: queryVar("variant")
        val version = queryVar("version-bootloader") ?: queryVar("version")
        // If basic vars didn't even get an OKAY/FAIL Fastboot reply, this is NOT Bootloader/Fastbootd!
        if (!protocolReplied) {
            val unverified = DeviceInfo(
                productName = "Unknown",
                serialNumber = serialNumber,
                isVerifiedFastboot = false
            )
            // A slow refresh of an already verified device must not turn it into "disconnected" (audit A9).
            if (cachedDeviceInfo?.isVerifiedFastboot != true) cachedDeviceInfo = unverified
            return@withContext unverified
        }

        val currentSlot = queryVar("current-slot") ?: "none"
        val slotCountStr = queryVar("slot-count")
        val maxDownloadSizeStr = queryVar("max-download-size")

        val info = DeviceInfo(
            productName = product?.takeIf { it.isNotBlank() } ?: "Fastboot Device",
            bootloaderVersion = version?.takeIf { it.isNotBlank() } ?: "Bootloader",
            currentSlot = currentSlot,
            slotCount = slotCountStr?.toIntOrNull() ?: 1,
            isUserspace = isUserspaceStr?.equals("yes", ignoreCase = true) == true,
            isAdbMode = false,
            maxDownloadSize = parseHexOrDec(maxDownloadSizeStr),
            serialNumber = serialNumber,
            isVerifiedFastboot = true
        )
        cachedDeviceInfo = info
        info
    }

    private fun parseHexOrDec(str: String?): Long {
        if (str == null) return 0L
        val clean = str.trim()
        return if (clean.startsWith("0x", ignoreCase = true)) {
            clean.substring(2).toLongOrNull(16) ?: 0L
        } else {
            clean.toLongOrNull() ?: 0L
        }
    }

    override fun close() {
        if (!wire.connected && closed) return
        wire.connected = false
        // Reads and writes are sliced (<= 0.5 s / one chunk), so the owner of the lock leaves quickly once `connected`
        // is false. Release the native handle only after it has, never underneath a running bulkTransfer (audit A6).
        Thread({
            var owned = wire.mutex.tryLock()
            var waited = 0
            while (!owned && waited < 3000) {
                try { Thread.sleep(25) } catch (_: InterruptedException) { break }
                waited += 25
                owned = wire.mutex.tryLock()
            }
            try {
                connection.releaseInterface(usbInterface)
                connection.close()
            } catch (_: Exception) {
            } finally {
                closed = true
                // Only a lock this thread got: unlocking the running owner's lock would make its withLock throw.
                if (owned) wire.mutex.unlock()
            }
        }, "fastboot-close").apply { isDaemon = true }.start()
    }

    @Volatile private var closed = false
}
