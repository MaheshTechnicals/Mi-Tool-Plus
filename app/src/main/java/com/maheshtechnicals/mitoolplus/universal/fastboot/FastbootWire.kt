package com.maheshtechnicals.mitoolplus.universal.fastboot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

/** Two bulk pipes of one fastboot interface. Lengths are always from offset 0 (see [FastbootWire.transferBulkOut]). */
internal interface BulkLink {
    val outMaxPacket: Int
    val inMaxPacket: Int
    /** @return bytes accepted, or a negative value on error / timeout (Android does not report a partial count). */
    fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int
    /** @return bytes read, 0 for a zero-length packet, or a negative value on error / timeout. */
    fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int
}

/**
 * The fastboot wire protocol over a [BulkLink], independent of Android classes so it can be unit-tested.
 *
 * Safety rules (audit A1/A4/A5/A6):
 *  - A failed or timed-out bulk write is never re-sent inside a data phase, because Android cannot tell how many bytes
 *    the device already took; the transfer is abandoned and the link is marked out of sync instead.
 *  - A command timeout, an abandoned data phase or a cancellation marks the link out of sync. Before the next command the
 *    abandoned data phase is completed with zero padding, the reply the last command still owes is read (a busy bootloader
 *    can answer long after the host gave up) and the pipe is drained, so a late reply can never be taken as the answer to
 *    a different command. Nothing new is sent while that reply is missing.
 *  - The `DATA` size must equal the requested size and the size must fit the 8 hex digits of the protocol.
 *  - Reads are done in short slices so that cancellation is noticed within about half a second.
 */
internal class FastbootWire(
    private val link: BulkLink,
    private val pause: (Long) -> Unit = { ms -> try { Thread.sleep(ms) } catch (_: InterruptedException) {} },
    private val clock: () -> Long = System::currentTimeMillis
) {
    val mutex = Mutex()

    @Volatile var connected: Boolean = true
    @Volatile var activeBulkChunkSize: Int = FastbootConstants.BULK_CHUNK_SIZE
    @Volatile var lastUsbFailureDetail: String = ""

    @Volatile private var needsResync = false
    @Volatile private var pendingDataRemaining = 0L
    @Volatile private var dataPhaseWritten = 0L
    /** A command went out and its terminal reply has not been read (timeout or cancellation). */
    @Volatile private var replyOutstanding = false
    @Volatile private var outstandingTimeoutMs = 0
    /** The outstanding reply answers `download:`, so a late `DATA` means the device now waits for the bytes. */
    @Volatile private var outstandingIsDownload = false
    private var outScratch: ByteArray? = null

    val isOutOfSync: Boolean get() = needsResync

    fun transferBulkOut(bytes: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (offset == 0) return link.bulkOut(bytes, length, timeoutMs)
        var scratch = outScratch
        if (scratch == null || scratch.size < length) {
            scratch = ByteArray(maxOf(length, FastbootConstants.BULK_CHUNK_SIZE))
            outScratch = scratch
        }
        System.arraycopy(bytes, offset, scratch, 0, length)
        return link.bulkOut(scratch, length, timeoutMs)
    }

    /** Short command packet with one settle retry. Never raw CLEAR_FEATURE(ENDPOINT_HALT). */
    fun sendCommandPacket(cmdBytes: ByteArray, timeoutMs: Int): Int {
        var sent = transferBulkOut(cmdBytes, 0, cmdBytes.size, timeoutMs)
        if (sent < 0 && connected) {
            pause(15)
            sent = transferBulkOut(cmdBytes, 0, cmdBytes.size, timeoutMs)
        }
        if (sent < 0) lastUsbFailureDetail = "cmd bulkTransfer=$sent (len=${cmdBytes.size})"
        return sent
    }

    fun readFullyUpTo(stream: InputStream, dest: ByteArray, offset: Int, maxBytes: Int): Int {
        var total = 0
        while (total < maxBytes) {
            val r = stream.read(dest, offset + total, maxBytes - total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    /** Starts accounting for a new data phase (after the device answered `DATA`). */
    fun beginDataPhase(declared: Long) {
        pendingDataRemaining = declared
        dataPhaseWritten = 0L
    }

    /** The device has acknowledged a complete data phase. */
    fun endDataPhase() {
        pendingDataRemaining = 0L
        dataPhaseWritten = 0L
    }

    /** Gives up on the current transfer. The next command first re-synchronises the link. Safe to call more than once. */
    fun abandonDataPhase() {
        pendingDataRemaining = owedDataBytes()
        dataPhaseWritten = 0L
        needsResync = true
    }

    private fun owedDataBytes(): Long = (pendingDataRemaining - dataPhaseWritten).coerceAtLeast(0L)

    private fun expectLateReply(timeoutMs: Int) {
        needsResync = true
        replyOutstanding = true
        outstandingTimeoutMs = timeoutMs
    }

    /**
     * Writes [length] bytes. A failure is final for this data phase: only when no byte of the phase has been confirmed and
     * the failure came back quickly (a submit-level error, not a 20 s timeout) is a smaller chunk size tried.
     */
    fun writeBulkBuffer(buffer: ByteArray, startOffset: Int, length: Int): Boolean {
        var pos = 0
        var settleRetries = 0
        while (pos < length && connected) {
            val chunkLen = minOf(activeBulkChunkSize, length - pos)
            val started = clock()
            val written = transferBulkOut(buffer, startOffset + pos, chunkLen, FastbootConstants.BULK_WRITE_TIMEOUT_MS)
            if (written > 0) {
                pos += written
                dataPhaseWritten += written
                continue
            }
            val quick = clock() - started < QUICK_FAILURE_MS
            val nothingSentYet = pos == 0 && dataPhaseWritten == 0L
            val next = FastbootUsbDevice.nextFallbackChunkSize(activeBulkChunkSize, link.outMaxPacket)
            if (nothingSentYet && quick) {
                if (next != null) {
                    activeBulkChunkSize = next
                    pause(15)
                    continue
                }
                if (settleRetries < 1) {
                    settleRetries++
                    pause(40)
                    continue
                }
            }
            lastUsbFailureDetail = "bulkTransfer=$written at $pos/$length (chunk=$activeBulkChunkSize, maxPkt=${link.outMaxPacket})"
            // Use a smaller chunk for the NEXT transfer, never re-send inside this one.
            if (next != null) activeBulkChunkSize = next
            return false
        }
        return pos == length
    }

    /**
     * Reads one terminal response. INFO / TEXT lines go to [infoCallback] and restart the wait. On timeout the link is
     * marked out of sync because the reply may still arrive later.
     */
    fun readResponse(
        timeoutMs: Int,
        cancelled: () -> Boolean = NEVER,
        infoCallback: (String) -> Unit = {}
    ): FastbootResponse {
        val buffer = ByteArray(maxOf(link.inMaxPacket, 512))
        var deadline = clock() + timeoutMs
        while (connected) {
            if (cancelled()) {
                expectLateReply(timeoutMs)
                throw CancellationException("Cancelled while waiting for the device")
            }
            val now = clock()
            val remaining = deadline - now
            if (remaining <= 0) {
                expectLateReply(timeoutMs)
                return FastbootResponse(ResponseType.TIMEOUT, "USB read timeout (${timeoutMs}ms)")
            }
            val slice = minOf(remaining, READ_SLICE_MS.toLong()).toInt()
            val before = clock()
            val bytesRead = link.bulkIn(buffer, buffer.size, slice)
            if (bytesRead < 0) {
                // Android returns -1 for both "timed out" and "failed". A failure that comes back well before the
                // slice has elapsed is a real error, not a quiet pipe.
                if (clock() - before >= slice - SLICE_TOLERANCE_MS) continue
                needsResync = true
                return FastbootResponse(ResponseType.TIMEOUT, "USB read error (code=$bytesRead)")
            }
            if (bytesRead == 0) continue

            val prefix = String(buffer, 0, minOf(4, bytesRead), StandardCharsets.US_ASCII)
            val payload = if (bytesRead > 4) String(buffer, 4, bytesRead - 4, StandardCharsets.UTF_8).trim() else ""
            when (prefix) {
                FastbootConstants.RESPONSE_INFO, FastbootConstants.RESPONSE_TEXT -> {
                    infoCallback(payload)
                    deadline = clock() + timeoutMs
                }
                FastbootConstants.RESPONSE_OKAY -> return terminal(FastbootResponse(ResponseType.OKAY, payload))
                FastbootConstants.RESPONSE_FAIL -> return terminal(FastbootResponse(ResponseType.FAIL, payload))
                FastbootConstants.RESPONSE_DATA -> {
                    val size = payload.take(8).toLongOrNull(16) ?: 0L
                    return terminal(FastbootResponse(ResponseType.DATA, payload, size))
                }
                else -> {
                    val raw = String(buffer, 0, bytesRead, StandardCharsets.UTF_8).trim()
                    return when {
                        raw.startsWith(FastbootConstants.RESPONSE_OKAY) ->
                            terminal(FastbootResponse(ResponseType.OKAY, raw.removePrefix("OKAY").trim()))
                        raw.startsWith(FastbootConstants.RESPONSE_FAIL) ->
                            terminal(FastbootResponse(ResponseType.FAIL, raw.removePrefix("FAIL").trim()))
                        raw.startsWith(FastbootConstants.RESPONSE_DATA) -> {
                            val hexSize = raw.removePrefix("DATA").take(8)
                            terminal(FastbootResponse(ResponseType.DATA, hexSize, hexSize.toLongOrNull(16) ?: 0L))
                        }
                        else -> FastbootResponse(ResponseType.TEXT, raw)
                    }
                }
            }
        }
        return FastbootResponse(ResponseType.ERROR, "Device disconnected during read")
    }

    private fun terminal(response: FastbootResponse): FastbootResponse {
        replyOutstanding = false
        return response
    }

    /**
     * Brings the link back to an idle state after a timeout, an abandoned data phase or a cancellation: hands an abandoned
     * download its remaining bytes, reads the reply the last command still owes and drains the pipe. Caller holds [mutex].
     * @param callerTimeoutMs how long the next command would wait; the late reply is given at least as long.
     * @return false when the device could not be brought back; nothing new may be sent to it then.
     */
    fun resyncLocked(cancelled: () -> Boolean = NEVER, callerTimeoutMs: Int = 0): Boolean {
        if (!needsResync && owedDataBytes() == 0L) return true
        needsResync = true
        var junk = 0
        while (connected) {
            if (owedDataBytes() > 0L && !padDataPhase()) return false
            if (!replyOutstanding) break
            val original = outstandingTimeoutMs
            val reply = try {
                readResponse(maxOf(original, callerTimeoutMs, MIN_LATE_REPLY_WAIT_MS), cancelled)
            } finally {
                outstandingTimeoutMs = original
            }
            when (reply.type) {
                ResponseType.OKAY, ResponseType.FAIL -> break
                // The late answer to `download:`: the device now waits for the data, so complete it with zeros.
                ResponseType.DATA -> if (outstandingIsDownload) beginDataPhase(reply.dataLength) else break
                ResponseType.TEXT -> if (++junk > MAX_DRAIN_READS) return false
                else -> return false
            }
        }
        val sink = ByteArray(maxOf(link.inMaxPacket, 512))
        var quietReads = 0
        var reads = 0
        while (connected && quietReads < 2 && reads < MAX_DRAIN_READS) {
            reads++
            val r = link.bulkIn(sink, sink.size, DRAIN_READ_MS)
            if (r <= 0) quietReads++ else quietReads = 0
        }
        if (!connected) return false
        needsResync = false
        return true
    }

    /** Hands an abandoned download the bytes the device still waits for. @return false when it is still waiting. */
    private fun padDataPhase(): Boolean {
        // The bytes already taken by a failed write are unknown, so this may overshoot by one write; the extra bytes only
        // produce a harmless FAIL that is drained afterwards.
        val zeros = ByteArray(4096)
        var remaining = owedDataBytes()
        dataPhaseWritten = 0L
        pendingDataRemaining = remaining
        while (remaining > 0L && connected) {
            val n = minOf(zeros.size.toLong(), remaining).toInt()
            val w = link.bulkOut(zeros, n, RESYNC_WRITE_TIMEOUT_MS)
            if (w <= 0) break
            remaining -= w
            pendingDataRemaining = remaining
        }
        if (remaining > 0L) {
            // A device that took part of the failed write may already have everything and only wait for its reply to be read.
            if (!replyArrived()) return false
            pendingDataRemaining = 0L
            replyOutstanding = false
            return true
        }
        expectLateReply(FastbootConstants.DOWNLOAD_TIMEOUT_MS)
        outstandingIsDownload = false
        return true
    }

    private fun replyArrived(): Boolean {
        val sink = ByteArray(maxOf(link.inMaxPacket, 512))
        val read = link.bulkIn(sink, sink.size, DRAIN_READ_MS)
        if (read < 4) return false
        val prefix = String(sink, 0, 4, StandardCharsets.US_ASCII)
        return prefix == FastbootConstants.RESPONSE_OKAY || prefix == FastbootConstants.RESPONSE_FAIL
    }

    /** Sends [command] and reads its response. Caller holds [mutex]. */
    fun sendCommandLocked(
        command: String,
        timeoutMs: Int,
        cancelled: () -> Boolean = NEVER,
        infoCallback: (String) -> Unit = {}
    ): FastbootResponse {
        if (!connected) return FastbootResponse(ResponseType.ERROR, "Device not connected")
        if (!resyncLocked(cancelled, timeoutMs)) {
            return FastbootResponse(ResponseType.ERROR, OUT_OF_SYNC_MESSAGE)
        }
        val cmdBytes = command.toByteArray(StandardCharsets.US_ASCII)
        val sent = sendCommandPacket(cmdBytes, timeoutMs)
        if (sent < 0) return FastbootResponse(ResponseType.ERROR, "USB write failed ($sent) for $command")
        outstandingIsDownload = command.startsWith(FastbootConstants.CMD_DOWNLOAD)
        return try {
            readResponse(timeoutMs, cancelled, infoCallback)
        } catch (e: CancellationException) {
            needsResync = true
            throw e
        }
    }

    /**
     * Starts a download: sends `download:<size>` and checks that the device answered `DATA` for exactly that many bytes.
     * Caller holds [mutex]. On success the data phase is open; finish it with [finishDownloadLocked].
     */
    fun startDownloadLocked(totalBytes: Long, cancelled: () -> Boolean = NEVER): FastbootResponse {
        if (!connected) return FastbootResponse(ResponseType.ERROR, "Device not connected")
        if (totalBytes <= 0L || totalBytes > MAX_DOWNLOAD_BYTES) {
            return FastbootResponse(ResponseType.ERROR, "Cannot download $totalBytes bytes in one transfer (limit is 4 GiB)")
        }
        if (!resyncLocked(cancelled, FastbootConstants.DEFAULT_TIMEOUT_MS)) {
            return FastbootResponse(ResponseType.ERROR, OUT_OF_SYNC_MESSAGE)
        }
        val cmd = "${FastbootConstants.CMD_DOWNLOAD}${String.format("%08x", totalBytes)}".toByteArray(StandardCharsets.US_ASCII)
        val sent = sendCommandPacket(cmd, FastbootConstants.DEFAULT_TIMEOUT_MS)
        if (sent < 0) return FastbootResponse(ResponseType.ERROR, "USB download command failed ($sent)")
        outstandingIsDownload = true
        val response = try {
            readResponse(FastbootConstants.DEFAULT_TIMEOUT_MS, cancelled)
        } catch (e: CancellationException) {
            needsResync = true
            throw e
        }
        if (response.type == ResponseType.OKAY) {
            // `download:` is only ever answered with DATA or FAIL: this OKAY belongs to something else.
            needsResync = true
            return FastbootResponse(ResponseType.ERROR, "The device answered OKAY instead of DATA - nothing was flashed")
        }
        if (response.type != ResponseType.DATA) return response
        if (response.dataLength != totalBytes) {
            // The device now waits for a different byte count than the host holds; complete it before the next command.
            pendingDataRemaining = response.dataLength.coerceAtLeast(0L)
            dataPhaseWritten = 0L
            needsResync = true
            return FastbootResponse(
                ResponseType.ERROR,
                "The device asked for ${response.dataLength} bytes instead of $totalBytes - nothing was flashed"
            )
        }
        beginDataPhase(totalBytes)
        return response
    }

    /** Reads the final acknowledgement of a completed data phase. Caller holds [mutex]. */
    fun finishDownloadLocked(cancelled: () -> Boolean = NEVER): FastbootResponse {
        endDataPhase()
        return try {
            readResponse(FastbootConstants.DOWNLOAD_TIMEOUT_MS, cancelled)
        } catch (e: CancellationException) {
            needsResync = true
            throw e
        }
    }

    /** Streams [stream] to the device as one download and returns its acknowledgement. Caller holds [mutex]. */
    suspend fun downloadLocked(
        stream: InputStream,
        totalBytes: Long,
        progressCallback: (bytesSent: Long, totalBytes: Long) -> Unit
    ): FastbootResponse {
        val ctx = currentCoroutineContext()
        val cancelled = { !ctx.isActive }
        val start = startDownloadLocked(totalBytes, cancelled)
        if (start.type != ResponseType.DATA) return start

        val bufferedStream = if (stream is BufferedInputStream) stream else BufferedInputStream(stream, FastbootConstants.STREAM_BUFFER_SIZE)
        val buffer = ByteArray(FastbootConstants.BULK_CHUNK_SIZE)
        var uploaded = 0L
        var lastEmit = 0L
        try {
            while (uploaded < totalBytes && connected) {
                ctx.ensureActive()
                val toRead = minOf(activeBulkChunkSize.toLong(), buffer.size.toLong(), totalBytes - uploaded).toInt()
                val readNow = readFullyUpTo(bufferedStream, buffer, 0, toRead)
                if (readNow <= 0) break
                if (!writeBulkBuffer(buffer, 0, readNow)) {
                    abandonDataPhase()
                    val detail = lastUsbFailureDetail.ifBlank { "transfer interrupted" }
                    return FastbootResponse(ResponseType.ERROR, "USB write failed at $uploaded/$totalBytes ($detail)")
                }
                uploaded += readNow
                val now = clock()
                if (now - lastEmit >= 100L || uploaded >= totalBytes) {
                    lastEmit = now
                    progressCallback(uploaded, totalBytes)
                }
            }
        } catch (e: CancellationException) {
            abandonDataPhase()
            throw e
        } catch (e: Exception) {
            abandonDataPhase()
            return FastbootResponse(ResponseType.ERROR, "Exception during download: ${e.message}")
        }
        if (uploaded < totalBytes) {
            abandonDataPhase()
            return FastbootResponse(ResponseType.ERROR, "File stream ended prematurely: sent $uploaded of $totalBytes bytes")
        }
        return finishDownloadLocked(cancelled)
    }

    companion object {
        val NEVER: () -> Boolean = { false }
        const val MAX_DOWNLOAD_BYTES = 0xFFFFFFFFL
        private const val READ_SLICE_MS = 500
        private const val SLICE_TOLERANCE_MS = 100
        private const val QUICK_FAILURE_MS = 2_000L
        private const val DRAIN_READ_MS = 150
        private const val MAX_DRAIN_READS = 40
        private const val RESYNC_WRITE_TIMEOUT_MS = 2_000
        private const val MIN_LATE_REPLY_WAIT_MS = 5_000
        private const val OUT_OF_SYNC_MESSAGE =
            "The device is out of sync: it has not finished the interrupted command. Wait and try again, or unplug and reconnect it."
    }
}
