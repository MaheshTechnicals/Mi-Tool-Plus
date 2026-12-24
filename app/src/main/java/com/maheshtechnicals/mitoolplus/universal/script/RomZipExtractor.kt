/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.script

import android.app.ActivityManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.UUID
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

data class ActiveExtractionWorker(
    val partitionName: String,
    val fileSizeBytes: Long,
    val bytesWritten: Long,
    val percent: Int
)

/** Where one partition image is in the unpack queue. */
enum class UnpackState { QUEUED, UNPACKING, DONE }

/** One row of the per-partition unpack list (issue #4): every image of the ROM with its own status. */
data class UnpackItem(
    val name: String,
    val sizeBytes: Long,
    val bytesWritten: Long,
    val percent: Int,
    val state: UnpackState
)

data class ZipExtractionProgress(
    val isExtracting: Boolean = false,
    val currentFile: String = "",
    val filesExtracted: Int = 0,
    val totalFiles: Int = 0,
    val totalBytesExtracted: Long = 0L,
    val totalPayloadBytes: Long = 0L,
    val speedMbPerSec: Double = 0.0,
    val percent: Int = 0,
    val statusMessage: String = "",
    val activeWorkers: List<ActiveExtractionWorker> = emptyList(),
    val partitions: List<UnpackItem> = emptyList()
)

data class ExtractionResult(
    val success: Boolean,
    val extractedDir: File,
    val extractedImages: List<File>,
    val detectedScriptFile: File?,
    val fileMap: Map<String, Uri>,
    val errorMessage: String? = null
)

data class PartitionImageSource(
    val name: String,
    val uri: Uri? = null,
    val size: Long,
    val stemOverride: String? = null
) {
    val stem: String
        get() = stemOverride?.takeIf { it.isNotBlank() }?.let { FlashScriptParser.normalizePartitionStem(it) }
            ?: FlashScriptParser.normalizePartitionStem(name)
}

data class ExtractedPartitionItem(
    val stem: String,
    val fileName: String,
    val fileSize: Long,
    val category: String,
    val flashMode: String,
    val phaseLabel: String,
    val targetPartitions: List<String>,
    val isFastbootd: Boolean = false,
    val isCustomOverride: Boolean = false,
    val isIncludedInFlashPlan: Boolean = true,
    val isExcluded: Boolean = false
)

enum class ZipPartitionOrigin {
    PAYLOAD_BIN,
    DIRECT_ZIP_ENTRY
}

data class ZipPartitionEntry(
    val id: String,
    val name: String,
    val outputFileName: String,
    val sizeBytes: Long,
    val origin: ZipPartitionOrigin,
    val category: String,
    val zipEntryPath: String? = null
)

data class ZipInspectionResult(
    val success: Boolean,
    val archiveName: String,
    val hasPayloadBin: Boolean,
    val partitions: List<ZipPartitionEntry>,
    val errorMessage: String? = null
)

data class SavedExtractedFile(
    val partitionName: String,
    val fileName: String,
    val sizeBytes: Long,
    val uri: Uri,
    val displayPath: String
)

data class SelectiveExtractionResult(
    val success: Boolean,
    val cancelled: Boolean = false,
    val savedFiles: List<SavedExtractedFile> = emptyList(),
    val destinationDisplayPath: String = "",
    val errorMessage: String? = null
)

object RomZipExtractor {

    private val CORE_STEMS = setOf(
        "boot", "init_boot", "vendor_boot", "vendor_kernel_boot", "dtbo", "recovery"
    )

    private val FIRMWARE_STEMS = setOf(
        "apusys", "ccu", "connsys_bt", "connsys_gnss", "connsys_wifi", "dpm",
        "gpueb", "gz", "lk", "logo", "mcf_ota", "mcupm", "modem", "pi_img",
        "scp", "spmfw", "sspm", "tee", "vcp", "preloader", "abl", "xbl",
        "xbl_config", "xbl_ramdump", "tz", "hyp", "aop", "aop_config", "dsp",
        "bluetooth", "qupfw", "devcfg", "keymaster", "uefisecapp", "featenabler",
        "imagefv", "shrm", "cpucp", "audio_dsp", "md1img", "cam_vpu1", "cam_vpu2",
        "cam_vpu3", "spunvm", "storsec", "multiimgoem", "splash"
    )



    fun classifyPartitionCategory(stem: String, phase: FlashingPhase? = null): String {
        val clean = stem.lowercase()
        return when {
            clean == "super_empty" -> "Super Wipe"
            clean == "super" || FlashScriptParser.isKnownLogicalName(clean) || phase == FlashingPhase.LOGICAL_DYNAMIC -> "Logical"
            clean == "vbmeta" || clean.startsWith("vbmeta_") -> "VBMeta"
            clean in CORE_STEMS -> "Core"
            clean in FIRMWARE_STEMS || phase == FlashingPhase.FIRMWARE_BOOTLOADER -> "Firmware"
            else -> "Extra"
        }
    }

    fun buildExtractedPartitionInventory(
        images: List<PartitionImageSource>,
        plannedTasks: List<FlashTask>,
        customOverrideStems: Set<String> = emptySet(),
        excludedStems: Set<String> = emptySet()
    ): List<ExtractedPartitionItem> {
        if (images.isEmpty()) return emptyList()

        val targetsByStem = linkedMapOf<String, MutableList<String>>()
        val phaseByStem = hashMapOf<String, FlashingPhase>()
        val orderByStem = hashMapOf<String, Int>()

        plannedTasks.forEachIndexed { idx, task ->
            if (task.type == TaskType.FLASH) {
                val isWipeSuper = FlashScriptParser.isWipeSuperTask(task)
                val stem = if (isWipeSuper) {
                    "super_empty"
                } else {
                    FlashScriptParser.normalizePartitionStem(task.partition.ifBlank { task.fileName })
                }
                if (stem.isNotBlank()) {
                    orderByStem.putIfAbsent(stem, idx)
                    phaseByStem.putIfAbsent(stem, task.phase)
                    val targetName = if (isWipeSuper) "super (wipe)" else task.partition.ifBlank { stem }
                    val list = targetsByStem.getOrPut(stem) { mutableListOf() }
                    if (targetName !in list) list.add(targetName)
                }
            }
        }

        // Deduplicate by normalized partition stem while preserving override precedence
        val chosenByStem = linkedMapOf<String, PartitionImageSource>()
        for (img in images) {
            val stem = img.stem
            if (stem.isBlank()) continue
            val existing = chosenByStem[stem]
            if (existing == null || img.stemOverride != null) {
                chosenByStem[stem] = img
            }
        }

        return chosenByStem.entries
            .map { (stem, img) ->
                val targets = targetsByStem[stem].orEmpty()
                val taskPhase = phaseByStem[stem]
                val isFastbootd = when {
                    taskPhase == FlashingPhase.LOGICAL_DYNAMIC -> true
                    taskPhase == FlashingPhase.FIRMWARE_BOOTLOADER -> false
                    stem == "super_empty" || stem == "super" || FlashScriptParser.isKnownLogicalName(stem) -> true
                    else -> false
                }
                val flashMode = if (isFastbootd) "FastbootD" else "Bootloader (Fastboot)"
                val category = classifyPartitionCategory(stem, taskPhase)
                val phaseLabel = if (stem == "super_empty") "Super Wipe" else flashMode

                ExtractedPartitionItem(
                    stem = stem,
                    fileName = img.name,
                    fileSize = img.size,
                    category = category,
                    flashMode = flashMode,
                    phaseLabel = phaseLabel,
                    targetPartitions = targets,
                    isFastbootd = isFastbootd,
                    isCustomOverride = stem in customOverrideStems || img.stemOverride != null,
                    isIncludedInFlashPlan = targets.isNotEmpty(),
                    isExcluded = stem in excludedStems
                )
            }
            .sortedWith(
                compareBy<ExtractedPartitionItem>(
                    { !it.isIncludedInFlashPlan },
                    { orderByStem[it.stem] ?: Int.MAX_VALUE },
                    {
                        when (it.flashMode) {
                            "Bootloader (Fastboot)" -> 0
                            "FastbootD" -> 1
                            else -> 2
                        }
                    },
                    { it.stem }
                )
            )
    }

    data class ZipEntryLocation(
        val name: String,
        val dataOffset: Long,
        val uncompressedSize: Long,
        val compressionMethod: Int,
        val compressedSize: Long = 0L,
        val crc32: Long = 0L,
        val encrypted: Boolean = false
    )

    suspend fun extractRomZip(
        context: Context,
        zipUri: Uri,
        onLog: (String) -> Unit = {},
        archiveName: String = "rom.zip",
        onProgress: (ZipExtractionProgress) -> Unit
    ): ExtractionResult = withContext(Dispatchers.IO) {
        val targetDir = extractedRomDir(context)
        try {
            // Clean working directory
            if (targetDir.exists()) {
                targetDir.deleteRecursively()
            }
            targetDir.mkdirs()

            onProgress(
                ZipExtractionProgress(
                    isExtracting = true,
                    statusMessage = "Scanning ROM archive...",
                    percent = 3
                )
            )

            val extractedFiles = mutableListOf<File>()
            var detectedScript: File? = null
            val nestedNames = RomArchiveExtractor.NestedNames()

            val extractionContext = currentCoroutineContext()
            val isCancelled = { !extractionContext.isActive }
            val isZip = context.contentResolver.openInputStream(zipUri)?.buffered()?.use {
                RomArchiveExtractor.isZip(it, archiveName)
            } ?: error("Could not open ROM archive")
            if (!isZip) {
                // A file or otherwise seekable source is read where it is: copying a multi-GB .tgz first needs room
                // for it twice (G-35). Only a stream-only source is copied.
                val direct = zipUri.takeIf { it.scheme == "file" }?.path?.let(::File)?.takeIf { it.isFile && it.canRead() }
                val descriptor = if (direct == null) {
                    runCatching { context.contentResolver.openFileDescriptor(zipUri, "r") }.getOrNull()
                } else null
                var copy: File? = null
                try {
                    val input = direct
                        ?: descriptor?.takeIf { it.statSize > 0L }?.let { File("/proc/self/fd/${it.fd}") }?.takeIf(::canReopen)
                        ?: File.createTempFile("_input_", ".tmp", targetDir).also { copy = it }
                    copy?.let { temporary ->
                        val free = StorageVolumeHelper.availableBytes(targetDir)
                        val maxInputSize = free - free / 11
                        onProgress(ZipExtractionProgress(isExtracting = true, statusMessage = "Preparing ROM archive..."))
                        val stream = context.contentResolver.openInputStream(zipUri) ?: error("Could not open ROM archive")
                        stream.use { source ->
                            temporary.outputStream().use { output ->
                                val buffer = ByteArray(2 * 1024 * 1024)
                                var bytes = 0L
                                while (true) {
                                    if (isCancelled()) throw CancellationException("Extraction cancelled")
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    bytes += count
                                    require(bytes <= maxInputSize) { "Not enough free space for the ROM archive" }
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                    }
                    var lastUpdate = 0L
                    var archivePercent = 0
                    RomArchiveExtractor.extract(input, archiveName, targetDir,
                        StorageVolumeHelper.availableBytes(targetDir), isCancelled,
                        onPercent = { archivePercent = it }
                    ) { fileName, written ->
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate >= 80) {
                            lastUpdate = now
                            onProgress(ZipExtractionProgress(isExtracting = true, currentFile = fileName,
                                totalBytesExtracted = written, percent = 3 + archivePercent * 67 / 100,
                                statusMessage = "Unpacking $fileName…"))
                        }
                    }
                } finally {
                    copy?.delete()
                    descriptor?.close()
                }
                extractedFiles.addAll(targetDir.walkTopDown().filter { it.isFile && isRomFile(it.name) })
            }

            // 1. FAST PATH: Check if uncompressed payload.bin can be extracted directly (Zero-Copy)
            var zeroCopyHandled = false
            if (isZip) try {
                context.contentResolver.openFileDescriptor(zipUri, "r")?.let { pfd ->
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { stream ->
                        val channel = stream.channel
                        val payloadEntry = findZipEntry(channel, "payload.bin")

                        if (payloadEntry != null && payloadEntry.compressionMethod == 0) {
                            zeroCopyHandled = true
                            onProgress(
                                ZipExtractionProgress(
                                    isExtracting = true,
                                    percent = 10,
                                    statusMessage = "Extracting OTA payload..."
                                )
                            )

                            // Extract any flash script (.bat / .sh) from ZIP deterministically
                            try {
                                val cdRecords = scanZipCentralDirectory(channel)
                                val scriptCandidates = cdRecords.filter {
                                    it.name.endsWith(".bat", ignoreCase = true) || it.name.endsWith(".sh", ignoreCase = true)
                                }
                                val chosenScriptName = selectBestScriptName(scriptCandidates.map { it.name })
                                val scriptEntry = chosenScriptName?.let { chosen ->
                                    scriptCandidates.firstOrNull { it.name == chosen }?.let { resolveZipEntryLocation(channel, it) }
                                }
                                if (scriptEntry != null && scriptEntry.uncompressedSize in 1..(2 * 1024 * 1024L)) {
                                    val sName = File(scriptEntry.name).name
                                    val sFile = File(targetDir, sName)
                                    if (scriptEntry.compressionMethod == 0) {
                                        channel.position(scriptEntry.dataOffset)
                                        val sBytes = ByteArray(scriptEntry.uncompressedSize.toInt())
                                        val bb = ByteBuffer.wrap(sBytes)
                                        while (bb.hasRemaining()) require(channel.read(bb) > 0) { "Incomplete ROM script" }
                                        sFile.writeBytes(sBytes)
                                        detectedScript = sFile
                                        extractedFiles.add(sFile)
                                    } else if (scriptEntry.compressionMethod == 8 && scriptEntry.compressedSize in 1..(4L * 1024 * 1024)) {
                                        val inflater = Inflater(true)
                                        try {
                                            val data = BoundedChannelInputStream(channel, scriptEntry.dataOffset, scriptEntry.compressedSize)
                                            InflaterInputStream(data, inflater).use { inf ->
                                                val sBytes = ByteArray(scriptEntry.uncompressedSize.toInt())
                                                var offset = 0
                                                while (offset < sBytes.size) {
                                                    val count = inf.read(sBytes, offset, sBytes.size - offset)
                                                    require(count > 0) { "Incomplete ROM script" }
                                                    offset += count
                                                }
                                                require(inf.read() == -1 && inflater.finished()) { "Invalid ROM script length" }
                                                sFile.writeBytes(sBytes)
                                            }
                                        } finally {
                                            inflater.end()
                                        }
                                        detectedScript = sFile
                                        extractedFiles.add(sFile)
                                    }
                                }
                            } catch (e: Exception) {
                                throw IllegalArgumentException("Could not read ROM script: ${e.message}", e)
                            }

                            // Extract partition images in parallel directly from channel
                            val dumpedImages = PayloadDumper.extractPayloadFromChannel(
                                channel = channel,
                                baseOffset = payloadEntry.dataOffset,
                                totalSize = payloadEntry.uncompressedSize,
                                outputDir = targetDir,
                                lowRamDevice = lowRamDevice(context),
                                isCancelled = isCancelled,
                                onSnapshot = { snap ->
                                    val activeCount = snap.activeWorkers.size
                                    val msg = when {
                                        activeCount > 1 -> "Unpacking $activeCount files side by side..."
                                        activeCount == 1 -> "Unpacking ${snap.activeWorkers.first().partitionName}.img..."
                                        else -> "Finishing ROM files..."
                                    }
                                    onProgress(
                                        ZipExtractionProgress(
                                            isExtracting = true,
                                            currentFile = snap.activeWorkers.firstOrNull()?.partitionName?.let { "$it.img" } ?: "",
                                            filesExtracted = snap.completedFiles,
                                            totalFiles = snap.totalFiles,
                                            totalBytesExtracted = snap.bytesExtracted,
                                            totalPayloadBytes = snap.totalBytes,
                                            speedMbPerSec = snap.speedMbPerSec,
                                            percent = minOf(99, 6 + ((snap.overallPercent * 93) / 100)),
                                            statusMessage = msg,
                                            activeWorkers = snap.activeWorkers,
                                            partitions = snap.partitions
                                        )
                                    )
                                }
                            )
                            extractedFiles.addAll(dumpedImages)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (zeroCopyHandled) throw e
            }

            // 2. FALLBACK PATH: High-speed buffered streaming ZIP extraction (2MB buffer)
            if (isZip && !zeroCopyHandled) {
                var totalBytes = 0L
                val freeBytes = StorageVolumeHelper.availableBytes(targetDir)
                val maxZipOutput = RomArchiveExtractor.unpackLimit(freeBytes)
                val pfd = context.contentResolver.openFileDescriptor(zipUri, "r")
                val zipFileSize = pfd?.statSize ?: 0L
                pfd?.close()

                val rawInputStream: InputStream? = context.contentResolver.openInputStream(zipUri)
                if (rawInputStream == null) {
                    return@withContext ExtractionResult(false, targetDir, emptyList(), null, emptyMap(), "Could not open ZIP stream")
                }

                ZipInputStream(BufferedInputStream(rawInputStream, 2 * 1024 * 1024)).use { zipIn ->
                    var entry: ZipEntry? = zipIn.nextEntry
                    var count = 0
                    val buffer = ByteArray(2 * 1024 * 1024) // 2MB buffer for high-speed I/O
                    var lastUiUpdateMs = 0L
                    val fallbackStartMs = System.currentTimeMillis()

                    while (entry != null) {
                        if (isCancelled()) throw CancellationException("Extraction cancelled")
                        val entryName = entry.name
                        val cleanName = entryName.replace('\\', '/').substringAfterLast('/')   // Windows-made zips (audit C19)
                        val declaredEntrySize = entry.size.coerceAtLeast(0L)

                        val isTarget = !entry.isDirectory && (
                            isRomFile(cleanName) || RomArchiveExtractor.isArchiveName(cleanName)
                        )

                        if (isTarget) {
                            require(cleanName.isNotBlank() && cleanName.none { it == '\\' || it == '\u0000' }) {
                                "Invalid ZIP entry name: $entryName"
                            }
                            require(declaredEntrySize <= maxZipOutput - totalBytes) { "Not enough free space to unpack ROM" }
                            val nestedArchive = RomArchiveExtractor.isArchiveName(cleanName)
                            val existing = File(targetDir, cleanName)
                            val duplicate = !nestedArchive && existing.exists()
                            val outFile = if (nestedArchive) File.createTempFile("_nested_", ".tmp", targetDir)
                                else if (duplicate) File.createTempFile("_duplicate_", ".tmp", targetDir)
                                else existing
                            count++
                            var entryBytesRead = 0L

                            fun buildStreamWorker(written: Long): ActiveExtractionWorker {
                                val workerPct = when {
                                    declaredEntrySize > 0L -> ((written * 100L) / declaredEntrySize).toInt().coerceIn(0, 99)
                                    zipFileSize > 0L -> ((totalBytes * 100L) / zipFileSize).toInt().coerceIn(0, 99)
                                    else -> 50
                                }
                                return ActiveExtractionWorker(
                                    partitionName = cleanName.substringBeforeLast('.'),
                                    fileSizeBytes = declaredEntrySize,
                                    bytesWritten = written,
                                    percent = workerPct
                                )
                            }

                            val initElapsedSec = maxOf(0.1, (System.currentTimeMillis() - fallbackStartMs) / 1000.0)
                            onProgress(
                                ZipExtractionProgress(
                                    isExtracting = true,
                                    currentFile = cleanName,
                                    filesExtracted = count - 1,
                                    totalFiles = count,
                                    totalBytesExtracted = totalBytes,
                                    totalPayloadBytes = zipFileSize,
                                    speedMbPerSec = (totalBytes / (1024.0 * 1024.0)) / initElapsedSec,
                                    percent = if (zipFileSize > 0) minOf(70, ((totalBytes * 70) / zipFileSize).toInt()).coerceAtLeast(4) else 30,
                                    statusMessage = "Unpacking $cleanName...",
                                    activeWorkers = listOf(buildStreamWorker(0L))
                                )
                            )

                            FileOutputStream(outFile).use { fos ->
                                var len: Int
                                while (zipIn.read(buffer).also { len = it } > 0) {
                                    if (isCancelled()) throw CancellationException("Extraction cancelled")
                                    require(len <= maxZipOutput - totalBytes) { "Not enough free space to unpack ROM" }
                                    fos.write(buffer, 0, len)
                                    totalBytes += len
                                    entryBytesRead += len
                                    val now = System.currentTimeMillis()
                                    if (now - lastUiUpdateMs >= 80L) {
                                        lastUiUpdateMs = now
                                        val elapsedSec = maxOf(0.1, (now - fallbackStartMs) / 1000.0)
                                        val speedMb = (totalBytes / (1024.0 * 1024.0)) / elapsedSec
                                        onProgress(
                                            ZipExtractionProgress(
                                                isExtracting = true,
                                                currentFile = cleanName,
                                                filesExtracted = count - 1,
                                                totalFiles = count,
                                                totalBytesExtracted = totalBytes,
                                                totalPayloadBytes = zipFileSize,
                                                speedMbPerSec = speedMb,
                                                percent = if (zipFileSize > 0) minOf(70, ((totalBytes * 70) / zipFileSize).toInt()).coerceAtLeast(4) else 35,
                                                statusMessage = "Unpacking $cleanName...",
                                                activeWorkers = listOf(buildStreamWorker(entryBytesRead))
                                            )
                                        )
                                    }
                                }
                            }

                            if (nestedArchive) {
                                try {
                                    if (nestedNames.isNew(cleanName, outFile, isCancelled)) {
                                        RomArchiveExtractor.extract(outFile, cleanName, targetDir,
                                            StorageVolumeHelper.availableBytes(targetDir), isCancelled,
                                            initialDepth = 1, nestedNames = nestedNames)
                                        extractedFiles.addAll(targetDir.walkTopDown().filter { it.isFile && isRomFile(it.name) })
                                    }
                                } finally {
                                    outFile.delete()
                                }
                            } else if (duplicate) {
                                try {
                                    require(RomArchiveExtractor.sameFileContents(existing, outFile, isCancelled)) {
                                        "duplicate file name in archive: $cleanName"
                                    }
                                } finally {
                                    outFile.delete()
                                }
                            } else extractedFiles.add(outFile)

                        }

                        zipIn.closeEntry()
                        entry = zipIn.nextEntry
                    }
                }
            }
            if (!zeroCopyHandled) {
                detectedScript = pickRomScript(extractedFiles)
                // If package contains payload.bin, unpack partition images from it in parallel
                val payloadBin = extractedFiles.firstOrNull { it.name.equals("payload.bin", true) }
                if (payloadBin != null) {
                    require(payloadBin.length() > 0) { "ROM payload.bin is empty" }
                    onProgress(
                        ZipExtractionProgress(
                            isExtracting = true,
                            percent = 70,
                            statusMessage = "Preparing parallel unpack...",
                            activeWorkers = emptyList()
                        )
                    )
                    val payloadOutput = File(targetDir, "_payload_${UUID.randomUUID()}")
                    try {
                        var remaining = StorageVolumeHelper.availableBytes(targetDir)
                        remaining -= remaining / 11
                        for (partition in PayloadDumper.inspectPayloadFile(payloadBin)) {
                            require(partition.sizeBytes >= 0 && partition.sizeBytes <= remaining) {
                                "Not enough free space to extract payload images"
                            }
                            remaining -= partition.sizeBytes
                        }
                        val payloadImages = PayloadDumper.extractPayload(
                            payloadFile = payloadBin,
                            outputDir = payloadOutput,
                            isCancelled = isCancelled,
                            lowRamDevice = lowRamDevice(context),
                            onSnapshot = { snap ->
                                val activeCount = snap.activeWorkers.size
                                val msg = when {
                                    activeCount > 1 -> "Unpacking $activeCount files side by side..."
                                    activeCount == 1 -> "Unpacking ${snap.activeWorkers.first().partitionName}.img..."
                                    else -> "Finishing ROM files..."
                                }
                                onProgress(
                                    ZipExtractionProgress(
                                        isExtracting = true,
                                        currentFile = snap.activeWorkers.firstOrNull()?.partitionName?.let { "$it.img" } ?: "",
                                        filesExtracted = snap.completedFiles,
                                        totalFiles = snap.totalFiles,
                                        totalBytesExtracted = snap.bytesExtracted,
                                        totalPayloadBytes = snap.totalBytes,
                                        speedMbPerSec = snap.speedMbPerSec,
                                        percent = minOf(99, 70 + ((snap.overallPercent * 29) / 100)),
                                        statusMessage = msg,
                                        activeWorkers = snap.activeWorkers,
                                        partitions = snap.partitions
                                    )
                                )
                            }
                        )
                        for (image in payloadImages) {
                            val destination = File(targetDir, image.name)
                            if (destination.exists()) {
                                require(RomArchiveExtractor.sameFileContents(destination, image, isCancelled)) {
                                    "duplicate file name in archive: ${image.name}"
                                }
                            } else require(image.renameTo(destination)) { "Cannot save ${image.name}" }
                            extractedFiles.add(destination)
                        }
                        payloadBin.delete()
                    } finally {
                        payloadOutput.deleteRecursively()
                    }
                }
            }

            // 3. Index extracted files into fileMap
            val index = FileMapIndex<Uri>()
            val imageList = mutableListOf<File>()

            for (file in extractedFiles.distinct()) {
                if (file.exists()) {
                    val uri = file.toUri()
                    val name = file.name

                    index.add(name, uri)

                    if (name.endsWith(".img", ignoreCase = true) || name.endsWith(".bin", ignoreCase = true) || name.endsWith(".raw", ignoreCase = true)) {
                        imageList.add(file)
                    }
                }
            }

            require(imageList.isNotEmpty() || detectedScript != null) { "ROM archive contained no flashable files" }
            val fileMap: Map<String, Uri> = index.build()
            onProgress(
                ZipExtractionProgress(
                    isExtracting = false,
                    filesExtracted = fileMap.size,
                    percent = 100,
                    statusMessage = "${imageList.size} images ready"
                )
            )

            ExtractionResult(
                success = true,
                extractedDir = targetDir,
                extractedImages = imageList,
                detectedScriptFile = detectedScript,
                fileMap = fileMap
            )
        } catch (e: CancellationException) {
            targetDir.deleteRecursively()
            throw e
        } catch (e: Exception) {
            targetDir.deleteRecursively()
            onProgress(
                ZipExtractionProgress(
                    isExtracting = false,
                    statusMessage = "Extraction failed: ${e.message}"
                )
            )
            ExtractionResult(false, targetDir, emptyList(), null, emptyMap(), e.message)
        }
    }

    private fun lowRamDevice(context: Context): Boolean? =
        context.getSystemService(ActivityManager::class.java)?.isLowRamDevice

    /** Everything a flash script can name: images, Qualcomm firmware and Xiaomi's checksum lists (G-08). */
    private val ROM_EXTENSIONS = setOf("img", "bin", "raw", "elf", "mbn", "melf", "bat", "sh")
    private val ROM_LIST_FILES = setOf("crclist.txt", "sparsecrclist.txt")

    internal fun isRomFile(name: String): Boolean =
        name.substringAfterLast('.').lowercase() in ROM_EXTENSIONS || name.lowercase() in ROM_LIST_FILES

    private fun canReopen(file: File): Boolean =
        runCatching { FileInputStream(file).use { it.read() } >= 0 }.getOrDefault(false)

    internal fun selectBestScriptName(candidates: Collection<String>): String? {
        return candidates
            .filter { name ->
                val base = name.substringAfterLast('/').substringAfterLast('\\').lowercase()
                base.endsWith(".bat") || base.endsWith(".sh")
            }
            .minWithOrNull(
                compareBy<String>(
                    { name ->
                        val base = name.substringAfterLast('/').substringAfterLast('\\').lowercase()
                        when {
                            base.contains("lock") -> 4
                            base.contains("except_storage") || base.contains("except_data") || base.contains("keep_data") -> 0
                            base == "flash_all.bat" || base == "flash_all.sh" || base.contains("flash") -> 1
                            base.contains("install") -> 2
                            else -> 3
                        }
                    },
                    { name ->
                        val base = name.substringAfterLast('/').substringAfterLast('\\').lowercase()
                        if (base.endsWith(".bat")) 0 else 1
                    },
                    { name -> name.count { it == '/' || it == '\\' } },
                    { name -> name.lowercase() }
                )
            )
    }

    private fun pickRomScript(files: List<File>): File? {
        val chosen = selectBestScriptName(files.map { it.name }) ?: return null
        return files.firstOrNull { it.name == chosen }
    }

    internal data class ZipCdRecord(
        val name: String,
        val method: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHdrOffset: Long,
        val crc32: Long = 0L,
        val flags: Int = 0
    ) {
        /** Bit 0 = encrypted, method 99 = AES: the bytes are ciphertext, never an image. */
        val isEncrypted: Boolean get() = (flags and 1) != 0 || method == 99
    }

    private class BoundedChannelInputStream(
        private val channel: FileChannel,
        startOffset: Long,
        length: Long
    ) : InputStream() {
        private var cursor = startOffset
        private val endOffset = startOffset + length
        private val single = ByteArray(1)

        override fun read(): Int {
            val r = read(single, 0, 1)
            return if (r == -1) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val remaining = endOffset - cursor
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val buf = ByteBuffer.wrap(b, off, toRead)
            val read = channel.read(buf, cursor)
            if (read <= 0) return -1
            cursor += read
            return read
        }
    }

    private fun readChannelFully(channel: FileChannel, buf: ByteBuffer) {
        while (buf.hasRemaining()) {
            if (channel.read(buf) <= 0) break
        }
    }

    internal fun scanZipCentralDirectory(channel: FileChannel): List<ZipCdRecord> {
        val fileSize = channel.size()
        if (fileSize < 22) return emptyList()

        val searchSize = minOf(fileSize, 22L + 65535L).toInt()   // EOCD + largest possible comment
        val tailBuf = ByteBuffer.allocate(searchSize).order(ByteOrder.LITTLE_ENDIAN)
        channel.position(fileSize - searchSize)
        readChannelFully(channel, tailBuf)
        tailBuf.flip()

        // Prefer a signature whose comment length ends exactly at the end of file: a signature inside a comment does not (audit C17).
        var eocdPos = -1
        var looseMatch = -1
        for (i in (searchSize - 22) downTo 0) {
            if (tailBuf.getInt(i) == 0x06054B50) {
                if (i + 22 + (tailBuf.getShort(i + 20).toInt() and 0xFFFF) == searchSize) {
                    eocdPos = i
                    break
                }
                if (looseMatch < 0) looseMatch = i
            }
        }
        if (eocdPos < 0) eocdPos = looseMatch
        if (eocdPos < 0) return emptyList()

        var cdOffset = tailBuf.getInt(eocdPos + 16).toLong() and 0xFFFFFFFFL
        var totalEntries = (tailBuf.getShort(eocdPos + 10).toInt() and 0xFFFF).toLong()

        // Check for ZIP64 End of Central Directory Locator (0x07064B50) before standard EOCD
        val locPos = (eocdPos - 20)
        val eocdOffsetInFile = (fileSize - searchSize) + eocdPos
        var zip64EocdOffset = -1L
        if (locPos >= 0 && tailBuf.getInt(locPos) == 0x07064B50) {
            zip64EocdOffset = tailBuf.getLong(locPos + 8)
        } else if (eocdOffsetInFile >= 20L) {
            val locBuf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            channel.position(eocdOffsetInFile - 20L)
            if (channel.read(locBuf) >= 20) {
                locBuf.flip()
                if (locBuf.getInt(0) == 0x07064B50) {
                    zip64EocdOffset = locBuf.getLong(8)
                }
            }
        }

        if (zip64EocdOffset in 0 until fileSize) {
            val z64Buf = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
            channel.position(zip64EocdOffset)
            if (channel.read(z64Buf) >= 56) {
                z64Buf.flip()
                if (z64Buf.getInt(0) == 0x06064B50) {
                    totalEntries = z64Buf.getLong(32)
                    cdOffset = z64Buf.getLong(48)
                }
            }
        }

        if (cdOffset >= fileSize) return emptyList()

        // Read the entire Central Directory in one buffered NIO read (eliminates hundreds of tiny FUSE/SAF syscalls)
        val cdSize = if (zip64EocdOffset in 0 until fileSize) {
            val z64Buf = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
            channel.position(zip64EocdOffset)
            if (channel.read(z64Buf) >= 56) {
                z64Buf.flip()
                if (z64Buf.getInt(0) == 0x06064B50) z64Buf.getLong(40) else 0L
            } else 0L
        } else {
            tailBuf.getInt(eocdPos + 12).toLong() and 0xFFFFFFFFL
        }

        if (cdSize in 46L..(16L * 1024L * 1024L) && cdOffset + cdSize <= fileSize) {
            val cdBuf = ByteBuffer.allocate(cdSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            channel.position(cdOffset)
            readChannelFully(channel, cdBuf)
            cdBuf.flip()
            val result = ArrayList<ZipCdRecord>(minOf(totalEntries, 4096L).toInt().coerceAtLeast(16))
            for (i in 0 until minOf(totalEntries, 1_000_000L)) {
                if (cdBuf.remaining() < 46) break
                if (cdBuf.getInt() != 0x02014B50) break

                cdBuf.position(cdBuf.position() + 4) // skip versionMadeBy(2), versionNeeded(2)
                val flags = cdBuf.getShort().toInt() and 0xFFFF
                val method = cdBuf.getShort().toInt() and 0xFFFF
                cdBuf.position(cdBuf.position() + 4) // skip modTime(2), modDate(2)
                val crc32 = cdBuf.getInt().toLong() and 0xFFFFFFFFL
                var compressedSize = cdBuf.getInt().toLong() and 0xFFFFFFFFL
                var uncompressedSize = cdBuf.getInt().toLong() and 0xFFFFFFFFL
                val nameLen = cdBuf.getShort().toInt() and 0xFFFF
                val extraLen = cdBuf.getShort().toInt() and 0xFFFF
                val commentLen = cdBuf.getShort().toInt() and 0xFFFF
                cdBuf.position(cdBuf.position() + 8) // skip diskStart(2), intAttr(2), extAttr(4)
                var localHdrOffset = cdBuf.getInt().toLong() and 0xFFFFFFFFL

                if (cdBuf.remaining() < nameLen + extraLen + commentLen) break
                val nameBytes = ByteArray(nameLen)
                cdBuf.get(nameBytes)
                val entryName = String(nameBytes, Charsets.UTF_8)

                var extraBytes: ByteArray? = null
                if (extraLen > 0) {
                    extraBytes = ByteArray(extraLen)
                    cdBuf.get(extraBytes)
                }
                if (commentLen > 0) {
                    cdBuf.position(cdBuf.position() + commentLen)
                }

                if (extraBytes != null && (uncompressedSize == 0xFFFFFFFFL || compressedSize == 0xFFFFFFFFL || localHdrOffset == 0xFFFFFFFFL)) {
                    val eb = ByteBuffer.wrap(extraBytes).order(ByteOrder.LITTLE_ENDIAN)
                    while (eb.remaining() >= 4) {
                        val tag = eb.getShort().toInt() and 0xFFFF
                        val sz = eb.getShort().toInt() and 0xFFFF
                        val nextPos = eb.position() + sz
                        if (tag == 0x0001) {
                            if (uncompressedSize == 0xFFFFFFFFL && eb.remaining() >= 8) uncompressedSize = eb.getLong()
                            if (compressedSize == 0xFFFFFFFFL && eb.remaining() >= 8) compressedSize = eb.getLong()
                            if (localHdrOffset == 0xFFFFFFFFL && eb.remaining() >= 8) localHdrOffset = eb.getLong()
                            break
                        }
                        if (nextPos <= eb.limit()) eb.position(nextPos) else break
                    }
                }
                result.add(ZipCdRecord(entryName, method, compressedSize, uncompressedSize, localHdrOffset, crc32, flags))
            }
            return result
        }

        channel.position(cdOffset)
        val headerBuf = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
        val result = ArrayList<ZipCdRecord>(minOf(totalEntries, 4096L).toInt().coerceAtLeast(16))

        for (i in 0 until minOf(totalEntries, 1_000_000L)) {
            headerBuf.clear()
            readChannelFully(channel, headerBuf)
            if (headerBuf.position() < 46) break
            headerBuf.flip()
            if (headerBuf.getInt(0) != 0x02014B50) break

            val flags = headerBuf.getShort(8).toInt() and 0xFFFF
            val method = headerBuf.getShort(10).toInt() and 0xFFFF
            val crc32 = headerBuf.getInt(16).toLong() and 0xFFFFFFFFL
            var compressedSize = headerBuf.getInt(20).toLong() and 0xFFFFFFFFL
            var uncompressedSize = headerBuf.getInt(24).toLong() and 0xFFFFFFFFL
            val nameLen = headerBuf.getShort(28).toInt() and 0xFFFF
            val extraLen = headerBuf.getShort(30).toInt() and 0xFFFF
            val commentLen = headerBuf.getShort(32).toInt() and 0xFFFF
            var localHdrOffset = headerBuf.getInt(42).toLong() and 0xFFFFFFFFL

            val nameBytes = ByteArray(nameLen)
            readChannelFully(channel, ByteBuffer.wrap(nameBytes))
            val entryName = String(nameBytes, Charsets.UTF_8)

            var extraBytes: ByteArray? = null
            if (extraLen > 0) {
                extraBytes = ByteArray(extraLen)
                readChannelFully(channel, ByteBuffer.wrap(extraBytes))
            }

            if (commentLen > 0) {
                channel.position(channel.position() + commentLen)
            }

            // ZIP64 Extended Information Extra Field (Tag 0x0001)
            if (extraBytes != null && (uncompressedSize == 0xFFFFFFFFL || compressedSize == 0xFFFFFFFFL || localHdrOffset == 0xFFFFFFFFL)) {
                val eb = ByteBuffer.wrap(extraBytes).order(ByteOrder.LITTLE_ENDIAN)
                while (eb.remaining() >= 4) {
                    val tag = eb.getShort().toInt() and 0xFFFF
                    val sz = eb.getShort().toInt() and 0xFFFF
                    val nextPos = eb.position() + sz
                    if (tag == 0x0001) {
                        if (uncompressedSize == 0xFFFFFFFFL && eb.remaining() >= 8) {
                            uncompressedSize = eb.getLong()
                        }
                        if (compressedSize == 0xFFFFFFFFL && eb.remaining() >= 8) {
                            compressedSize = eb.getLong()
                        }
                        if (localHdrOffset == 0xFFFFFFFFL && eb.remaining() >= 8) {
                            localHdrOffset = eb.getLong()
                        }
                        break
                    }
                    if (nextPos <= eb.limit()) {
                        eb.position(nextPos)
                    } else break
                }
            }

            result.add(ZipCdRecord(entryName, method, compressedSize, uncompressedSize, localHdrOffset, crc32, flags))
        }
        return result
    }

    internal fun resolveZipEntryLocation(channel: FileChannel, record: ZipCdRecord): ZipEntryLocation? {
        val locBuf = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
        channel.position(record.localHdrOffset)
        readChannelFully(channel, locBuf)
        if (locBuf.position() < 30) return null
        locBuf.flip()
        if (locBuf.getInt(0) != 0x04034B50) return null

        val locNameLen = locBuf.getShort(26).toInt() and 0xFFFF
        val locExtraLen = locBuf.getShort(28).toInt() and 0xFFFF
        val dataStart = record.localHdrOffset + 30 + locNameLen + locExtraLen
        return ZipEntryLocation(
            name = record.name,
            dataOffset = dataStart,
            uncompressedSize = record.uncompressedSize,
            compressionMethod = record.method,
            compressedSize = record.compressedSize,
            crc32 = record.crc32,
            encrypted = record.isEncrypted
        )
    }

    /**
     * Fast binary parser that reads the ZIP Central Directory (supporting both standard ZIP and ZIP64)
     * to locate an entry in < 5ms without unpacking any files.
     */
    internal fun findZipEntry(
        channel: FileChannel,
        targetSuffix: String,
        preferredContains: String? = null,
        allowFallback: Boolean = true
    ): ZipEntryLocation? {
        val records = scanZipCentralDirectory(channel)
        var fallbackMatch: ZipCdRecord? = null
        for (rec in records) {
            // A file name is matched by base name: `evil_payload.bin` is not `payload.bin` (audit C16).
            val matches = if ('/' in targetSuffix) rec.name.endsWith(targetSuffix, ignoreCase = true)
                else rec.name.replace('\\', '/').substringAfterLast('/').equals(targetSuffix, ignoreCase = true)
            if (matches) {
                if (preferredContains == null || rec.name.contains(preferredContains, ignoreCase = true)) {
                    return resolveZipEntryLocation(channel, rec)
                }
                if (fallbackMatch == null) {
                    fallbackMatch = rec
                }
            }
        }
        return fallbackMatch?.takeIf { allowFallback }?.let { resolveZipEntryLocation(channel, it) }
    }

    fun sanitizeArchiveFolderName(archiveName: String): String {
        val stripped = archiveName.trim()
            .replace(Regex("\\.zip$", RegexOption.IGNORE_CASE), "")
        val cleaned = stripped
            .replace(Regex("[\\\\/:*?\"<>|]+"), "_")
            .replace(Regex("\\s+"), "_")
            .trim('_', '.', ' ')
            .take(56)
        return cleaned.ifBlank { "extracted_rom" }
    }

    private fun isDirectImageEntryName(entryName: String): Boolean {
        val cleanName = entryName.replace('\\', '/').substringAfterLast('/')
        if (cleanName.isBlank() || cleanName.equals("payload.bin", ignoreCase = true)) return false
        val low = cleanName.lowercase(Locale.US)
        return low.endsWith(".img") || low.endsWith(".bin") || low.endsWith(".raw")
    }

    private fun zipPartitionSortPriority(stem: String): Int {
        val low = stem.lowercase(Locale.US)
        return when (low) {
            "init_boot" -> 0
            "boot" -> 1
            "vendor_boot" -> 2
            "vendor_kernel_boot" -> 3
            "recovery" -> 4
            "dtbo" -> 5
            "vbmeta" -> 6
            "vbmeta_system", "vbmeta_vendor" -> 7
            else -> when (classifyPartitionCategory(low)) {
                "Core" -> 8
                "VBMeta" -> 9
                "Firmware" -> 10
                "Extra" -> 11
                "Super Wipe" -> 12
                else -> 13
            }
        }
    }

    private fun sortZipPartitionEntries(entries: List<ZipPartitionEntry>): List<ZipPartitionEntry> {
        return entries.distinctBy { it.id }.sortedWith(
            compareBy<ZipPartitionEntry>(
                { zipPartitionSortPriority(FlashScriptParser.normalizePartitionStem(it.name)) },
                { it.outputFileName.lowercase(Locale.US) },
                { it.id }
            )
        )
    }

    internal fun isPayloadChannel(channel: FileChannel): Boolean {
        if (channel.size() < 24L) return false
        val buf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
        channel.position(0L)
        readChannelFully(channel, buf)
        buf.flip()
        return buf.remaining() >= 4 && buf.getInt() == PayloadDumper.PAYLOAD_MAGIC
    }

    internal fun isPayloadStream(stream: InputStream): Boolean {
        if (!stream.markSupported()) return false
        stream.mark(16)
        val magicBuf = ByteArray(4)
        var readBytes = 0
        while (readBytes < 4) {
            val r = stream.read(magicBuf, readBytes, 4 - readBytes)
            if (r <= 0) break
            readBytes += r
        }
        stream.reset()
        if (readBytes < 4) return false
        val magic = ((magicBuf[0].toInt() and 0xFF) shl 24) or
                ((magicBuf[1].toInt() and 0xFF) shl 16) or
                ((magicBuf[2].toInt() and 0xFF) shl 8) or
                (magicBuf[3].toInt() and 0xFF)
        return magic == PayloadDumper.PAYLOAD_MAGIC
    }

    internal fun inspectZipChannel(channel: FileChannel, archiveName: String): ZipInspectionResult {
        // FAST PATH: Direct raw payload.bin file inspection in milliseconds
        if (isPayloadChannel(channel)) {
            val summaries = PayloadDumper.inspectPayloadFromChannel(channel, 0L, channel.size())
            val entries = summaries.map { part ->
                ZipPartitionEntry(
                    id = "PAYLOAD:${part.name}",
                    name = part.name,
                    outputFileName = "${part.name}.img",
                    sizeBytes = maxOf(0L, part.sizeBytes),
                    origin = ZipPartitionOrigin.PAYLOAD_BIN,
                    category = classifyPartitionCategory(part.name)
                )
            }
            val sorted = sortZipPartitionEntries(entries)
            return if (sorted.isEmpty()) {
                ZipInspectionResult(
                    success = false,
                    archiveName = archiveName,
                    hasPayloadBin = true,
                    partitions = emptyList(),
                    errorMessage = "No partition summaries found in payload.bin"
                )
            } else {
                ZipInspectionResult(
                    success = true,
                    archiveName = archiveName,
                    hasPayloadBin = true,
                    partitions = sorted
                )
            }
        }

        val records = scanZipCentralDirectory(channel)
        if (records.isEmpty()) {
            return ZipInspectionResult(
                success = false,
                archiveName = archiveName,
                hasPayloadBin = false,
                partitions = emptyList(),
                errorMessage = "Invalid or empty ZIP archive"
            )
        }

        val entries = mutableListOf<ZipPartitionEntry>()
        var hasPayload = false
        val payloadRecord = records.firstOrNull {
            it.name.replace('\\', '/').substringAfterLast('/').equals("payload.bin", ignoreCase = true)
        }
        if (payloadRecord != null) {
            hasPayload = true
            val loc = resolveZipEntryLocation(channel, payloadRecord)
                ?: return ZipInspectionResult(
                    success = false,
                    archiveName = archiveName,
                    hasPayloadBin = true,
                    partitions = emptyList(),
                    errorMessage = "Unable to read payload.bin header"
                )
            val summaries = when (loc.compressionMethod) {
                0 -> PayloadDumper.inspectPayloadFromChannel(channel, loc.dataOffset, loc.uncompressedSize)
                8 -> {
                    val inflater = Inflater(true)
                    try {
                        InflaterInputStream(
                            BufferedInputStream(
                                BoundedChannelInputStream(channel, loc.dataOffset, loc.compressedSize),
                                64 * 1024
                            ),
                            inflater
                        ).use { inf ->
                            PayloadDumper.inspectPayloadFromStream(inf)
                        }
                    } finally {
                        inflater.end()
                    }
                }
                else -> throw IllegalStateException("Unsupported ZIP compression method ${loc.compressionMethod} for payload.bin")
            }
            for (part in summaries) {
                entries.add(
                    ZipPartitionEntry(
                        id = "PAYLOAD:${part.name}",
                        name = part.name,
                        outputFileName = "${part.name}.img",
                        sizeBytes = maxOf(0L, part.sizeBytes),
                        origin = ZipPartitionOrigin.PAYLOAD_BIN,
                        category = classifyPartitionCategory(part.name)
                    )
                )
            }
        }

        for (rec in records) {
            val normalizedPath = rec.name.replace('\\', '/')
            if (normalizedPath.endsWith("/")) continue
            val cleanName = normalizedPath.substringAfterLast('/')
            if (isDirectImageEntryName(cleanName)) {
                val stem = FlashScriptParser.normalizePartitionStem(cleanName)
                entries.add(
                    ZipPartitionEntry(
                        id = "ZIP:$normalizedPath",
                        name = cleanName.substringBeforeLast('.'),
                        outputFileName = cleanName,
                        sizeBytes = maxOf(0L, rec.uncompressedSize),
                        origin = ZipPartitionOrigin.DIRECT_ZIP_ENTRY,
                        category = classifyPartitionCategory(stem),
                        zipEntryPath = rec.name
                    )
                )
            }
        }

        val sorted = sortZipPartitionEntries(entries)
        return if (sorted.isEmpty()) {
            ZipInspectionResult(
                success = false,
                archiveName = archiveName,
                hasPayloadBin = hasPayload,
                partitions = emptyList(),
                errorMessage = "No .img partitions or payload.bin entries found in archive"
            )
        } else {
            ZipInspectionResult(
                success = true,
                archiveName = archiveName,
                hasPayloadBin = hasPayload,
                partitions = sorted
            )
        }
    }

    private fun inspectZipStream(
        rawStream: InputStream,
        archiveName: String,
        isCancelled: () -> Boolean = { false }
    ): ZipInspectionResult {
        val buffered = if (rawStream is BufferedInputStream) rawStream else BufferedInputStream(rawStream, 2 * 1024 * 1024)
        if (isPayloadStream(buffered)) {
            val summaries = PayloadDumper.inspectPayloadFromStream(buffered)
            val entries = summaries.map { part ->
                ZipPartitionEntry(
                    id = "PAYLOAD:${part.name}",
                    name = part.name,
                    outputFileName = "${part.name}.img",
                    sizeBytes = maxOf(0L, part.sizeBytes),
                    origin = ZipPartitionOrigin.PAYLOAD_BIN,
                    category = classifyPartitionCategory(part.name)
                )
            }
            val sorted = sortZipPartitionEntries(entries)
            return if (sorted.isEmpty()) {
                ZipInspectionResult(
                    success = false,
                    archiveName = archiveName,
                    hasPayloadBin = true,
                    partitions = emptyList(),
                    errorMessage = "No partition summaries found in payload.bin"
                )
            } else {
                ZipInspectionResult(
                    success = true,
                    archiveName = archiveName,
                    hasPayloadBin = true,
                    partitions = sorted
                )
            }
        }

        val entries = mutableListOf<ZipPartitionEntry>()
        var hasPayload = false
        ZipInputStream(buffered).use { zipIn ->
            var entry = zipIn.nextEntry
            while (entry != null) {
                if (isCancelled()) throw CancellationException("Inspection cancelled")
                val normalizedPath = entry.name.replace('\\', '/')
                val cleanName = normalizedPath.substringAfterLast('/')
                if (!entry.isDirectory) {
                    if (cleanName.equals("payload.bin", ignoreCase = true)) {
                        hasPayload = true
                        val summaries = PayloadDumper.inspectPayloadFromStream(zipIn)
                        for (part in summaries) {
                            entries.add(
                                ZipPartitionEntry(
                                    id = "PAYLOAD:${part.name}",
                                    name = part.name,
                                    outputFileName = "${part.name}.img",
                                    sizeBytes = maxOf(0L, part.sizeBytes),
                                    origin = ZipPartitionOrigin.PAYLOAD_BIN,
                                    category = classifyPartitionCategory(part.name)
                                )
                            )
                        }
                        // AOSP OTA zips contain only payload.bin as their image container; avoid scanning GBs on non-seekable streams
                        if (entries.isNotEmpty()) break
                    } else if (isDirectImageEntryName(cleanName)) {
                        val stem = FlashScriptParser.normalizePartitionStem(cleanName)
                        entries.add(
                            ZipPartitionEntry(
                                id = "ZIP:$normalizedPath",
                                name = cleanName.substringBeforeLast('.'),
                                outputFileName = cleanName,
                                sizeBytes = entry.size.coerceAtLeast(0L),
                                origin = ZipPartitionOrigin.DIRECT_ZIP_ENTRY,
                                category = classifyPartitionCategory(stem),
                                zipEntryPath = entry.name
                            )
                        )
                    }
                }
                zipIn.closeEntry()
                entry = zipIn.nextEntry
            }
        }
        val sorted = sortZipPartitionEntries(entries)
        return if (sorted.isEmpty()) {
            ZipInspectionResult(
                success = false,
                archiveName = archiveName,
                hasPayloadBin = hasPayload,
                partitions = emptyList(),
                errorMessage = "No .img partitions or payload.bin entries found in archive"
            )
        } else {
            ZipInspectionResult(
                success = true,
                archiveName = archiveName,
                hasPayloadBin = hasPayload,
                partitions = sorted
            )
        }
    }

    /**
     * Pure-JVM testable inspection helper operating on a local ZIP file.
     */
    suspend fun inspectZipFilePartitions(
        zipFile: File,
        archiveDisplayName: String = zipFile.name
    ): ZipInspectionResult = withContext(Dispatchers.IO) {
        try {
            if (!zipFile.exists() || !zipFile.isFile) {
                return@withContext ZipInspectionResult(
                    success = false,
                    archiveName = archiveDisplayName,
                    hasPayloadBin = false,
                    partitions = emptyList(),
                    errorMessage = "ZIP file not found"
                )
            }
            RandomAccessFile(zipFile, "r").use { raf ->
                inspectZipChannel(raf.channel, archiveDisplayName)
            }
        } catch (e: Exception) {
            ZipInspectionResult(
                success = false,
                archiveName = archiveDisplayName,
                hasPayloadBin = false,
                partitions = emptyList(),
                errorMessage = e.message ?: "Failed to read ZIP archive"
            )
        }
    }

    /**
     * Quickly inspects any ROM ZIP (A/B payload.bin or Fastboot .img archive) via zero-copy FileChannel
     * or streaming fallback without extracting multi-gigabyte images.
     */
    suspend fun inspectRomZipPartitions(
        context: Context,
        zipUri: Uri,
        archiveDisplayName: String,
        isCancelled: () -> Boolean = { false }
    ): ZipInspectionResult = withContext(Dispatchers.IO) {
        try {
            // 0. Direct local File check for file:// scheme or direct filesystem path (< 5ms)
            val directFile = try {
                when {
                    zipUri.scheme.equals("file", ignoreCase = true) -> zipUri.path?.let { File(it) }
                    zipUri.scheme == null && !zipUri.path.isNullOrBlank() -> File(zipUri.path!!)
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
            if (directFile != null && directFile.exists() && directFile.isFile) {
                return@withContext inspectZipFilePartitions(directFile, archiveDisplayName)
            }

            // 1. Seekable FileChannel path (handles STORED & DEFLATE payload/img entries or raw payload.bin in milliseconds)
            val channelResult = try {
                context.contentResolver.openFileDescriptor(zipUri, "r")?.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { fis ->
                        val ch = fis.channel
                        if (ch.size() >= 22L) {
                            inspectZipChannel(ch, archiveDisplayName)
                        } else null
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
            if (channelResult != null && (channelResult.success || channelResult.hasPayloadBin || channelResult.partitions.isNotEmpty())) {
                return@withContext channelResult
            }

            // 2. Non-seekable SAF InputStream fallback
            if (isCancelled()) throw CancellationException("Inspection cancelled")
            val stream = context.contentResolver.openInputStream(zipUri)
                ?: return@withContext ZipInspectionResult(
                    success = false,
                    archiveName = archiveDisplayName,
                    hasPayloadBin = false,
                    partitions = emptyList(),
                    errorMessage = "Could not open ZIP archive"
                )
            stream.use { inspectZipStream(it, archiveDisplayName, isCancelled) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            ZipInspectionResult(
                success = false,
                archiveName = archiveDisplayName,
                hasPayloadBin = false,
                partitions = emptyList(),
                errorMessage = e.message ?: "Failed to read ZIP archive"
            )
        }
    }

    private fun canWriteDirectlyInDir(dir: File): Boolean {
        return try {
            if (!dir.exists() && !dir.mkdirs()) return false
            if (!dir.isDirectory) return false
            val probe = File(dir, ".uni_write_probe_${System.nanoTime()}")
            probe.writeText("ok")
            val ok = probe.exists()
            probe.delete()
            ok
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Pure-JVM testable selective extraction directly into [outputDir].
     */
    suspend fun extractSelectedPartitionsToDir(
        zipFile: File,
        selectedEntries: List<ZipPartitionEntry>,
        outputDir: File,
        isCancelled: () -> Boolean = { false },
        onLog: (String) -> Unit = {},
        onProgress: (ZipExtractionProgress) -> Unit = {}
    ): List<File> = withContext(Dispatchers.IO) {
        RandomAccessFile(zipFile, "r").use { raf ->
            extractSelectedFromSeekableChannel(
                channel = raf.channel,
                selectedEntries = selectedEntries,
                outputDir = outputDir,
                tempRootDir = File(outputDir, ".uni_tmp"),
                isCancelled = isCancelled,
                onLog = onLog,
                onProgress = onProgress
            )
        }
    }

    private suspend fun extractSelectedFromSeekableChannel(
        channel: FileChannel,
        selectedEntries: List<ZipPartitionEntry>,
        outputDir: File,
        tempRootDir: File,
        isCancelled: () -> Boolean,
        onLog: (String) -> Unit,
        lowRamDevice: Boolean? = null,
        onProgress: (ZipExtractionProgress) -> Unit
    ): List<File> {
        outputDir.mkdirs()
        if (selectedEntries.isEmpty()) return emptyList()

        val payloadSelections = selectedEntries
            .filter { it.origin == ZipPartitionOrigin.PAYLOAD_BIN }
            .map { it.name }
            .toSet()
        val directSelections = selectedEntries.filter { it.origin == ZipPartitionOrigin.DIRECT_ZIP_ENTRY }
        val totalSelectedCount = selectedEntries.size
        sweepStalePartFiles(outputDir)
        val totalExpectedBytes = selectedEntries.sumOf { maxOf(0L, it.sizeBytes) }.coerceAtLeast(1L)
        val startMs = System.currentTimeMillis()
        var highestPct = 0

        fun forwardPayloadSnapshot(snap: PayloadDumper.PayloadProgressSnapshot) {
            val elapsedSec = maxOf(0.1, (System.currentTimeMillis() - startMs) / 1000.0)
            val combinedDone = snap.bytesExtracted
            val speedMb = (combinedDone / (1024.0 * 1024.0)) / elapsedSec
            val rawPct = if (directSelections.isEmpty() && snap.completedFiles >= snap.totalFiles) {
                100
            } else {
                ((combinedDone * 100L) / totalExpectedBytes).toInt().coerceIn(0, 99)
            }
            highestPct = maxOf(highestPct, rawPct)
            val activeNames = snap.activeWorkers.size
            val msg = when {
                activeNames > 1 -> "Extracting $activeNames partitions..."
                activeNames == 1 -> "Extracting ${snap.activeWorkers.first().partitionName}.img..."
                else -> "Finishing payload extraction..."
            }
            onProgress(
                ZipExtractionProgress(
                    isExtracting = true,
                    currentFile = snap.activeWorkers.firstOrNull()?.partitionName?.let { "$it.img" } ?: "",
                    filesExtracted = snap.completedFiles,
                    totalFiles = totalSelectedCount,
                    totalBytesExtracted = combinedDone,
                    totalPayloadBytes = totalExpectedBytes,
                    speedMbPerSec = speedMb,
                    percent = highestPct,
                    statusMessage = msg,
                    activeWorkers = snap.activeWorkers,
                    partitions = snap.partitions
                )
            )
        }

        // FAST PATH: Direct raw payload.bin extraction directly from FileChannel
        if (isPayloadChannel(channel)) {
            if (payloadSelections.isEmpty()) return emptyList()
            if (isCancelled()) throw CancellationException("Extraction cancelled")
            return PayloadDumper.extractPayloadFromChannel(
                channel = channel,
                baseOffset = 0L,
                totalSize = channel.size(),
                outputDir = outputDir,
                targetPartitions = payloadSelections,
                isCancelled = isCancelled,
                lowRamDevice = lowRamDevice,
                onSnapshot = ::forwardPayloadSnapshot
            )
        }

        val records = scanZipCentralDirectory(channel)
        val outFiles = mutableListOf<File>()
        var cumulativeBytesDone = 0L
        var filesDoneCount = 0

        // 1. Extract selected payload.bin partitions
        if (payloadSelections.isNotEmpty()) {
            if (isCancelled()) throw CancellationException("Extraction cancelled")
            val payloadRec = records.firstOrNull {
                it.name.replace('\\', '/').substringAfterLast('/').equals("payload.bin", ignoreCase = true)
            } ?: throw IllegalStateException("payload.bin not found in archive")
            val loc = resolveZipEntryLocation(channel, payloadRec)
                ?: throw IllegalStateException("Unable to locate payload.bin inside archive")

            val payloadWeightTotal = selectedEntries
                .filter { it.origin == ZipPartitionOrigin.PAYLOAD_BIN }
                .sumOf { maxOf(0L, it.sizeBytes) }
                .coerceAtLeast(1L)

            val dumped: List<File> = when (loc.compressionMethod) {
                0 -> {
                    PayloadDumper.extractPayloadFromChannel(
                        channel = channel,
                        baseOffset = loc.dataOffset,
                        totalSize = loc.uncompressedSize,
                        outputDir = outputDir,
                        targetPartitions = payloadSelections,
                        isCancelled = isCancelled,
                        lowRamDevice = lowRamDevice,
                        onSnapshot = ::forwardPayloadSnapshot
                    )
                }
                8 -> {
                    try {
                        val inflater = Inflater(true)
                        try {
                            InflaterInputStream(
                                BufferedInputStream(
                                    BoundedChannelInputStream(channel, loc.dataOffset, loc.compressedSize),
                                    2 * 1024 * 1024
                                ),
                                inflater
                            ).use { inf ->
                                PayloadDumper.extractPayloadFromStream(
                                    stream = inf,
                                    outputDir = outputDir,
                                    targetPartitions = payloadSelections,
                                    isCancelled = isCancelled,
                                    onSnapshot = ::forwardPayloadSnapshot
                                )
                            }
                        } finally {
                            inflater.end()
                        }
                    } catch (_: PayloadDumper.NonSequentialPayloadException) {
                        // Rare fallback for out-of-order extents: spool payload.bin temporarily, extract, and delete
                        tempRootDir.mkdirs()
                        val tempPayload = File(tempRootDir, "payload_spool.bin")
                        try {
                            val inflater = Inflater(true)
                            try {
                                InflaterInputStream(
                                    BufferedInputStream(
                                        BoundedChannelInputStream(channel, loc.dataOffset, loc.compressedSize),
                                        2 * 1024 * 1024
                                    ),
                                    inflater
                                ).use { inf ->
                                    FileOutputStream(tempPayload).use { fos ->
                                        val buf = ByteArray(2 * 1024 * 1024)
                                        var r: Int
                                        while (inf.read(buf).also { r = it } > 0) {
                                            if (isCancelled()) throw CancellationException("Extraction cancelled")
                                            fos.write(buf, 0, r)
                                        }
                                    }
                                }
                            } finally {
                                inflater.end()
                            }
                            PayloadDumper.extractPayload(
                                payloadFile = tempPayload,
                                outputDir = outputDir,
                                targetPartitions = payloadSelections,
                                isCancelled = isCancelled,
                                lowRamDevice = lowRamDevice,
                                onSnapshot = ::forwardPayloadSnapshot
                            )
                        } finally {
                            try { tempPayload.delete() } catch (_: Exception) {}
                            try { tempRootDir.deleteRecursively() } catch (_: Exception) {}
                        }
                    }
                }
                else -> throw IllegalStateException("Unsupported ZIP compression method ${loc.compressionMethod}")
            }
            outFiles.addAll(dumped)
            filesDoneCount += dumped.size
            cumulativeBytesDone += payloadWeightTotal
        }

        // 2. Extract selected direct .img/.bin entries
        val usedNames = outFiles.mapTo(mutableSetOf()) { it.name.lowercase(Locale.US) }
        val recordByPath = records.associateBy { it.name }
        val buf = ByteArray(2 * 1024 * 1024)
        var lastUiMs = 0L

        for (sel in directSelections) {
            if (isCancelled()) throw CancellationException("Extraction cancelled")
            val cd = sel.zipEntryPath?.let { recordByPath[it] }
                ?: records.firstOrNull {
                    it.name.replace('\\', '/').substringAfterLast('/')
                        .equals(sel.outputFileName, ignoreCase = true)
                }
                ?: throw IllegalStateException("'${sel.outputFileName}' was not found in the archive")
            val loc = resolveZipEntryLocation(channel, cd)
                ?: throw IllegalStateException("The ZIP entry of '${sel.outputFileName}' cannot be read (damaged local header)")
            if (loc.encrypted) {
                throw IllegalStateException("'${sel.outputFileName}' is encrypted inside the ZIP and cannot be extracted")
            }

            var targetName = sel.outputFileName
            if (targetName.lowercase(Locale.US) in usedNames) {
                val base = targetName.substringBeforeLast('.')
                val ext = targetName.substringAfterLast('.', "img")
                var suffix = 2
                while ("${base}_$suffix.$ext".lowercase(Locale.US) in usedNames) suffix++
                targetName = "${base}_$suffix.$ext"
            }
            usedNames.add(targetName.lowercase(Locale.US))

            val outFile = File(outputDir, targetName)
            // Written under a hidden name and renamed only after size and CRC-32 match, so a kill mid-copy never leaves
            // a truncated image under its real name and a failed re-extract keeps the earlier good file (audit C1/C2).
            val partFile = File(outputDir, ".$targetName.part")
            var writtenEntryBytes = 0L
            val entryExpected = maxOf(0L, loc.uncompressedSize)
            var completedEntry = false

            fun emitDirectProgress(force: Boolean) {
                val now = System.currentTimeMillis()
                if (!force && now - lastUiMs < 75L) return
                lastUiMs = now
                val totalNow = cumulativeBytesDone + writtenEntryBytes
                val elapsedSec = maxOf(0.1, (now - startMs) / 1000.0)
                val speedMb = (totalNow / (1024.0 * 1024.0)) / elapsedSec
                val rawPct = if (filesDoneCount >= totalSelectedCount) 100 else ((totalNow * 100L) / totalExpectedBytes).toInt().coerceIn(0, 99)
                highestPct = maxOf(highestPct, rawPct)
                val workerPct = if (entryExpected > 0L) ((writtenEntryBytes * 100L) / entryExpected).toInt().coerceIn(0, 99) else 50
                onProgress(
                    ZipExtractionProgress(
                        isExtracting = true,
                        currentFile = targetName,
                        filesExtracted = filesDoneCount,
                        totalFiles = totalSelectedCount,
                        totalBytesExtracted = totalNow,
                        totalPayloadBytes = totalExpectedBytes,
                        speedMbPerSec = speedMb,
                        percent = highestPct,
                        statusMessage = "Extracting $targetName...",
                        activeWorkers = if (force && filesDoneCount >= totalSelectedCount) emptyList() else listOf(
                            ActiveExtractionWorker(
                                partitionName = targetName.substringBeforeLast('.'),
                                fileSizeBytes = entryExpected,
                                bytesWritten = writtenEntryBytes,
                                percent = workerPct
                            )
                        )
                    )
                )
            }

            onLog("Extracting $targetName...")
            emitDirectProgress(force = true)

            try {
                val entryInput: InputStream = when (loc.compressionMethod) {
                    0 -> BoundedChannelInputStream(channel, loc.dataOffset, loc.uncompressedSize)
                    8 -> {
                        val inf = Inflater(true)
                        object : InflaterInputStream(
                            BufferedInputStream(
                                BoundedChannelInputStream(channel, loc.dataOffset, loc.compressedSize),
                                256 * 1024
                            ),
                            inf,
                            256 * 1024
                        ) {
                            override fun close() {
                                try { super.close() } finally { inf.end() }
                            }
                        }
                    }
                    else -> throw IllegalStateException("Unsupported ZIP compression method ${loc.compressionMethod}")
                }
                val crc = java.util.zip.CRC32()
                entryInput.use { inStream ->
                    FileOutputStream(partFile).use { fos ->
                        var r: Int
                        while (inStream.read(buf).also { r = it } > 0) {
                            if (isCancelled()) throw CancellationException("Extraction cancelled")
                            fos.write(buf, 0, r)
                            crc.update(buf, 0, r)
                            writtenEntryBytes += r
                            emitDirectProgress(force = false)
                        }
                        fos.fd.sync()
                    }
                }
                check(writtenEntryBytes == loc.uncompressedSize) {
                    "$targetName is damaged: read $writtenEntryBytes of ${loc.uncompressedSize} bytes"
                }
                check(crc.value == loc.crc32) { "$targetName failed its CRC-32 check; the archive is damaged" }
                if (outFile.exists()) outFile.delete()
                check(partFile.renameTo(outFile)) { "Cannot save $targetName" }
                completedEntry = true
                cumulativeBytesDone += writtenEntryBytes
                filesDoneCount++
                outFiles.add(outFile)
                emitDirectProgress(force = true)
            } finally {
                if (!completedEntry) {
                    try { partFile.delete() } catch (_: Exception) {}
                }
            }
        }
        // A cancel leaves finished images alone: they are verified, and may have replaced earlier good files (G-28).
        return outFiles
    }

    /** Hidden `.name.part` files are copies a killed run never finished (audit C2/C7). */
    internal fun sweepStalePartFiles(dir: File) {
        dir.listFiles { f -> f.isFile && f.name.startsWith(".") && f.name.endsWith(".part") }
            ?.forEach { try { it.delete() } catch (_: Exception) {} }
        PayloadDumper.sweepStaleStaging(dir)
    }

    /**
     * Extracts only user-selected partition images from a ROM ZIP and saves them straight into
     * user-accessible storage (public Downloads/MiToolPlus/<Archive>/ or a user-picked SAF folder).
     */
    suspend fun extractSelectedPartitionsFromZip(
        context: Context,
        zipUri: Uri,
        archiveDisplayName: String,
        selectedEntries: List<ZipPartitionEntry>,
        outputTreeUri: Uri? = null,
        saveToStorage: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onLog: (String) -> Unit = {},
        onProgress: (ZipExtractionProgress) -> Unit
    ): SelectiveExtractionResult = withContext(Dispatchers.IO) {
        if (selectedEntries.isEmpty()) {
            return@withContext SelectiveExtractionResult(
                success = false,
                errorMessage = "Select 1 or more partitions to extract"
            )
        }

        val archiveFolderName = sanitizeArchiveFolderName(archiveDisplayName)
        val sessionId = UUID.randomUUID().toString().take(8)
        // Only one selective extraction runs at a time, so anything left in here belongs to a killed earlier run (audit C7).
        // On the app's external files volume (much larger than the internal cache) (audit C8).
        val selectiveRoot = File(appWorkRoot(context), "uni_selective_tmp")
        try { selectiveRoot.deleteRecursively() } catch (_: Exception) {}
        try { File(context.cacheDir, "uni_selective_tmp").deleteRecursively() } catch (_: Exception) {}
        val tempWorkDir = File(selectiveRoot, sessionId)

        // Declared outside the try so a cancel or failure can still say which images were already saved (audit C15).
        val savedList = mutableListOf<SavedExtractedFile>()
        try {
            var directDestDir: File? = null
            var targetSafDoc: DocumentFile? = null
            val destDisplayPath: String

            if (!saveToStorage) {
                // "Use only": images stay in app-private storage for flashing and never appear in Downloads.
                val tempDir = temporaryImagesDir(context)
                tempDir.deleteRecursively()
                if (!tempDir.mkdirs() && !tempDir.isDirectory) {
                    return@withContext SelectiveExtractionResult(
                        success = false,
                        errorMessage = "Cannot create temporary storage for the images"
                    )
                }
                directDestDir = tempDir
                destDisplayPath = TEMPORARY_DESTINATION_LABEL
            } else if (outputTreeUri != null) {
                val doc = DocumentFile.fromTreeUri(context, outputTreeUri)
                if (doc == null || !doc.isDirectory || !doc.canWrite()) {
                    return@withContext SelectiveExtractionResult(
                        success = false,
                        errorMessage = "Selected output folder is not writable"
                    )
                }
                targetSafDoc = doc
                destDisplayPath = doc.name?.takeIf { it.isNotBlank() } ?: "Selected Folder"
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val leafFolder = File(downloadsDir, "MiToolPlus/$archiveFolderName")
                if (canWriteDirectlyInDir(leafFolder)) {
                    directDestDir = leafFolder
                    destDisplayPath = "Downloads/MiToolPlus/$archiveFolderName"
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    destDisplayPath = "Downloads/MiToolPlus/$archiveFolderName"
                } else {
                    return@withContext SelectiveExtractionResult(
                        success = false,
                        errorMessage = "Allow storage permission or choose an output folder"
                    )
                }
            }

            val extractionDir = directDestDir ?: tempWorkDir.apply { mkdirs() }
            val needsMediaStoreOrSafTransfer = directDestDir == null

            // Fail before unpacking, not half way (audit C8). Going to Downloads, the images are staged in app storage
            // and moved one at a time, so the largest one exists twice for a moment.
            val wanted = selectedEntries.sumOf { it.sizeBytes.coerceAtLeast(0L) } +
                if (needsMediaStoreOrSafTransfer && targetSafDoc == null) selectedEntries.maxOf { it.sizeBytes.coerceAtLeast(0L) } else 0L
            val free = StorageVolumeHelper.availableBytes(extractionDir)
            check(free <= 0L || wanted <= free) {
                "Not enough free space: ${wanted / (1024 * 1024)} MB needed, ${free / (1024 * 1024)} MB free"
            }

            fun reportProgressScaled(raw: ZipExtractionProgress) {
                if (!needsMediaStoreOrSafTransfer) {
                    onProgress(raw)
                } else {
                    val scaledPct = ((raw.percent * 88) / 100).coerceIn(0, 88)
                    onProgress(raw.copy(percent = scaledPct))
                }
            }

            onProgress(
                ZipExtractionProgress(
                    isExtracting = true,
                    totalFiles = selectedEntries.size,
                    statusMessage = "Preparing selective extraction...",
                    percent = 2
                )
            )

            // 0. Try direct local File path first (< 5ms)
            var extractedLocalFiles: List<File>? = null
            var handledViaChannel = false
            val directFile = try {
                when {
                    zipUri.scheme.equals("file", ignoreCase = true) -> zipUri.path?.let { File(it) }
                    zipUri.scheme == null && !zipUri.path.isNullOrBlank() -> File(zipUri.path!!)
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
            if (directFile != null && directFile.exists() && directFile.isFile) {
                try {
                    RandomAccessFile(directFile, "r").use { raf ->
                        handledViaChannel = true
                        extractedLocalFiles = extractSelectedFromSeekableChannel(
                            channel = raf.channel,
                            selectedEntries = selectedEntries,
                            outputDir = extractionDir,
                            tempRootDir = File(selectiveRoot, "spool_$sessionId"),
                            isCancelled = isCancelled,
                            onLog = onLog,
                            lowRamDevice = lowRamDevice(context),
                            onProgress = ::reportProgressScaled
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: IllegalStateException) {
                    throw e   // a failed check (hash, CRC, missing entry) will fail again: report it now (audit C10)
                } catch (e: IllegalArgumentException) {
                    throw e
                } catch (_: Exception) {
                    handledViaChannel = false   // not seekable / I/O trouble: try the next access path
                }
            }

            // 1. Try seekable FileChannel path via SAF
            if (!handledViaChannel) {
                try {
                    context.contentResolver.openFileDescriptor(zipUri, "r")?.use { pfd ->
                        FileInputStream(pfd.fileDescriptor).use { fis ->
                            val ch = fis.channel
                            if (ch.size() >= 22L) {
                                handledViaChannel = true
                                extractedLocalFiles = extractSelectedFromSeekableChannel(
                                    channel = ch,
                                    selectedEntries = selectedEntries,
                                    outputDir = extractionDir,
                                    tempRootDir = File(selectiveRoot, "spool_$sessionId"),
                                    isCancelled = isCancelled,
                                    onLog = onLog,
                                    lowRamDevice = lowRamDevice(context),
                            onProgress = ::reportProgressScaled
                                )
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: IllegalStateException) {
                    throw e   // a failed check (hash, CRC, missing entry) will fail again: report it now (audit C10)
                } catch (e: IllegalArgumentException) {
                    throw e
                } catch (_: Exception) {
                    handledViaChannel = false   // not seekable / I/O trouble: try the next access path
                }
            }

            // 2. Streaming fallback for non-seekable SAF sources
            if (!handledViaChannel || extractedLocalFiles == null) {
                val payloadSelections = selectedEntries
                    .filter { it.origin == ZipPartitionOrigin.PAYLOAD_BIN }
                    .map { it.name }
                    .toSet()
                val directSelections = selectedEntries
                    .filter { it.origin == ZipPartitionOrigin.DIRECT_ZIP_ENTRY }
                val wantedDirectNames = directSelections.map { it.outputFileName.lowercase(Locale.US) }.toSet()
                val localResults = mutableListOf<File>()

                val rawStream = context.contentResolver.openInputStream(zipUri)
                    ?: return@withContext SelectiveExtractionResult(
                        success = false,
                        errorMessage = "Could not open ROM ZIP stream"
                    )

                rawStream.use { input ->
                    val bufferedInput = if (input is BufferedInputStream) input else BufferedInputStream(input, 2 * 1024 * 1024)
                    if (isPayloadStream(bufferedInput)) {
                        val dumped = PayloadDumper.extractPayloadFromStream(
                            stream = bufferedInput,
                            outputDir = extractionDir,
                            targetPartitions = payloadSelections,
                            isCancelled = isCancelled,
                            onSnapshot = { snap ->
                                reportProgressScaled(
                                    ZipExtractionProgress(
                                        isExtracting = true,
                                        currentFile = snap.activeWorkers.firstOrNull()?.partitionName?.let { "$it.img" } ?: "",
                                        filesExtracted = snap.completedFiles,
                                        totalFiles = selectedEntries.size,
                                        totalBytesExtracted = snap.bytesExtracted,
                                        totalPayloadBytes = snap.totalBytes,
                                        speedMbPerSec = snap.speedMbPerSec,
                                        percent = snap.overallPercent,
                                        statusMessage = "Extracting from payload.bin...",
                                        activeWorkers = snap.activeWorkers
                                    )
                                )
                            }
                        )
                        localResults.addAll(dumped)
                    } else {
                        ZipInputStream(bufferedInput).use { zipIn ->
                        var entry = zipIn.nextEntry
                        val buf = ByteArray(2 * 1024 * 1024)
                        while (entry != null) {
                            if (isCancelled()) throw CancellationException("Extraction cancelled")
                            val cleanName = File(entry.name).name
                            if (!entry.isDirectory) {
                                if (payloadSelections.isNotEmpty() && cleanName.equals("payload.bin", ignoreCase = true)) {
                                    val dumped = try {
                                        PayloadDumper.extractPayloadFromStream(
                                            stream = zipIn,
                                            outputDir = extractionDir,
                                            targetPartitions = payloadSelections,
                                            isCancelled = isCancelled,
                                            onSnapshot = { snap ->
                                                reportProgressScaled(
                                                    ZipExtractionProgress(
                                                        isExtracting = true,
                                                        currentFile = snap.activeWorkers.firstOrNull()?.partitionName?.let { "$it.img" } ?: "",
                                                        filesExtracted = snap.completedFiles,
                                                        totalFiles = selectedEntries.size,
                                                        totalBytesExtracted = snap.bytesExtracted,
                                                        totalPayloadBytes = snap.totalBytes,
                                                        speedMbPerSec = snap.speedMbPerSec,
                                                        percent = snap.overallPercent,
                                                        statusMessage = "Extracting from payload.bin...",
                                                        activeWorkers = snap.activeWorkers
                                                    )
                                                )
                                            }
                                        )
                                    } catch (_: PayloadDumper.NonSequentialPayloadException) {
                                        throw IllegalStateException("Please pick a local ZIP file for non-sequential payload fallback")
                                    }
                                    localResults.addAll(dumped)
                                    if (directSelections.isEmpty()) break
                                } else if (cleanName.lowercase(Locale.US) in wantedDirectNames) {
                                    val outFile = File(extractionDir, cleanName)
                                    // Renamed only once complete (the stream checks the CRC), so a failure keeps an earlier file.
                                    val partFile = File(extractionDir, ".$cleanName.part")
                                    try {
                                        FileOutputStream(partFile).use { fos ->
                                            var r: Int
                                            while (zipIn.read(buf).also { r = it } > 0) {
                                                if (isCancelled()) throw CancellationException("Extraction cancelled")
                                                fos.write(buf, 0, r)
                                            }
                                        }
                                        if (outFile.exists()) outFile.delete()
                                        check(partFile.renameTo(outFile)) { "Cannot save $cleanName" }
                                        localResults.add(outFile)
                                    } finally {
                                        partFile.delete()
                                    }
                                    if (localResults.size >= selectedEntries.size) break
                                }
                            }
                            zipIn.closeEntry()
                            entry = zipIn.nextEntry
                        }
                    }
                }
            }
            extractedLocalFiles = localResults
            }

            val finishedLocalFiles = extractedLocalFiles.orEmpty()
            if (finishedLocalFiles.isNotEmpty() && finishedLocalFiles.size < selectedEntries.size) {
                val produced = finishedLocalFiles.map { it.name.lowercase(Locale.US) }.toSet()
                val missing = selectedEntries.map { it.outputFileName }.filter { it.lowercase(Locale.US) !in produced }
                throw IllegalStateException("Only ${finishedLocalFiles.size} of ${selectedEntries.size} selected images were found. Missing: ${missing.joinToString()}")
            }
            if (finishedLocalFiles.isEmpty()) {
                return@withContext SelectiveExtractionResult(
                    success = false,
                    errorMessage = "No matching partitions were found to extract"
                )
            }

            if (directDestDir != null) {
                val pathsToScan = finishedLocalFiles.map { it.absolutePath }.toTypedArray()
                if (saveToStorage) try {
                    MediaScannerConnection.scanFile(
                        context,
                        pathsToScan,
                        Array(pathsToScan.size) { "application/octet-stream" },
                        null
                    )
                } catch (_: Exception) {}

                for (f in finishedLocalFiles) {
                    val partStem = f.nameWithoutExtension
                    savedList.add(
                        SavedExtractedFile(
                            partitionName = partStem,
                            fileName = f.name,
                            sizeBytes = f.length(),
                            uri = f.toUri(),
                            displayPath = "$destDisplayPath/${f.name}"
                        )
                    )
                    onLog(if (saveToStorage) "✓ Saved ${f.name} -> $destDisplayPath/${f.name}" else "✓ Extracted ${f.name} (temporary, not saved to Downloads)")
                }
            } else if (targetSafDoc != null) {
                val totalToCopy = finishedLocalFiles.size
                val totalCopyBytes = finishedLocalFiles.sumOf { maxOf(0L, it.length()) }.coerceAtLeast(1L)
                var copiedBytesSoFar = 0L
                val buf = ByteArray(256 * 1024)

                finishedLocalFiles.forEachIndexed { idx, localFile ->
                    if (isCancelled()) throw CancellationException("Extraction cancelled")
                    val fName = localFile.name
                    val fSize = localFile.length()
                    onProgress(
                        ZipExtractionProgress(
                            isExtracting = true,
                            currentFile = fName,
                            filesExtracted = idx,
                            totalFiles = totalToCopy,
                            percent = (88 + ((copiedBytesSoFar * 12) / totalCopyBytes).toInt()).coerceIn(88, 99),
                            statusMessage = "Saving $fName to folder..."
                        )
                    )
                    // Copy under "<name>.part" and rename afterwards, so an interrupted copy never carries the real name and
                    // the earlier file survives until the new one is complete (audit C2/C13).
                    targetSafDoc.findFile("$fName.part")?.let { stale -> try { stale.delete() } catch (_: Exception) {} }
                    val docFile = targetSafDoc.createFile("application/octet-stream", "$fName.part")
                        ?: throw IllegalStateException("Cannot create $fName in chosen folder")
                    var outUri = docFile.uri
                    var copyOk = false
                    try {
                        val outStream = context.contentResolver.openOutputStream(outUri)
                            ?: throw IllegalStateException("Cannot write $fName to chosen folder")
                        outStream.use { os ->
                            FileInputStream(localFile).use { fis ->
                                var r: Int
                                while (fis.read(buf).also { r = it } > 0) {
                                    if (isCancelled()) throw CancellationException("Extraction cancelled")
                                    os.write(buf, 0, r)
                                    copiedBytesSoFar += r
                                }
                                os.flush()
                            }
                        }
                        targetSafDoc.findFile(fName)?.let { existing ->
                            try { existing.delete() } catch (_: Exception) {}
                        }
                        check(docFile.renameTo(fName)) { "This folder cannot rename files; $fName was not saved. Choose another folder." }
                        outUri = docFile.uri
                        copyOk = true
                    } finally {
                        if (!copyOk) {
                            try { docFile.delete() } catch (_: Exception) {}
                        }
                        try { localFile.delete() } catch (_: Exception) {}
                    }
                    savedList.add(
                        SavedExtractedFile(
                            partitionName = localFile.nameWithoutExtension,
                            fileName = fName,
                            sizeBytes = fSize,
                            uri = outUri,
                            displayPath = "$destDisplayPath/$fName"
                        )
                    )
                    onLog("✓ Saved $fName -> $destDisplayPath/$fName")
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/MiToolPlus/$archiveFolderName"
                val relPathSlash = "$relPath/"
                val totalToCopy = finishedLocalFiles.size
                val totalCopyBytes = finishedLocalFiles.sumOf { maxOf(0L, it.length()) }.coerceAtLeast(1L)
                var copiedBytesSoFar = 0L
                val buf = ByteArray(256 * 1024)

                finishedLocalFiles.forEachIndexed { idx, localFile ->
                    if (isCancelled()) throw CancellationException("Extraction cancelled")
                    val fName = localFile.name
                    val fSize = localFile.length()
                    onProgress(
                        ZipExtractionProgress(
                            isExtracting = true,
                            currentFile = fName,
                            filesExtracted = idx,
                            totalFiles = totalToCopy,
                            percent = (88 + ((copiedBytesSoFar * 12) / totalCopyBytes).toInt()).coerceIn(88, 99),
                            statusMessage = "Saving $fName to Downloads..."
                        )
                    )

                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relPathSlash)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Could not create $fName in Downloads")
                    var insertedOk = false
                    try {
                        val os = resolver.openOutputStream(itemUri)
                            ?: throw IllegalStateException("Could not open Downloads output for $fName")
                        os.use { outStream ->
                            FileInputStream(localFile).use { fis ->
                                var r: Int
                                while (fis.read(buf).also { r = it } > 0) {
                                    if (isCancelled()) throw CancellationException("Extraction cancelled")
                                    outStream.write(buf, 0, r)
                                    copiedBytesSoFar += r
                                }
                                outStream.flush()
                            }
                        }
                        val publishValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                        }
                        resolver.update(itemUri, publishValues, null, null)
                        insertedOk = true
                    } finally {
                        if (!insertedOk) {
                            try { resolver.delete(itemUri, null, null) } catch (_: Exception) {}
                        }
                        try { localFile.delete() } catch (_: Exception) {}
                    }
                    // Only now that the new copy is complete and published does the older one go (audit C13).
                    val savedName = replaceOlderDownload(resolver, itemUri, fName, relPathSlash, relPath)
                    savedList.add(
                        SavedExtractedFile(
                            partitionName = localFile.nameWithoutExtension,
                            fileName = savedName,
                            sizeBytes = fSize,
                            uri = itemUri,
                            displayPath = "$destDisplayPath/$savedName"
                        )
                    )
                    onLog("✓ Saved $savedName -> $destDisplayPath/$savedName")
                }
            }

            onProgress(
                ZipExtractionProgress(
                    isExtracting = false,
                    filesExtracted = savedList.size,
                    totalFiles = savedList.size,
                    percent = 100,
                    statusMessage = if (saveToStorage) "Saved ${savedList.size} images to $destDisplayPath"
                        else "Extracted ${savedList.size} images (temporary)"
                )
            )

            SelectiveExtractionResult(
                success = true,
                savedFiles = savedList,
                destinationDisplayPath = destDisplayPath
            )
        } catch (_: CancellationException) {
            if (!saveToStorage) deleteTemporaryImages(context)
            onProgress(ZipExtractionProgress(isExtracting = false, statusMessage = "Extraction cancelled"))
            SelectiveExtractionResult(
                success = false,
                cancelled = true,
                savedFiles = if (saveToStorage) savedList.toList() else emptyList(),
                errorMessage = "Extraction cancelled"
            )
        } catch (e: Exception) {
            if (!saveToStorage) deleteTemporaryImages(context)
            onProgress(
                ZipExtractionProgress(
                    isExtracting = false,
                    statusMessage = "Extraction failed: ${e.message}"
                )
            )
            SelectiveExtractionResult(
                success = false,
                savedFiles = if (saveToStorage) savedList.toList() else emptyList(),
                errorMessage = e.message ?: "Selective extraction failed"
            )
        } finally {
            try { tempWorkDir.deleteRecursively() } catch (_: Exception) {}
        }
    }

    const val TEMPORARY_DESTINATION_LABEL = "App temporary storage"

    internal val UNSLOTTED_STEMS = setOf(
        "userdata", "metadata", "cache", "misc", "frp", "persist", "devinfo", "efs", "modemst1", "modemst2", "fsg", "fsc",
        "cust", "logfs", "splash", "super", "super_empty"
    )

    private val USER_DATA_STEMS = setOf("userdata", "metadata", "cache")

    /**
     * Why a generated plan leaves an image out, or null when it is flashed. A file the user attached is never left out.
     */
    internal fun generationSkipReason(stem: String, isOverride: Boolean, wipeData: Boolean): String? = when {
        isOverride -> null
        !wipeData && stem in USER_DATA_STEMS -> "flashing it erases user data and Keep Data is on"
        stem.startsWith("gpt_") -> "partition table files are only flashed by a ROM script"
        else -> null
    }

    /**
     * Removes this app's older entries called [name] and gives [newItem] that exact name. Returns the name the file
     * really has: a file another app owns cannot be replaced, so the new one then keeps its "(1)" name.
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun replaceOlderDownload(
        resolver: android.content.ContentResolver, newItem: Uri, name: String, relPathSlash: String, relPath: String
    ): String {
        try {
            resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)",
                arrayOf(name, relPathSlash, relPath),
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                while (idCol >= 0 && cursor.moveToNext()) {
                    val old = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(idCol))
                    if (ContentUris.parseId(old) == ContentUris.parseId(newItem)) continue
                    try { resolver.delete(old, null, null) } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
        try {
            resolver.update(newItem, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null)
        } catch (_: Exception) {}
        return try {
            resolver.query(newItem, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: name
        } catch (_: Exception) {
            name
        }
    }

    private fun appWorkRoot(context: Context): File = context.getExternalFilesDir(null) ?: context.cacheDir

    /** Folder the full-ROM extraction unpacks into (Android/data/<app>/files/uni_extracted_rom). */
    fun extractedRomDir(context: Context): File = File(appWorkRoot(context), "uni_extracted_rom")

    /** Images extracted with "save to storage" switched off: used for flashing only. */
    fun temporaryImagesDir(context: Context): File = File(appWorkRoot(context), "uni_temp_images")

    /** Bytes currently held by the extracted ROM and temporary images (blocking: call off the main thread). */
    fun extractedStorageBytes(context: Context): Long =
        listOf(extractedRomDir(context), temporaryImagesDir(context)).sumOf { dir ->
            if (dir.isDirectory) dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
        }

    fun deleteTemporaryImages(context: Context) {
        try { temporaryImagesDir(context).deleteRecursively() } catch (_: Exception) {}
    }

    /**
     * Cleans up the temporary extracted ROM folder to free storage after successful flash.
     */
    fun cleanupExtractedDirectory(context: Context) {
        try {
            val targetDir = extractedRomDir(context)
            if (targetDir.exists()) {
                targetDir.deleteRecursively()
            }
        } catch (_: Exception) {}
    }

    /**
     * Generates a clean, robust flashing sequence from extracted ROM images.
     * Follows the exact universal A/B and CMF Phone 1 (Tetris) flashing methodology from flash.sh.
     * Supports targeting Slot A, Slot B, or A + B both slots.
     */
    fun generateSequenceFromImages(
        images: List<PartitionImageSource>,
        targetSlot: String = "a",
        wipeSuper: Boolean = false,
        wipeData: Boolean = false,
        rebootAfterFlash: Boolean = false,
        rebootTarget: String = "system",
        /** The user picked the slot. Otherwise it is only switched when super is written (G-05). */
        switchSlot: Boolean = true
    ): List<FlashTask> {
        val tasks = mutableListOf<FlashTask>()
        var id = 1

        val slotsToFlash = when (targetSlot.lowercase()) {
            "b" -> listOf("b")
            "both" -> listOf("a", "b")
            else -> listOf("a")
        }
        val activeSlot = if (targetSlot.lowercase() == "b") "b" else "a"

        val coreOrder = listOf(
            "boot", "dtbo", "init_boot", "vendor_boot", "apusys", "ccu", "connsys_bt",
            "connsys_gnss", "connsys_wifi", "dpm", "gpueb", "gz", "lk", "logo", "mcf_ota",
            "mcupm", "modem", "pi_img", "scp", "spmfw", "sspm", "tee", "vcp", "preloader"
        )
        val vbmetaOrder = listOf("vbmeta", "vbmeta_system", "vbmeta_vendor")
        val logicalOrder = listOf(
            "odm_dlkm", "odm", "vendor_dlkm", "product", "vendor",
            "system_dlkm", "system_ext", "system"
        ) + images.map { it.stem }.filter { it != "super" && FlashScriptParser.isKnownLogicalName(it) }.distinct()
        val orderedLogicalStems = logicalOrder.distinct()

        // The active slot is switched ONCE, after every image has been written (step 5). Switching first would leave the
        // phone pointing at a half-written slot if any later step failed, while the working slot sits unused (audit B4).

        // Helper to determine an image's explicit slot suffix, if any (_a or _b).
        fun explicitSlotOf(img: PartitionImageSource): String? =
            if (img.stemOverride != null) partitionSlot(img.stemOverride)
            else partitionSlot(img.name.substringBeforeLast('.'))

        // Helper to find image file by stem name, permitting only same-slot or unslotted shared images.
        fun findImage(stem: String, preferredSlot: String? = null): PartitionImageSource? {
            val lowStem = stem.lowercase()
            if (preferredSlot != null) {
                val slotMatch = images.firstOrNull { f ->
                    val noExt = f.name.lowercase().substringBeforeLast('.')
                    (f.stem == lowStem && explicitSlotOf(f) == preferredSlot) ||
                        (lowStem == "preloader" && noExt == "preloader_$preferredSlot")
                }
                if (slotMatch != null) return slotMatch
            }
            return images.firstOrNull { f ->
                explicitSlotOf(f) == null && (
                    f.stem == lowStem ||
                        (lowStem == "preloader" && (f.stem == "preloader_raw" || f.stem.startsWith("preloader")))
                    )
            }
        }

        // Fail planning when an explicit slot image (e.g. boot_b.img) has no compatible slot/shared image for the target slot.
        val mismatchedSlots = findSlotMismatchedImages(images, targetSlot, logicalOrder)
        require(mismatchedSlots.isEmpty()) { mismatchedSlots.joinToString("; ") }

        // 2. Core Firmware Partitions
        val handledStems = mutableSetOf<String>()
        for (stem in coreOrder) {
            if (stem == "preloader") {
                val img = findImage(stem, "a") ?: continue
                handledStems.add(stem)
                handledStems.add(img.stem)
                tasks.add(
                    FlashTask(
                        id = id++,
                        type = TaskType.FLASH,
                        rawCommandLine = "fastboot flash preloader_a ${img.name}",
                        partition = "preloader_a",
                        fileName = img.name,
                        fileUri = img.uri,
                        fileSize = img.size,
                        phase = FlashingPhase.FIRMWARE_BOOTLOADER
                    )
                )
            } else {
                for (slot in slotsToFlash) {
                    val img = findImage(stem, slot) ?: continue
                    handledStems.add(stem)
                    handledStems.add(img.stem)
                    val partTarget = "${stem}_$slot"
                    tasks.add(
                        FlashTask(
                            id = id++,
                            type = TaskType.FLASH,
                            rawCommandLine = "fastboot flash $partTarget ${img.name}",
                            partition = partTarget,
                            fileName = img.name,
                            fileUri = img.uri,
                            fileSize = img.size,
                            phase = FlashingPhase.FIRMWARE_BOOTLOADER
                        )
                    )
                }
            }
        }

        // 3. VBMeta Partitions
        for (stem in vbmetaOrder) {
            for (slot in slotsToFlash) {
                val img = findImage(stem, slot) ?: continue
                handledStems.add(stem)
                handledStems.add(img.stem)
                val partTarget = "${stem}_$slot"
                tasks.add(
                    FlashTask(
                        id = id++,
                        type = TaskType.FLASH,
                        rawCommandLine = "fastboot flash $partTarget ${img.name}",
                        partition = partTarget,
                        fileName = img.name,
                        fileUri = img.uri,
                        fileSize = img.size,
                        phase = FlashingPhase.FIRMWARE_BOOTLOADER
                    )
                )
            }
        }

        // Any remaining loose firmware images not covered in coreOrder, vbmetaOrder, or logicalOrder
        val looseStems = images
            .filter { generationSkipReason(it.stem, it.stemOverride != null, wipeData) == null }
            .map { it.stem }.distinct()
        for (base in looseStems) {
            if (base.isNotBlank() &&
                base !in logicalOrder &&
                base != "super" &&
                base != "super_empty" &&
                base !in handledStems) {
                // Partitions that exist once per phone keep their plain name; `userdata_a` / `persist_a` do not exist (audit B5).
                val perSlot: List<String?> = if (base in UNSLOTTED_STEMS) listOf(null) else slotsToFlash
                for (slot in perSlot) {
                    val img = findImage(base, slot) ?: continue
                    handledStems.add(base)
                    val partTarget = if (slot == null) base else "${base}_$slot"
                    tasks.add(
                        FlashTask(
                            id = id++,
                            type = TaskType.FLASH,
                            rawCommandLine = "fastboot flash $partTarget ${img.name}",
                            partition = partTarget,
                            fileName = img.name,
                            fileUri = img.uri,
                            fileSize = img.size,
                            phase = FlashingPhase.FIRMWARE_BOOTLOADER
                        )
                    )
                }
            }
        }

        // 4. Fastbootd reboot transition
        val superImg = images.firstOrNull { it.name.equals("super.img", ignoreCase = true) || it.stem == "super" }
        val superEmpty = images.firstOrNull { it.name.equals("super_empty.img", ignoreCase = true) || it.stem == "super_empty" }
        val hasLogical = images.any { f -> f.stem in logicalOrder }

        // super_empty without any logical image would wipe super and leave it empty (G-26).
        if (hasLogical || superImg != null) {
            tasks.add(
                FlashTask(
                    id = id++,
                    type = TaskType.REBOOT_FASTBOOT,
                    rawCommandLine = "fastboot reboot fastboot",
                    phase = FlashingPhase.FASTBOOTD_TRANSITION
                )
            )

            // Only wipe-super when a device-matched super_empty image exists in the ROM or user overrides.
            if (superImg == null && superEmpty != null && (wipeSuper || superEmpty.uri != null || superEmpty.size > 0L)) {
                tasks.add(
                    FlashTask(
                        id = id++,
                        type = TaskType.FLASH,
                        rawCommandLine = "fastboot wipe-super ${superEmpty.name}",
                        partition = "super",
                        fileName = superEmpty.name,
                        fileUri = superEmpty.uri,
                        fileSize = superEmpty.size,
                        phase = FlashingPhase.LOGICAL_DYNAMIC
                    )
                )
            }

            // If super.img is present, flash super directly (e.g. for Port ROMs bundling monolithic super.img)
            if (superImg != null) {
                tasks.add(
                    FlashTask(
                        id = id++,
                        type = TaskType.FLASH,
                        rawCommandLine = "fastboot flash super ${superImg.name}",
                        partition = "super",
                        fileName = superImg.name,
                        fileUri = superImg.uri,
                        fileSize = superImg.size,
                        phase = FlashingPhase.LOGICAL_DYNAMIC
                    )
                )
            } else if (hasLogical) {
                // Per AOSP/source.android.com fastbootd docs, logical partitions inside super target
                // ONLY the active slot (never duplicate _a + _b in fastbootd even when A+B is chosen for bootloader).
                for (stem in orderedLogicalStems) {
                    val img = findImage(stem, activeSlot) ?: continue
                    val partTarget = "${stem}_$activeSlot"
                    tasks.add(
                        FlashTask(
                            id = id++,
                            type = TaskType.FLASH,
                            rawCommandLine = "fastboot flash $partTarget ${img.name}",
                            partition = partTarget,
                            fileName = img.name,
                            fileUri = img.uri,
                            fileSize = img.size,
                            phase = FlashingPhase.LOGICAL_DYNAMIC
                        )
                    )
                }
            }
        }

        // 5. Finalize: Set active slot, optional data wipe, and optional post-flash reboot
        val writesSuper = tasks.any {
            it.type == TaskType.FLASH && (it.partition == "super" || FlashScriptParser.isKnownLogicalName(it.partition))
        }
        if (switchSlot || writesSuper) tasks.add(
            FlashTask(
                id = id++,
                type = TaskType.SET_ACTIVE,
                rawCommandLine = "fastboot --set-active=$activeSlot",
                slot = activeSlot,
                phase = FlashingPhase.FINALIZATION
            )
        )
        if (wipeData) {
            tasks.add(
                FlashTask(
                    id = id++,
                    type = TaskType.WIPE,
                    rawCommandLine = "fastboot -w",
                    phase = FlashingPhase.FINALIZATION
                )
            )
        }
        if (rebootAfterFlash) {
            tasks.add(buildPostFlashRebootTask(id, rebootTarget))
        }

        return tasks
    }

    private fun findSlotMismatchedImages(
        images: List<PartitionImageSource>,
        targetSlot: String,
        logicalOrder: List<String>
    ): List<String> {
        val activeSlot = if (targetSlot.equals("b", ignoreCase = true)) "b" else "a"
        val bootloaderSlots = if (targetSlot.equals("both", ignoreCase = true)) setOf("a", "b") else setOf(activeSlot)
        fun explicitSlot(img: PartitionImageSource): String? =
            if (img.stemOverride != null) partitionSlot(img.stemOverride)
            else partitionSlot(img.name.substringBeforeLast('.'))

        val errors = mutableListOf<String>()
        for (img in images) {
            val stem = img.stem
            if (stem.isBlank() || stem == "super" || stem == "super_empty") continue
            val imgSlot = explicitSlot(img) ?: continue
            val allowedSlots = if (stem in logicalOrder) setOf(activeSlot) else bootloaderSlots
            if (imgSlot !in allowedSlots) {
                val hasCompatible = images.any { other ->
                    other.stem == stem && explicitSlot(other).let { s -> s == null || s in allowedSlots }
                }
                if (!hasCompatible) {
                    val expectedLabel = allowedSlots.joinToString("/") { it.uppercase() }
                    errors.add("${img.name} targets slot ${imgSlot.uppercase()}, incompatible with target slot $expectedLabel")
                }
            }
        }
        return errors.distinct()
    }

    @JvmName("generateSequenceFromFiles")
    fun generateSequenceFromImages(
        files: List<File>,
        targetSlot: String = "a",
        wipeSuper: Boolean = false,
        wipeData: Boolean = false,
        rebootAfterFlash: Boolean = false,
        rebootTarget: String = "system",
        switchSlot: Boolean = true
    ): List<FlashTask> {
        return generateSequenceFromImages(
            images = files.map { PartitionImageSource(it.name, it.toUri(), it.length()) },
            targetSlot = targetSlot,
            wipeSuper = wipeSuper,
            wipeData = wipeData,
            rebootAfterFlash = rebootAfterFlash,
            rebootTarget = rebootTarget,
            switchSlot = switchSlot
        )
    }
}
