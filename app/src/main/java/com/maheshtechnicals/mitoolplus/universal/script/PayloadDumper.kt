/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.script

import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import com.github.luben.zstd.ZstdInputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.BasicArrayCache
import org.tukaani.xz.SingleXZInputStream
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * High-performance, multi-threaded pure-Kotlin parser and extractor for Android OTA payload.bin.
 * Built following the architecture of otaripper:
 * - Zero-Copy extraction directly from ZIP FileChannel (no intermediate payload.bin written to disk).
 * - Instant ZERO/DISCARD extent bypass (sparse zero guarantee by filesystem pre-allocation).
 * - Lock-free multi-core parallel reads using NIO FileChannel.
 * - Single-extent streaming decompression straight into output disk channels.
 * - BasicArrayCache memory pooling to eliminate JVM GC thrashing.
 * - Real-time granular operation progress reporting so large partitions never appear frozen.
 * - Native Zstandard (ZSTD), XZ, BZip2, and Raw support with magic-byte auto-detection.
 */
object PayloadDumper {

    const val PAYLOAD_MAGIC = 0x43724155 // "CrAU"

    // Global reusable BasicArrayCache for genuine LZMA2/XZ buffer pooling
    private val xzArrayCache = BasicArrayCache.getInstance()

    interface PayloadSource : AutoCloseable {
        val totalSize: Long
        fun readFully(position: Long, dest: ByteArray, length: Int = dest.size)
    }

    class ChannelPayloadSource(
        private val channel: FileChannel,
        private val baseOffset: Long,
        override val totalSize: Long
    ) : PayloadSource {
        override fun readFully(position: Long, dest: ByteArray, length: Int) {
            // Never read past the payload entry into the next zip entry / central directory (audit C5).
            if (position < 0L || position > totalSize - length) {
                throw EOFException("Read of $length bytes at $position lies outside the payload ($totalSize bytes)")
            }
            val buf = ByteBuffer.wrap(dest, 0, length)
            var currentPos = baseOffset + position
            while (buf.hasRemaining()) {
                val read = channel.read(buf, currentPos)
                if (read <= 0) throw EOFException("Unexpected EOF while reading payload channel at $currentPos")
                currentPos += read
            }
        }
        override fun close() {
            // Channel lifetime is managed by caller
        }
    }

    class FilePayloadSource(file: File) : PayloadSource {
        private val channel: FileChannel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
        override val totalSize: Long = file.length()
        override fun readFully(position: Long, dest: ByteArray, length: Int) {
            val buf = ByteBuffer.wrap(dest, 0, length)
            var currentPos = position
            while (buf.hasRemaining()) {
                val read = channel.read(buf, currentPos)
                if (read <= 0) throw EOFException("Unexpected EOF while reading payload file at $currentPos")
                currentPos += read
            }
        }
        override fun close() {
            channel.close()
        }
    }

    data class Extent(val startBlock: Long, val numBlocks: Long)

    data class InstallOperation(
        val type: Int, // 0: REPLACE, 1: REPLACE_BZ, 6: ZERO, 7: DISCARD, 8: REPLACE_XZ, 14: REPLACE_ZSTD
        val dataOffset: Long,
        val dataLength: Long,
        val dstExtents: List<Extent>,
        val dataSha256Hash: ByteArray = ByteArray(0)
    )

    data class PartitionInfo(
        val name: String,
        val size: Long,
        val operations: List<InstallOperation>,
        val sha256Hash: ByteArray = ByteArray(0)
    )

    data class Manifest(
        val blockSize: Long,
        val partitions: List<PartitionInfo>,
        val partialUpdate: Boolean = false
    )

    data class PartitionSummary(
        val name: String,
        val sizeBytes: Long
    )

    class NonSequentialPayloadException(message: String) : Exception(message)

    data class PayloadProgressSnapshot(
        val completedFiles: Int,
        val totalFiles: Int,
        val bytesExtracted: Long,
        val totalBytes: Long,
        val speedMbPerSec: Double,
        val overallPercent: Int,
        val activeWorkers: List<ActiveExtractionWorker>,
        val partitions: List<UnpackItem> = emptyList()
    )

    private data class PayloadHeader(
        val fileFormatVersion: Long,
        val manifestSize: Long,
        val metadataSignatureSize: Int,
        val dataOffsetStart: Long
    )

    private fun readHeaderFromSource(source: PayloadSource): PayloadHeader {
        val headerBuf = ByteArray(24)
        source.readFully(0, headerBuf)
        val bb = ByteBuffer.wrap(headerBuf)
        val magic = bb.getInt()
        if (magic != PAYLOAD_MAGIC) {
            throw IllegalArgumentException("Invalid payload.bin magic: 0x${Integer.toHexString(magic)}")
        }
        val fileFormatVersion = bb.getLong()
        val manifestSize = bb.getLong()
        val metadataSignatureSize = if (fileFormatVersion >= 2L) bb.getInt() else 0
        val manifestOffset = if (fileFormatVersion >= 2L) 24L else 20L
        if (manifestSize <= 0L || manifestSize > 64L * 1024 * 1024) {
            throw IllegalStateException("Invalid manifest size: $manifestSize")
        }
        val dataOffsetStart = manifestOffset + manifestSize + metadataSignatureSize
        return PayloadHeader(
            fileFormatVersion = fileFormatVersion,
            manifestSize = manifestSize,
            metadataSignatureSize = metadataSignatureSize,
            dataOffsetStart = dataOffsetStart
        )
    }

    private fun readExactFromStream(stream: InputStream, size: Int): ByteArray {
        val buf = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = stream.read(buf, offset, size - offset)
            if (read <= 0) throw EOFException("Unexpected EOF while reading payload stream ($offset / $size)")
            offset += read
        }
        return buf
    }

    private fun skipExactFromStream(stream: InputStream, bytesToSkip: Long, isCancelled: () -> Boolean = { false }) {
        var remaining = bytesToSkip
        val scratch = ByteArray(minOf(remaining, 128L * 1024L).toInt().coerceAtLeast(1))
        while (remaining > 0L) {
            if (isCancelled()) throw CancellationException("Extraction cancelled")
            val chunk = minOf(remaining, scratch.size.toLong()).toInt()
            val read = stream.read(scratch, 0, chunk)
            if (read <= 0) throw EOFException("Unexpected EOF while skipping $remaining payload bytes")
            remaining -= read
        }
    }

    /**
     * Reads only the CrAU header + manifest bytes to list partition names and sizes in milliseconds.
     */
    fun inspectPayload(source: PayloadSource): List<PartitionSummary> {
        val hdr = readHeaderFromSource(source)
        val manifestOffset = if (hdr.fileFormatVersion >= 2L) 24L else 20L
        val manifestBytes = ByteArray(hdr.manifestSize.toInt())
        source.readFully(manifestOffset, manifestBytes)
        return parseManifestSummary(manifestBytes)
    }

    fun inspectPayloadFile(payloadFile: File): List<PartitionSummary> {
        return FilePayloadSource(payloadFile).use { inspectPayload(it) }
    }

    fun inspectPayloadFromChannel(
        channel: FileChannel,
        baseOffset: Long,
        totalSize: Long
    ): List<PartitionSummary> {
        return ChannelPayloadSource(channel, baseOffset, totalSize).use { inspectPayload(it) }
    }

    fun inspectPayloadFromStream(stream: InputStream): List<PartitionSummary> {
        val hdrPrefix = readExactFromStream(stream, 20)
        val bb = ByteBuffer.wrap(hdrPrefix)
        val magic = bb.getInt()
        if (magic != PAYLOAD_MAGIC) {
            throw IllegalArgumentException("Invalid payload.bin magic: 0x${Integer.toHexString(magic)}")
        }
        val fileFormatVersion = bb.getLong()
        val manifestSize = bb.getLong()
        if (fileFormatVersion >= 2L) {
            readExactFromStream(stream, 4) // metadata signature size
        }
        if (manifestSize <= 0L || manifestSize > 64L * 1024 * 1024) {
            throw IllegalStateException("Invalid manifest size: $manifestSize")
        }
        val manifestBytes = readExactFromStream(stream, manifestSize.toInt())
        return parseManifestSummary(manifestBytes)
    }

    /**
     * Extracts partition images from a File payload.bin into outputDir using parallel multi-core processing.
     */
    suspend fun extractPayload(
        payloadFile: File,
        outputDir: File,
        targetPartitions: Set<String>? = null,
        isCancelled: () -> Boolean = { false },
        onPartitionLog: (partitionName: String) -> Unit = {},
        onProgress: (partitionName: String, partitionIndex: Int, totalPartitions: Int, percent: Int) -> Unit = { _, _, _, _ -> },
        lowRamDevice: Boolean? = null,
        onSnapshot: ((PayloadProgressSnapshot) -> Unit)? = null
    ): List<File> = withContext(Dispatchers.IO) {
        FilePayloadSource(payloadFile).use { source ->
            extractFromSource(source, outputDir, targetPartitions, isCancelled, onPartitionLog, onProgress, onSnapshot, lowRamDevice)
        }
    }

    /**
     * Extracts partition images directly from a FileChannel at baseOffset (Zero-Copy without intermediate payload.bin).
     */
    suspend fun extractPayloadFromChannel(
        channel: FileChannel,
        baseOffset: Long,
        totalSize: Long,
        outputDir: File,
        targetPartitions: Set<String>? = null,
        isCancelled: () -> Boolean = { false },
        onPartitionLog: (partitionName: String) -> Unit = {},
        onProgress: (partitionName: String, partitionIndex: Int, totalPartitions: Int, percent: Int) -> Unit = { _, _, _, _ -> },
        lowRamDevice: Boolean? = null,
        onSnapshot: ((PayloadProgressSnapshot) -> Unit)? = null
    ): List<File> = withContext(Dispatchers.IO) {
        ChannelPayloadSource(channel, baseOffset, totalSize).use { source ->
            extractFromSource(source, outputDir, targetPartitions, isCancelled, onPartitionLog, onProgress, onSnapshot, lowRamDevice)
        }
    }

    /**
     * Extracts selected partition images sequentially straight from a compressed/non-seekable payload.bin stream
     * without writing multi-gigabyte intermediate payload.bin data to disk.
     */
    suspend fun extractPayloadFromStream(
        stream: InputStream,
        outputDir: File,
        targetPartitions: Set<String>,
        isCancelled: () -> Boolean = { false },
        onPartitionLog: (partitionName: String) -> Unit = {},
        onProgress: (partitionName: String, partitionIndex: Int, totalPartitions: Int, percent: Int) -> Unit = { _, _, _, _ -> },
        onSnapshot: ((PayloadProgressSnapshot) -> Unit)? = null
    ): List<File> = withContext(Dispatchers.IO) {
        outputDir.mkdirs()
        if (isCancelled()) throw CancellationException("Extraction cancelled")

        val hdrPrefix = readExactFromStream(stream, 20)
        val bb = ByteBuffer.wrap(hdrPrefix)
        val magic = bb.getInt()
        if (magic != PAYLOAD_MAGIC) {
            throw IllegalArgumentException("Invalid payload.bin magic: 0x${Integer.toHexString(magic)}")
        }
        val fileFormatVersion = bb.getLong()
        val manifestSize = bb.getLong()
        val metadataSignatureSize = if (fileFormatVersion >= 2L) {
            ByteBuffer.wrap(readExactFromStream(stream, 4)).getInt()
        } else 0
        if (manifestSize <= 0L || manifestSize > 64L * 1024 * 1024) {
            throw IllegalStateException("Invalid manifest size: $manifestSize")
        }
        val manifestBytes = readExactFromStream(stream, manifestSize.toInt())
        if (metadataSignatureSize > 0) {
            skipExactFromStream(stream, metadataSignatureSize.toLong(), isCancelled)
        }

        val manifest = parseManifest(manifestBytes)
        val blockSize = if (manifest.blockSize > 0L) manifest.blockSize else 4096L
        val targetLower = targetPartitions.map { it.lowercase(Locale.US) }.toSet()
        val selectedPartitions = manifest.partitions.filter { it.name.lowercase(Locale.US) in targetLower }
        if (selectedPartitions.isEmpty()) {
            return@withContext emptyList()
        }

        data class StreamOpTask(
            val part: PartitionInfo,
            val op: InstallOperation
        )

        requireFullPayload(selectedPartitions)
        val outFiles = validatePartitionsAndResolveOutputs(outputDir, selectedPartitions, blockSize)
        val stagingNonce = UUID.randomUUID().toString().take(8)
        val stagedFiles = selectedPartitions.associateWith { File(outputDir, ".staging_${stagingNonce}_${it.name}.tmp") }

        val streamOps = mutableListOf<StreamOpTask>()
        for (part in selectedPartitions) {
            for (op in part.operations) {
                if (op.type != 6 && op.type != 7 && op.dataLength > 0L) {
                    streamOps.add(StreamOpTask(part, op))
                }
            }
        }
        streamOps.sortWith(compareBy<StreamOpTask>({ it.op.dataOffset }, { it.op.dataLength }))

        // Verify strictly non-backtracking offset progression before mutating files
        var checkPos = 0L
        var lastOff = -1L
        var lastLen = -1L
        for (task in streamOps) {
            val isSamePrev = task.op.dataOffset == lastOff && task.op.dataLength == lastLen
            if (!isSamePrev && task.op.dataOffset < checkPos) {
                throw NonSequentialPayloadException("Overlapping or out-of-order payload offsets")
            }
            if (!isSamePrev) {
                checkPos = task.op.dataOffset + task.op.dataLength
                lastOff = task.op.dataOffset
                lastLen = task.op.dataLength
            }
        }

        val totalPartitions = selectedPartitions.size
        val totalPayloadBytes = selectedPartitions.sumOf { maxOf(0L, it.size) }.coerceAtLeast(1L)
        val startTime = System.currentTimeMillis()
        var lastEmitMs = 0L
        var highestPct = 0
        val partReportedBytes = linkedMapOf<String, Long>()
        val partCompletedOps = linkedMapOf<String, Int>()
        val partTotalDataOps = selectedPartitions.associate { p ->
            p.name to p.operations.count { it.type != 6 && it.type != 7 && it.dataLength > 0L }
        }
        val channels = linkedMapOf<String, FileChannel>()
        val finishedPartitions = mutableSetOf<String>()

        try {
            selectedPartitions.forEach { part ->
                val file = stagedFiles.getValue(part)
                val ch = FileChannel.open(
                    file.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.READ,
                    StandardOpenOption.TRUNCATE_EXISTING
                )
                if (part.size > 0L) ensureLogicalLength(ch, part.size)
                channels[part.name] = ch
                partReportedBytes[part.name] = 0L
                partCompletedOps[part.name] = 0
                onPartitionLog(part.name)
            }

            fun emitStreamSnapshot(triggerName: String, force: Boolean) {
                val now = System.currentTimeMillis()
                if (!force && now - lastEmitMs < 75L) return
                lastEmitMs = now
                val doneCount = finishedPartitions.size
                val writtenNow = partReportedBytes.values.sum()
                val elapsedSec = maxOf(0.1, (now - startTime) / 1000.0)
                val speedMb = (writtenNow / (1024.0 * 1024.0)) / elapsedSec
                val rawPct = if (doneCount >= totalPartitions) 100 else ((writtenNow * 100L) / totalPayloadBytes).toInt().coerceIn(0, 99)
                highestPct = maxOf(highestPct, rawPct)
                val speedStr = String.format(Locale.US, "%.1f MB/s", speedMb)
                onProgress("$triggerName.img • $speedStr", doneCount, totalPartitions, highestPct)
                if (onSnapshot != null) {
                    val active = selectedPartitions
                        .filter { it.name !in finishedPartitions }
                        .map { p ->
                            val written = partReportedBytes[p.name] ?: 0L
                            val pct = if (p.size > 0L) ((written * 100L) / p.size).toInt().coerceIn(0, 99) else 0
                            ActiveExtractionWorker(
                                partitionName = p.name,
                                fileSizeBytes = maxOf(0L, p.size),
                                bytesWritten = written,
                                percent = pct
                            )
                        }
                    onSnapshot(
                        PayloadProgressSnapshot(
                            completedFiles = doneCount,
                            totalFiles = totalPartitions,
                            bytesExtracted = writtenNow,
                            totalBytes = totalPayloadBytes,
                            speedMbPerSec = speedMb,
                            overallPercent = highestPct,
                            activeWorkers = active,
                            partitions = selectedPartitions.map { p ->
                                val written = partReportedBytes[p.name] ?: 0L
                                val done = p.name in finishedPartitions
                                val pct = when {
                                    done -> 100
                                    p.size > 0L -> ((written * 100L) / p.size).toInt().coerceIn(0, 99)
                                    else -> 0
                                }
                                UnpackItem(
                                    name = p.name,
                                    sizeBytes = maxOf(0L, p.size),
                                    bytesWritten = if (done) maxOf(0L, p.size) else written,
                                    percent = pct,
                                    state = when {
                                        done -> UnpackState.DONE
                                        written > 0L -> UnpackState.UNPACKING
                                        else -> UnpackState.QUEUED
                                    }
                                )
                            }
                        )
                    )
                }
            }

            // Mark any partitions that have zero data operations (all ZERO/DISCARD) as immediately finished
            selectedPartitions.forEach { p ->
                if ((partTotalDataOps[p.name] ?: 0) == 0) {
                    partReportedBytes[p.name] = maxOf(0L, p.size)
                    finishedPartitions.add(p.name)
                }
            }
            emitStreamSnapshot(selectedPartitions.first().name, force = true)

            val threadBuffer = ByteArray(1024 * 1024)
            var currentBlobPos = 0L
            var prevOffset = -1L
            var prevLen = -1L
            var prevCompData: ByteArray? = null

            for (task in streamOps) {
                if (isCancelled()) throw CancellationException("Extraction cancelled")
                val op = task.op
                val compData = if (op.dataOffset == prevOffset && op.dataLength == prevLen && prevCompData != null) {
                    prevCompData
                } else {
                    if (op.dataOffset > currentBlobPos) {
                        skipExactFromStream(stream, op.dataOffset - currentBlobPos, isCancelled)
                        currentBlobPos = op.dataOffset
                    }
                    val bytes = readExactFromStream(stream, op.dataLength.toInt())
                    currentBlobPos += op.dataLength
                    prevOffset = op.dataOffset
                    prevLen = op.dataLength
                    prevCompData = bytes
                    bytes
                }

                val ch = channels.getValue(task.part.name)
                writeOperationToChannel(compData, op, ch, blockSize, threadBuffer, task.part.size)

                val covered = (partReportedBytes[task.part.name] ?: 0L) + op.dstExtents.sumOf { it.numBlocks * blockSize }
                val clamped = if (task.part.size > 0L) minOf(task.part.size, covered) else covered
                partReportedBytes[task.part.name] = clamped

                val opsDone = (partCompletedOps[task.part.name] ?: 0) + 1
                partCompletedOps[task.part.name] = opsDone
                val totalOpsForPart = partTotalDataOps[task.part.name] ?: 0
                val isPartDone = opsDone >= totalOpsForPart
                if (isPartDone) {
                    partReportedBytes[task.part.name] = maxOf(0L, task.part.size)
                    finishedPartitions.add(task.part.name)
                }
                emitStreamSnapshot(task.part.name, force = isPartDone)
            }

            channels.values.forEach { ch ->
                try { ch.close() } catch (_: Exception) {}
            }
            channels.clear()

            for (part in selectedPartitions) {
                if (isCancelled()) throw CancellationException("Extraction cancelled")
                val staged = stagedFiles.getValue(part)
                verifyPartitionOutput(staged, part)
            }
            for (part in selectedPartitions) {
                val staged = stagedFiles.getValue(part)
                val finalFile = outFiles.getValue(part)
                publishStagedFile(staged, finalFile)
            }

            selectedPartitions.map { outFiles.getValue(it) }
        } finally {
            channels.values.forEach { ch ->
                try { ch.close() } catch (_: Exception) {}
            }
            // Only the staging copies are ours to delete: the final names still hold earlier good images, or verified
            // new ones (G-28).
            stagedFiles.values.forEach { f ->
                try { if (f.exists()) f.delete() } catch (_: Exception) {}
            }
        }
    }

    private suspend fun extractFromSource(
        source: PayloadSource,
        outputDir: File,
        targetPartitions: Set<String>?,
        isCancelled: () -> Boolean,
        onPartitionLog: (partitionName: String) -> Unit,
        onProgress: (partitionName: String, partitionIndex: Int, totalPartitions: Int, percent: Int) -> Unit,
        onSnapshot: ((PayloadProgressSnapshot) -> Unit)?,
        lowRamDevice: Boolean?
    ): List<File> = coroutineScope {
        outputDir.mkdirs()
        if (isCancelled()) throw CancellationException("Extraction cancelled")

        val hdr = readHeaderFromSource(source)
        val manifestOffset = if (hdr.fileFormatVersion >= 2L) 24L else 20L
        val manifestBytes = ByteArray(hdr.manifestSize.toInt())
        source.readFully(manifestOffset, manifestBytes)

        val dataOffsetStart = hdr.dataOffsetStart

        // 4. Parse DeltaArchiveManifest & optionally filter to user-selected partitions
        val manifest = parseManifest(manifestBytes)
        val blockSize = if (manifest.blockSize > 0) manifest.blockSize else 4096L
        val targetLower = targetPartitions?.map { it.lowercase(Locale.US) }?.toSet()
        val partitionsToExtract = if (targetLower != null) {
            manifest.partitions.filter { it.name.lowercase(Locale.US) in targetLower }
        } else {
            manifest.partitions
        }
        val totalPartitions = partitionsToExtract.size
        val totalPayloadBytes = partitionsToExtract.sumOf { maxOf(0L, it.size) }.coerceAtLeast(1L)

        if (totalPartitions == 0) {
            return@coroutineScope emptyList()
        }

        // Prioritize firmware partitions first so device controls & fastbootd files are ready immediately
        val criticalFirmware = setOf(
            "boot", "init_boot", "dtbo", "vendor_boot", "lk", "vbmeta", "vbmeta_system",
            "vbmeta_vendor", "preloader_raw", "logo", "tee", "modem", "apusys", "dpm"
        )
        val sortedPartitions = partitionsToExtract.sortedByDescending { it.name.lowercase() in criticalFirmware }
        val unpackDone = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        val completedCount = AtomicInteger(0)
        val totalBytesWritten = AtomicLong(0L)
        val highestPercent = AtomicInteger(0)
        val lastProgressEmitMs = AtomicLong(0L)
        val startTime = System.currentTimeMillis()
        val activeWorkersMap = ConcurrentHashMap<String, ActiveExtractionWorker>()
        val snapshotLock = Any()

        fun emitSnapshot(triggerName: String, force: Boolean, finishPartitionName: String? = null) {
            synchronized(snapshotLock) {
                if (finishPartitionName != null) {
                    activeWorkersMap.remove(finishPartitionName)
                    unpackDone.add(finishPartitionName)
                    completedCount.incrementAndGet()
                }
                val now = System.currentTimeMillis()
                if (finishPartitionName == null && !force) {
                    val prev = lastProgressEmitMs.get()
                    if (now - prev < 120L) {
                        return
                    }
                }
                lastProgressEmitMs.set(now)
                val currentDone = completedCount.get()
                val writtenNow = totalBytesWritten.get()
                val elapsedSec = maxOf(0.1, (now - startTime) / 1000.0)
                val speedMb = (writtenNow / (1024.0 * 1024.0)) / elapsedSec
                val rawPct = if (totalPartitions == 0 || currentDone >= totalPartitions) {
                    100
                } else {
                    ((writtenNow * 100L) / totalPayloadBytes).toInt().coerceIn(0, 99)
                }
                val monotonicPct = highestPercent.accumulateAndGet(rawPct) { prev, next -> maxOf(prev, next) }
                val speedStr = String.format(Locale.US, "%.1f MB/s", speedMb)
                onProgress("$triggerName.img • $speedStr", currentDone, totalPartitions, monotonicPct)

                if (onSnapshot != null) {
                    val sortedWorkers = activeWorkersMap.values.sortedWith(
                        compareByDescending<ActiveExtractionWorker> { it.fileSizeBytes }
                            .thenBy { it.partitionName }
                    )
                    onSnapshot(
                        PayloadProgressSnapshot(
                            completedFiles = currentDone,
                            totalFiles = totalPartitions,
                            bytesExtracted = writtenNow,
                            totalBytes = totalPayloadBytes,
                            speedMbPerSec = speedMb,
                            overallPercent = monotonicPct,
                            activeWorkers = sortedWorkers,
                            partitions = sortedPartitions.map { p ->
                                val size = maxOf(0L, p.size)
                                val worker = activeWorkersMap[p.name]
                                when {
                                    p.name in unpackDone -> UnpackItem(p.name, size, size, 100, UnpackState.DONE)
                                    worker != null -> UnpackItem(p.name, size, worker.bytesWritten, worker.percent, UnpackState.UNPACKING)
                                    else -> UnpackItem(p.name, size, 0L, 0, UnpackState.QUEUED)
                                }
                            }
                        )
                    )
                }
            }
        }

        // High-throughput RAM-aware multi-core parallelism (Otaripper v3.6.0)
        val maxHeap = Runtime.getRuntime().maxMemory()
        val usedHeap = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
        val freeHeap = maxHeap - usedHeap
        val memoryConstrained = lowRamDevice == true || freeHeap < 256L * 1024 * 1024
        val maxWorkers = if (lowRamDevice == false) 8 else 6
        val maxConcurrency = if (memoryConstrained) 2 else Runtime.getRuntime().availableProcessors().coerceIn(2, maxWorkers)
        val semaphore = Semaphore(maxConcurrency)

        requireFullPayload(partitionsToExtract)
        val outFiles = validatePartitionsAndResolveOutputs(outputDir, partitionsToExtract, blockSize)
        if (source.totalSize > 0L) requireOperationsInsidePayload(partitionsToExtract, source.totalSize - dataOffsetStart)
        sweepStaleStaging(outputDir)
        requireFreeSpace(outputDir, totalPayloadBytes)
        val stagingNonce = UUID.randomUUID().toString().take(8)
        // Verified images wait here and are published together after EVERY partition passed, so a failure leaves no
        // half set of images behind (audit C9) and never touches a previous good file (audit C24).
        val verified = java.util.concurrent.ConcurrentHashMap<File, File>()

        val jobs = sortedPartitions.map { part ->
            async(Dispatchers.IO) {
                // Sibling failures cancel this scope; poll it as well as the caller's flag (audit C6).
                val stop = { isCancelled() || !isActive }
                semaphore.withPermit {
                    if (stop()) throw CancellationException("Extraction cancelled")
                    onPartitionLog(part.name)
                    activeWorkersMap[part.name] = ActiveExtractionWorker(
                        partitionName = part.name,
                        fileSizeBytes = maxOf(0L, part.size),
                        bytesWritten = 0L,
                        percent = 0
                    )
                    emitSnapshot(part.name, force = false)

                    val outFile = outFiles.getValue(part)
                    val stagedFile = File(outputDir, ".staging_${stagingNonce}_${part.name}.tmp")
                    var reportedPartBytes = 0L
                    var completedOk = false
                    try {
                        extractSinglePartition(
                            source = source,
                            dataOffsetStart = dataOffsetStart,
                            part = part,
                            blockSize = blockSize,
                            outFile = stagedFile,
                            isCancelled = stop
                        ) { coveredBytes, partPct ->
                            val clampedBytes = if (part.size > 0L) minOf(part.size, coveredBytes) else coveredBytes
                            val delta = (clampedBytes - reportedPartBytes).coerceAtLeast(0L)
                            if (delta > 0L) {
                                reportedPartBytes += delta
                                totalBytesWritten.addAndGet(delta)
                            }
                            activeWorkersMap[part.name] = ActiveExtractionWorker(
                                partitionName = part.name,
                                fileSizeBytes = maxOf(0L, part.size),
                                bytesWritten = reportedPartBytes,
                                percent = partPct.coerceIn(0, 99)
                            )
                            emitSnapshot(part.name, force = false)
                        }
                        verifyPartitionOutput(stagedFile, part, stop)
                        verified[outFile] = stagedFile
                        completedOk = true
                    } finally {
                        if (!completedOk && stagedFile.exists()) {
                            try { stagedFile.delete() } catch (_: Exception) {}
                        }
                    }

                    val remainingDelta = (maxOf(0L, part.size) - reportedPartBytes).coerceAtLeast(0L)
                    if (remainingDelta > 0L) {
                        totalBytesWritten.addAndGet(remainingDelta)
                    }
                    emitSnapshot(part.name, force = true, finishPartitionName = part.name)
                    outFile
                }
            }
        }

        try {
            jobs.awaitAll()
            for ((destination, staged) in verified) publishStagedFile(staged, destination)
        } catch (t: Throwable) {
            for ((_, staged) in verified) try { staged.delete() } catch (_: Exception) {}
            throw t
        }
        outFiles.values.toList()
    }

    /**
     * Fails before any byte is written when the volume cannot hold the images. Output files are created sparse, so a full
     * disk would otherwise only show up minutes into the run, after most of the work was done (audit C8).
     */
    internal fun requireFreeSpace(dir: File, neededBytes: Long, reserveBytes: Long = 64L * 1024 * 1024) {
        val free = try { dir.usableSpace } catch (_: Exception) { 0L }
        if (free <= 0L) return // unknown on this volume: do not block
        require(free >= neededBytes + reserveBytes) {
            "Not enough free space: the images need ${neededBytes / (1024 * 1024)} MB, only ${free / (1024 * 1024)} MB is free"
        }
    }

    /** Removes `.staging_*.tmp` files a killed run left behind (they never get a second chance: the nonce changes). */
    internal fun sweepStaleStaging(dir: File) {
        dir.listFiles { f -> f.isFile && f.name.startsWith(".staging_") && f.name.endsWith(".tmp") }
            ?.forEach { try { it.delete() } catch (_: Exception) {} }
    }

    /** Every operation must read from inside the payload data region (audit C5). */
    internal fun requireOperationsInsidePayload(parts: List<PartitionInfo>, dataRegionBytes: Long) {
        for (part in parts) for (op in part.operations) {
            if (op.type == 6 || op.type == 7 || op.dataLength == 0L) continue
            require(op.dataOffset <= dataRegionBytes && op.dataLength <= dataRegionBytes - op.dataOffset) {
                "Operation data of ${part.name} lies outside the payload (offset ${op.dataOffset}, length ${op.dataLength})"
            }
        }
    }

    /**
     * Only whole-image operations can be applied without a base image. Delta/copy operations (SOURCE_COPY, BSDIFF,
     * ZUCCHINI, PUFFDIFF, ...) need the previous build, so an incremental payload is refused instead of silently
     * skipping them and producing a hole-filled image (audit E01).
     */
    internal fun unsupportedOperationType(types: Collection<Int>): Int? = types.firstOrNull { it !in SUPPORTED_FULL_OP_TYPES }

    // REPLACE, REPLACE_BZ, ZERO, DISCARD, REPLACE_XZ, REPLACE_ZSTD (AOSP update_metadata.proto)
    private val SUPPORTED_FULL_OP_TYPES = setOf(0, 1, 6, 7, 8, 14)

    private fun requireFullPayload(parts: List<PartitionInfo>) {
        val bad = unsupportedOperationType(parts.flatMap { p -> p.operations.map { it.type } })
        if (bad != null) throw IllegalStateException("Unsupported payload: operation type $bad needs a base image (incremental OTA). Use a full OTA.")
    }

    /** Largest compressed operation accepted. delta_generator defaults to 200 MiB chunks for full OTAs. */
    private const val MAX_OP_DATA_BYTES = 512L * 1024 * 1024

    private val safePartitionNameRegex = Regex("^[A-Za-z0-9_.-]+$")

    private fun validatePartitionsAndResolveOutputs(
        outputDir: File,
        partitions: List<PartitionInfo>,
        blockSize: Long
    ): Map<PartitionInfo, File> {
        require(blockSize > 0L) { "Invalid payload block size: $blockSize" }
        val canonicalRoot = outputDir.canonicalFile
        val canonicalRootPrefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separatorChar
        val seenLower = HashSet<String>()
        val resolved = linkedMapOf<PartitionInfo, File>()

        for (part in partitions) {
            val name = part.name
            require(
                name.isNotBlank() &&
                    name != "." &&
                    name != ".." &&
                    !name.contains("..") &&
                    safePartitionNameRegex.matches(name)
            ) {
                "Unsafe partition name in payload: '$name'"
            }
            require(seenLower.add(name.lowercase(Locale.US))) {
                "Duplicate or case-equivalent partition name in payload: '$name'"
            }
            val candidate = File(outputDir, "$name.img")
            val canonicalTarget = candidate.canonicalFile
            require(
                canonicalTarget.parentFile == canonicalRoot &&
                    canonicalTarget.path.startsWith(canonicalRootPrefix)
            ) {
                "Partition output path escapes output directory: '$name'"
            }
            validatePartitionExtents(part, blockSize)
            resolved[part] = candidate
        }
        return resolved
    }

    private fun validatePartitionExtents(part: PartitionInfo, blockSize: Long) {
        require(part.size >= 0L) { "Negative partition size for ${part.name}: ${part.size}" }
        // An image that cannot be checked is not published: AOSP full OTAs always carry size and SHA-256 (audit C3).
        require(part.size > 0L) { "The payload does not state the size of ${part.name}, so the image cannot be verified" }
        require(part.sha256Hash.size == 32) { "The payload has no SHA-256 for ${part.name}, so the image cannot be verified" }
        val maxBlockEnd = if (part.size > 0L) (part.size + blockSize - 1L) / blockSize else Long.MAX_VALUE / blockSize
        val intervals = mutableListOf<Pair<Long, Long>>()

        for (op in part.operations) {
            if (op.type in setOf(0, 1, 8, 14)) {
                require(op.dstExtents.isNotEmpty()) { "Operation in ${part.name} has no destination extents" }
            }
            require(op.dataOffset >= 0L && op.dataLength >= 0L) {
                "Negative data offset/length in ${part.name}"
            }
            require(op.dataLength <= MAX_OP_DATA_BYTES) {
                "Operation data of ${part.name} is ${op.dataLength} bytes (limit $MAX_OP_DATA_BYTES)"
            }
            for (ext in op.dstExtents) {
                require(ext.startBlock >= 0L && ext.numBlocks > 0L) {
                    "Invalid extent (${ext.startBlock}, ${ext.numBlocks}) in ${part.name}"
                }
                require(
                    ext.startBlock <= Long.MAX_VALUE / blockSize &&
                        ext.numBlocks <= Long.MAX_VALUE / blockSize &&
                        ext.startBlock <= Long.MAX_VALUE - ext.numBlocks &&
                        (ext.startBlock + ext.numBlocks) <= Long.MAX_VALUE / blockSize
                ) {
                    "Extent overflow in ${part.name}"
                }
                val endBlock = ext.startBlock + ext.numBlocks
                if (part.size > 0L) {
                    require(ext.startBlock * blockSize < part.size && endBlock <= maxBlockEnd) {
                        "Extent [${ext.startBlock}, $endBlock) exceeds size ${part.size} for ${part.name}"
                    }
                }
                intervals.add(ext.startBlock to endBlock)
            }
        }

        intervals.sortBy { it.first }
        for (i in 1 until intervals.size) {
            if (intervals[i].first < intervals[i - 1].second) {
                throw IllegalStateException("Overlapping destination extents in ${part.name}")
            }
        }
    }

    private fun expectedOperationBytes(op: InstallOperation, partSize: Long, blockSize: Long): Long {
        var total = 0L
        for (ext in op.dstExtents) {
            val start = ext.startBlock * blockSize
            val end = start + ext.numBlocks * blockSize
            val validEnd = if (partSize > 0L) minOf(end, partSize) else end
            total += (validEnd - start).coerceAtLeast(0L)
        }
        return total
    }

    private fun verifyOperationHash(compData: ByteArray, compDataLen: Int, expectedHash: ByteArray) {
        if (expectedHash.isEmpty()) return
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(compData, 0, compDataLen)
        val actual = digest.digest()
        if (!MessageDigest.isEqual(actual, expectedHash)) {
            throw IllegalStateException("Operation data SHA-256 mismatch")
        }
    }

    private fun verifyPartitionOutput(file: File, part: PartitionInfo, isCancelled: () -> Boolean = { false }) {
        if (part.size > 0L && file.length() != part.size) {
            throw IllegalStateException("Output size ${file.length()} != expected ${part.size} for ${part.name}")
        }
        if (part.sha256Hash.isNotEmpty()) {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1024 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    if (isCancelled()) throw CancellationException("Extraction cancelled")
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            val actual = digest.digest()
            if (!MessageDigest.isEqual(actual, part.sha256Hash)) {
                throw IllegalStateException("Partition SHA-256 verification failed for ${part.name}")
            }
        }
    }

    private fun publishStagedFile(staged: File, destination: File) {
        try {
            Files.move(staged.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            if (destination.exists()) destination.delete()
            if (!staged.renameTo(destination)) {
                throw IllegalStateException("Failed to publish verified image ${destination.name}")
            }
        }
    }

    private fun writeBufferFully(ch: FileChannel, bb: ByteBuffer, writePos: Long) {
        var pos = writePos
        while (bb.hasRemaining()) {
            val w = ch.write(bb, pos)
            if (w <= 0) break
            pos += w
        }
    }

    private fun writeOperationToChannel(
        compData: ByteArray,
        op: InstallOperation,
        ch: FileChannel,
        blockSize: Long,
        threadBuffer: ByteArray,
        partSize: Long = 0L,
        compDataLen: Int = compData.size
    ) {
        verifyOperationHash(compData, compDataLen, op.dataSha256Hash)
        val minExpectedBytes = expectedOperationBytes(op, partSize, blockSize)
        val maxBlocksBytes = op.dstExtents.sumOf { it.numBlocks * blockSize }

        // FAST PATH: Single-extent operations stream directly into the FileChannel
        if (op.dstExtents.size == 1) {
            val ext = op.dstExtents[0]
            val writePos = ext.startBlock * blockSize

            if (op.type == 0) { // Raw uncompressed REPLACE
                if (compDataLen.toLong() < minExpectedBytes || compDataLen.toLong() > maxBlocksBytes) {
                    throw IllegalStateException("REPLACE operation length $compDataLen != expected [$minExpectedBytes, $maxBlocksBytes]")
                }
                val toWrite = minExpectedBytes.toInt()
                writeBufferFully(ch, ByteBuffer.wrap(compData, 0, toWrite), writePos)
            } else {
                // Never fall back to writing the still-compressed bytes (audit E01): that publishes a corrupt image.
                val stream = createDecompressorStream(compData, op.type, compDataLen)
                    ?: throw IllegalStateException("Cannot decode operation type ${op.type}: unsupported or corrupt data")
                val produced = stream.use { s ->
                    decompressStreamToChannel(s, ch, writePos, minExpectedBytes, maxBlocksBytes, threadBuffer)
                }
                if (produced < minExpectedBytes || produced > maxBlocksBytes) {
                    throw IllegalStateException("Operation produced $produced of expected [$minExpectedBytes, $maxBlocksBytes] bytes")
                }
            }
        } else {
            // MULTI-EXTENT PATH: decompress into sized buffer and distribute across extents
            val decompressed = decompressBlock(compData, op.type, maxBlocksBytes, compDataLen)
            if (decompressed.size.toLong() < minExpectedBytes || decompressed.size.toLong() > maxBlocksBytes) {
                throw IllegalStateException("Multi-extent operation produced ${decompressed.size} of expected [$minExpectedBytes, $maxBlocksBytes] bytes")
            }
            var dataOffset = 0
            for (ext in op.dstExtents) {
                val writePos = ext.startBlock * blockSize
                val validEnd = if (partSize > 0L) minOf(writePos + ext.numBlocks * blockSize, partSize) else (writePos + ext.numBlocks * blockSize)
                val bytesToWrite = minOf(
                    (validEnd - writePos).coerceAtLeast(0L),
                    (decompressed.size - dataOffset).toLong()
                ).toInt()

                if (bytesToWrite > 0) {
                    val buf = ByteBuffer.wrap(decompressed, dataOffset, bytesToWrite)
                    writeBufferFully(ch, buf, writePos)
                }
                // Advance by the whole extent, not by what was clipped, so later extents read the right bytes (audit C25).
                dataOffset = minOf(dataOffset.toLong() + ext.numBlocks * blockSize, decompressed.size.toLong()).toInt()
            }
        }
    }

    private fun extractSinglePartition(
        source: PayloadSource,
        dataOffsetStart: Long,
        part: PartitionInfo,
        blockSize: Long,
        outFile: File,
        isCancelled: () -> Boolean = { false },
        onOpProgress: ((coveredBytes: Long, partPercent: Int) -> Unit)? = null
    ) {
        val outChannel = FileChannel.open(
            outFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.READ,
            StandardOpenOption.TRUNCATE_EXISTING
        )

        outChannel.use { ch ->
            // Pre-allocate full partition size upfront.
            // On modern filesystems, all unwritten sectors are guaranteed to read back as zeros (sparse layout).
            if (part.size > 0) {
                ensureLogicalLength(ch, part.size)
            }

            // Dedicated 1MB chunk buffer + reusable compressed-op scratch buffer per worker to avoid GC churn
            val threadBuffer = ByteArray(1024 * 1024)
            var compScratch = ByteArray(512 * 1024)
            val totalOps = part.operations.size
            var bytesCovered = 0L
            var lastOpReportMs = 0L

            for ((opIdx, op) in part.operations.withIndex()) {
                if (isCancelled()) throw CancellationException("Extraction cancelled")
                val opBlocksBytes = op.dstExtents.sumOf { it.numBlocks * blockSize }

                // OTARIPPER OPTIMIZATION: ZERO and DISCARD require NO disk writes.
                if (op.type != 6 && op.type != 7 && op.dataLength > 0) {
                    val opLen = op.dataLength.toInt()
                    if (opLen > compScratch.size) {
                        compScratch = ByteArray(opLen)
                    }
                    source.readFully(dataOffsetStart + op.dataOffset, compScratch, opLen)
                    writeOperationToChannel(compScratch, op, ch, blockSize, threadBuffer, part.size, opLen)
                }

                bytesCovered += opBlocksBytes
                val now = System.currentTimeMillis()
                if (opIdx == totalOps - 1 || now - lastOpReportMs >= 110L) {
                    lastOpReportMs = now
                    val partPct = when {
                        part.size > 0L -> ((minOf(part.size, bytesCovered) * 100L) / part.size).toInt().coerceIn(0, 99)
                        totalOps > 0 -> (((opIdx + 1) * 100) / totalOps).coerceIn(0, 99)
                        else -> 0
                    }
                    onOpProgress?.invoke(bytesCovered, partPct)
                }
            }
        }
    }

    /**
     * Creates a high-speed streaming decompressor utilizing magic-byte auto-detection and cached memory.
     */
    private fun createDecompressorStream(
        compData: ByteArray,
        opType: Int,
        compDataLen: Int = compData.size
    ): InputStream? {
        val bais = ByteArrayInputStream(compData, 0, compDataLen)

        // 1. Magic byte auto-detection
        // XZ Magic: FD 37 7A 58 5A 00
        if (compDataLen >= 6 &&
            compData[0] == 0xFD.toByte() &&
            compData[1] == '7'.code.toByte() &&
            compData[2] == 'z'.code.toByte() &&
            compData[3] == 'X'.code.toByte() &&
            compData[4] == 'Z'.code.toByte() &&
            compData[5] == 0x00.toByte()
        ) {
            return try {
                SingleXZInputStream(bais, xzArrayCache)
            } catch (_: Exception) {
                try { XZInputStream(ByteArrayInputStream(compData, 0, compDataLen), xzArrayCache) } catch (_: Exception) { null }
            }
        }

        // ZSTD Magic: 28 B5 2F FD
        if (compDataLen >= 4 &&
            compData[0] == 0x28.toByte() &&
            compData[1] == 0xB5.toByte() &&
            compData[2] == 0x2F.toByte() &&
            compData[3] == 0xFD.toByte()
        ) {
            return try {
                ZstdInputStream(bais)
            } catch (_: Exception) { null }
        }

        // BZip2 Magic: 'B' 'Z' 'h'
        if (compDataLen >= 3 &&
            compData[0] == 'B'.code.toByte() &&
            compData[1] == 'Z'.code.toByte() &&
            compData[2] == 'h'.code.toByte()
        ) {
            return try {
                BZip2CompressorInputStream(bais)
            } catch (_: Exception) { null }
        }

        // 2. Protobuf operation type fallback
        return when (opType) {
            1 -> try { BZip2CompressorInputStream(bais) } catch (_: Exception) { null }
            8 -> try { SingleXZInputStream(bais, xzArrayCache) } catch (_: Exception) {
                try { XZInputStream(ByteArrayInputStream(compData, 0, compDataLen), xzArrayCache) } catch (_: Exception) { null }
            }
            14 -> try { ZstdInputStream(bais) } catch (_: Exception) { null }
            // Type 11 is ZUCCHINI (a delta format), never Zstd: it is rejected up front by requireFullPayload().
            else -> null
        }
    }

    /**
     * Streams decompressed bytes directly to disk at writePos without allocating large intermediary heap buffers.
     */
    private fun decompressStreamToChannel(
        inStream: InputStream,
        ch: FileChannel,
        startPos: Long,
        writeLimitBytes: Long,
        maxDecompressedBytes: Long,
        buf: ByteArray
    ): Long {
        var totalProduced = 0L
        var totalWritten = 0L
        var len: Int
        while (totalProduced <= maxDecompressedBytes) {
            val remainingAllowed = (maxDecompressedBytes - totalProduced).coerceAtMost(buf.size.toLong()).toInt()
            val toRead = if (remainingAllowed > 0) remainingAllowed else 1
            len = inStream.read(buf, 0, toRead)
            if (len <= 0) break

            if (totalProduced + len > maxDecompressedBytes) {
                throw IllegalStateException("Decompressed stream exceeds extent limit ($maxDecompressedBytes bytes)")
            }

            if (totalWritten < writeLimitBytes) {
                val writeLen = minOf(len.toLong(), writeLimitBytes - totalWritten).toInt()
                val bb = ByteBuffer.wrap(buf, 0, writeLen)
                var writtenNow = 0
                while (writtenNow < writeLen) {
                    val w = ch.write(bb, startPos + totalWritten + writtenNow)
                    if (w <= 0) break
                    writtenNow += w
                }
                totalWritten += writeLen
            }
            totalProduced += len
        }
        return totalProduced
    }

    /**
     * High-speed block decompression using magic-byte auto-detection and SingleXZInputStream with ArrayCache.
     */
    private fun decompressBlock(
        compData: ByteArray,
        opType: Int,
        expectedBytes: Long = 256 * 1024L,
        compDataLen: Int = compData.size
    ): ByteArray {
        if (opType == 0) return if (compDataLen == compData.size) compData else compData.copyOf(compDataLen)
        val stream = createDecompressorStream(compData, opType, compDataLen)
            ?: throw IllegalStateException("Cannot decode operation type $opType: unsupported or corrupt data")
        return stream.use { s -> readStreamToBuffer(s, expectedBytes) } // a decoder error must fail the extraction
    }

    private fun readStreamToBuffer(stream: InputStream, expectedBytes: Long): ByteArray {
        val initCap = minOf(maxOf(expectedBytes.coerceAtMost(8L * 1024 * 1024).toInt(), 64 * 1024), 8 * 1024 * 1024)
        val out = ByteArrayOutputStream(initCap)
        val buf = ByteArray(64 * 1024)
        // The operation's extents say exactly how much data it may produce; a decoder that goes past that is a
        // decompression bomb (audit C4). One block of slack covers a final partial block.
        val cap = expectedBytes.coerceAtLeast(0L) + 64 * 1024L
        var total = 0L
        var len: Int
        while (stream.read(buf).also { len = it } > 0) {
            total += len
            if (total > cap) throw IllegalStateException("Decompressed data exceeds the $expectedBytes bytes this operation may write")
            out.write(buf, 0, len)
        }
        return out.toByteArray()
    }

    /**
     * Parses DeltaArchiveManifest protobuf schema directly without protoc code generation.
     */
    private fun parseManifest(data: ByteArray): Manifest {
        var blockSize = 4096L
        val partitions = mutableListOf<PartitionInfo>()
        var partialUpdate = false

        val reader = ProtoStreamReader(data)
        while (reader.hasMore()) {
            val (fieldNum, wireType) = reader.readTag()
            when (fieldNum) {
                16 -> partialUpdate = reader.readVarint() != 0L   // bool partial_update
                3 -> blockSize = reader.readVarint() // uint32 block_size
                12 -> { // uint32 minor_version: 0 = full OTA, anything else needs the previous build (audit C21)
                    val minor = reader.readVarint()
                    if (minor != 0L) throw IllegalStateException("Unsupported payload: minor_version $minor is an incremental OTA. Use a full OTA.")
                }
                13 -> { // repeated PartitionUpdate partitions
                    val partBytes = reader.readBytes()
                    val partInfo = parsePartitionUpdate(partBytes)
                    if (partInfo != null) {
                        partitions.add(partInfo)
                    }
                }
                else -> reader.skip(wireType)
            }
        }

        if (partialUpdate) {
            runCatching {
                UniLogger.log("Warning: this is a partial update payload - it holds only some partitions, not a whole ROM")
            }
        }
        return Manifest(blockSize, partitions, partialUpdate)
    }

    private fun parsePartitionUpdate(data: ByteArray): PartitionInfo? {
        var name = ""
        var size = 0L
        var sha256Hash = ByteArray(0)
        val operations = mutableListOf<InstallOperation>()

        val reader = ProtoStreamReader(data)
        while (reader.hasMore()) {
            val (fieldNum, wireType) = reader.readTag()
            when (fieldNum) {
                1 -> name = reader.readString() // string partition_name
                7 -> { // PartitionInfo new_partition_info
                    val infoBytes = reader.readBytes()
                    val parsedInfo = parseNewPartitionInfoWithHash(infoBytes)
                    size = parsedInfo.first
                    sha256Hash = parsedInfo.second
                }
                8 -> { // repeated InstallOperation operations
                    val opBytes = reader.readBytes()
                    val op = parseInstallOperation(opBytes)
                    if (op != null) {
                        operations.add(op)
                    }
                }
                else -> reader.skip(wireType)
            }
        }

        return if (name.isNotEmpty()) PartitionInfo(name, size, operations, sha256Hash) else null
    }

    private fun parseManifestSummary(data: ByteArray): List<PartitionSummary> {
        val partitions = mutableListOf<PartitionSummary>()
        val reader = ProtoStreamReader(data)
        while (reader.hasMore()) {
            val (fieldNum, wireType) = reader.readTag()
            when (fieldNum) {
                13 -> { // repeated PartitionUpdate partitions
                    val partBytes = reader.readBytes()
                    parsePartitionSummary(partBytes)?.let { partitions.add(it) }
                }
                else -> reader.skip(wireType)
            }
        }
        return partitions
    }

    private fun parsePartitionSummary(data: ByteArray): PartitionSummary? {
        var name = ""
        var size = 0L
        val reader = ProtoStreamReader(data)
        while (reader.hasMore()) {
            val (fieldNum, wireType) = reader.readTag()
            when (fieldNum) {
                1 -> name = reader.readString()
                7 -> size = parseNewPartitionInfo(reader.readBytes())
                else -> reader.skip(wireType)
            }
        }
        return if (name.isNotEmpty()) PartitionSummary(name, size) else null
    }

    private fun parseNewPartitionInfo(data: ByteArray): Long = parseNewPartitionInfoWithHash(data).first

    private fun parseNewPartitionInfoWithHash(data: ByteArray): Pair<Long, ByteArray> {
        var size = 0L
        var hash = ByteArray(0)
        val reader = ProtoStreamReader(data)
        while (reader.hasMore()) {
            val (fieldNum, wireType) = reader.readTag()
            when (fieldNum) {
                1 -> size = reader.readVarint() // uint64 size
                2 -> hash = reader.readBytes() // bytes hash
                else -> reader.skip(wireType)
            }
        }
        return size to hash
    }

    private fun parseInstallOperation(data: ByteArray): InstallOperation? {
        var type = 0
        var dataOffset = 0L
        var dataLength = 0L
        val dstExtents = mutableListOf<Extent>()
        var dataSha256Hash = ByteArray(0)

        val reader = ProtoStreamReader(data)
        while (reader.hasMore()) {
            val (fieldNum, wireType) = reader.readTag()
            when (fieldNum) {
                1 -> type = reader.readVarint().toInt() // Type type
                2 -> dataOffset = reader.readVarint() // uint64 data_offset
                3 -> dataLength = reader.readVarint() // uint64 data_length
                6 -> { // repeated Extent dst_extents
                    val extBytes = reader.readBytes()
                    val ext = parseExtent(extBytes)
                    if (ext != null) dstExtents.add(ext)
                }
                8 -> dataSha256Hash = reader.readBytes() // bytes data_sha256_hash
                else -> reader.skip(wireType)
            }
        }

        return InstallOperation(type, dataOffset, dataLength, dstExtents, dataSha256Hash)
    }

    private fun parseExtent(data: ByteArray): Extent? {
        var startBlock = 0L
        var numBlocks = 0L
        val reader = ProtoStreamReader(data)
        while (reader.hasMore()) {
            val (fieldNum, wireType) = reader.readTag()
            when (fieldNum) {
                1 -> startBlock = reader.readVarint() // uint64 start_block
                2 -> numBlocks = reader.readVarint() // uint64 num_blocks
                else -> reader.skip(wireType)
            }
        }
        // Bounds and overflow check (Otaripper v3.6.0)
        if (startBlock < 0L || numBlocks < 0L || (startBlock + numBlocks) < 0L) {
            return null
        }
        return Extent(startBlock, numBlocks)
    }

    /**
     * Lightweight binary Protobuf wire-format stream decoder.
     */
    private class ProtoStreamReader(private val buffer: ByteArray) {
        private var pos = 0

        fun hasMore(): Boolean = pos < buffer.size

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (pos < buffer.size && shift < 64) {
                val b = buffer[pos++].toInt()
                result = result or ((b.toLong() and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            // A manifest that ends inside a number is corrupt; silently using the partial value would disable checks.
            throw IllegalStateException("Corrupt payload manifest: truncated number")
        }

        fun readTag(): Pair<Int, Int> {
            val tag = readVarint()
            val wireType = (tag and 0x07).toInt()
            val fieldNumber = (tag ushr 3).toInt()
            return Pair(fieldNumber, wireType)
        }

        fun readBytes(): ByteArray {
            val rawLen = readVarint()
            if (rawLen < 0L || rawLen > buffer.size - pos) {
                throw IllegalStateException("Corrupt payload manifest: truncated field")
            }
            val len = rawLen.toInt()
            val bytes = buffer.copyOfRange(pos, pos + len)
            pos += len
            return bytes
        }

        fun readString(): String {
            val bytes = readBytes()
            return String(bytes, Charsets.UTF_8)
        }

        fun skip(wireType: Int) {
            when (wireType) {
                0 -> readVarint() // Varint
                1 -> pos = minOf(buffer.size, pos + 8) // 64-bit
                2 -> { // Length-delimited
                    val rawLen = readVarint()
                    if (rawLen < 0L || rawLen > buffer.size - pos) throw IllegalStateException("Corrupt payload manifest: truncated field")
                    pos += rawLen.toInt()
                }
                5 -> pos = minOf(buffer.size, pos + 4) // 32-bit
                else -> throw IllegalStateException("Corrupt payload manifest: unsupported wire type $wireType")
            }
        }
    }
}

/**
 * Gives a fresh output file its exact logical length. [FileChannel.truncate] can only shrink, so a size larger than
 * the current length used to be a silent no-op and ZERO/DISCARD tails were missing from the image (audit E02).
 * Writing one zero byte at the last position extends the file with a zero-filled (sparse) region.
 */
internal fun ensureLogicalLength(ch: java.nio.channels.FileChannel, size: Long) {
    require(size >= 0) { "Negative partition size" }
    if (size == 0L) return
    if (ch.size() < size) {
        val one = java.nio.ByteBuffer.wrap(byteArrayOf(0))
        while (one.hasRemaining()) ch.write(one, size - 1 + one.position())
    }
    check(ch.size() == size) { "Output length ${ch.size()} != expected $size" }
}
