package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.FastbootAction
import com.maheshtechnicals.mitoolplus.data.model.FastbootFlashStep
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.universal.script.FlashScriptParser
import com.maheshtechnicals.mitoolplus.universal.script.TaskType
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

data class TgzInspectionResult(
    val scripts: Map<String, String>,
    val imageEntries: Map<String, Long>,
    val totalEntries: Int
)

/**
 * Streaming POSIX/USTAR/GNU/PAX TAR + GZIP reader & script parser for Xiaomi Fastboot ROMs.
 */
object TgzRomParser {

    private const val BLOCK_SIZE = 512

    fun inspectTgz(rawStream: InputStream): TgzInspectionResult {
        val scripts = linkedMapOf<String, String>()
        val imageEntries = linkedMapOf<String, Long>()
        var totalEntries = 0

        openTarStream(rawStream).use { tar ->
            iterateTarEntries(tar) { name, size, entryStream ->
                totalEntries++
                val normalized = name.trimStart('.', '/')
                val baseName = normalized.substringAfterLast('/')
                if ((baseName.endsWith(".sh", ignoreCase = true) || baseName.endsWith(".bat", ignoreCase = true)) &&
                    size in 1..256_000L
                ) {
                    scripts[baseName] = entryStream.readBytes().toString(Charsets.UTF_8)
                } else if (isFlashableImageName(normalized) && size > 0L) {
                    imageEntries[normalized] = size
                }
            }
        }
        return TgzInspectionResult(
            scripts = scripts,
            imageEntries = imageEntries,
            totalEntries = totalEntries
        )
    }

    fun isFlashableImageName(path: String): Boolean {
        val lower = path.lowercase()
        return lower.endsWith(".img") ||
            lower.endsWith(".bin") ||
            lower.endsWith(".elf") ||
            lower.endsWith(".mbn") ||
            lower.endsWith(".raw")
    }

    fun resolveFlashSteps(
        inspection: TgzInspectionResult,
        mode: FlashMode
    ): List<FastbootFlashStep> =
        resolveFlashActions(inspection.scripts, inspection.imageEntries, mode)
            .filterIsInstance<FastbootAction.Flash>()
            .map { FastbootFlashStep(partition = it.partition, imageFileName = it.imageFileName) }

    fun resolveFlashActions(
        scripts: Map<String, String>,
        imageEntries: Map<String, Long>,
        mode: FlashMode,
        isAbDevice: Boolean? = null
    ): List<FastbootAction> {
        val scriptText = selectBestScript(scripts, mode)
        if (scriptText != null) {
            val actions = parseScriptActions(scriptText, imageEntries, isAbDevice)
            if (actions.any { it is FastbootAction.Flash }) {
                // The mode is a promise: a "keep my data" plan whose final actions touch user data is refused,
                // whatever the script is called (audit F01).
                if (mode == FlashMode.SAVE_USER_DATA && actions.any { violatesPreserveMode(it) }) return emptyList()
                // The same promise for the lock state (audit B13): never relock unless the lock mode was chosen, and
                // never call a plan "and lock" when its script does not lock.
                val relocks = actions.any { it is FastbootAction.OemCommand && isRelockCommand(it.command) }
                if (mode == FlashMode.CLEAN_ALL && relocks) {
                    return listOf(FastbootAction.SkippedNotice("Blocked: this script locks the bootloader, but lock was not chosen"))
                }
                if (mode == FlashMode.CLEAN_ALL_AND_LOCK && !relocks) {
                    return listOf(FastbootAction.SkippedNotice("Blocked: lock was chosen, but this script has no lock command"))
                }
                return actions
            }
        }

        // An image-only package carries no wipe/lock intent, so it may only be used to keep data - never to
        // pretend it is a clean install or a relock.
        if (mode != FlashMode.SAVE_USER_DATA) return emptyList()
        return imageEntries.entries.mapNotNull { (entryName, size) ->
            val file = entryName.substringAfterLast('/')
            if (!file.endsWith(".img", ignoreCase = true)) return@mapNotNull null
            val partition = file.substringBeforeLast('.')
            if (partition.lowercase() in PROTECTED_USER_DATA) return@mapNotNull null
            FastbootAction.Flash(partition = partition, imageFileName = entryName, sizeBytes = size)
        }
    }

    private val PROTECTED_USER_DATA = setOf("userdata", "metadata", "data", "cache")

    /** True when an action would erase, overwrite or relock in a way "Save User Data" must never do. */
    fun violatesPreserveMode(a: FastbootAction): Boolean = when (a) {
        is FastbootAction.Erase -> a.partition.lowercase().removeSuffix("_a").removeSuffix("_b") in PROTECTED_USER_DATA
        is FastbootAction.Flash -> a.partition.lowercase().removeSuffix("_a").removeSuffix("_b") in PROTECTED_USER_DATA
        is FastbootAction.WipeSuper, is FastbootAction.DeleteLogical -> true
        is FastbootAction.OemCommand -> isRelockCommand(a.command)
        else -> false
    }

    /** `oem lock` / `flashing lock` / `flashing lock_critical`, never the unlock variants. */
    private fun isRelockCommand(command: String): Boolean =
        command.trim().lowercase().removePrefix("flashing ").trim().let { it == "lock" || it == "lock_critical" }

    fun selectBestScript(scripts: Map<String, String>, mode: FlashMode): String? {
        if (scripts.isEmpty()) return null
        val candidates = when (mode) {
            FlashMode.CLEAN_ALL -> listOf(
                "flash_all.sh",
                "linux_fastboot_first_install_with_data_format.sh",
                "flash_all.bat",
                "windows_fastboot_first_install_with_data_format.bat"
            )
            FlashMode.SAVE_USER_DATA -> listOf(
                "flash_all_except_storage.sh",
                "flash_all_except_data_storage.sh",
                "linux_fastboot_update_rom.sh",
                "flash_all_except_storage.bat",
                "flash_all_except_data_storage.bat",
                "windows_fastboot_update_rom.bat"
            )
            FlashMode.CLEAN_ALL_AND_LOCK -> listOf(
                "flash_all_lock.sh",
                "flash_all_lock.bat"
            )
        }
        for (name in candidates) {
            val hit = scripts.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            if (hit != null) return hit
        }
        // No mode-compatible script: refuse instead of guessing some other (possibly destructive) script.
        return null
    }

    /**
     * Parses official Xiaomi `flash_all*.sh` / `.bat`, Xiaomi.eu, and universal scripts by delegating
     * tokenization, loops, variables, and flags to [FlashScriptParser], while preserving Xiaomi `_ab`
     * expansion and missing/non-image file warnings.
     */
    fun parseScriptActions(
        scriptText: String,
        imageEntries: Map<String, Long>,
        isAbDevice: Boolean? = null
    ): List<FastbootAction> {
        val actions = mutableListOf<FastbootAction>()
        val detailed = FlashScriptParser.parseScriptDetailed(scriptText)
        if (detailed.blockingIssues.isNotEmpty()) {
            return detailed.blockingIssues.map { FastbootAction.SkippedNotice("Blocked script: $it") }
        }
        val parsedTasks = detailed.tasks

        for (task in parsedTasks) {
            when (task.type) {
                TaskType.FLASH -> {
                    val targetName = task.fileName.trim('"', '\'').substringAfterLast('/')
                    if (FlashScriptParser.isWipeSuperTask(task)) {
                        val superMatch = imageEntries.keys.firstOrNull {
                            it.substringAfterLast('/').equals(targetName, ignoreCase = true)
                        }
                        if (superMatch != null) {
                            actions.add(FastbootAction.WipeSuper(superMatch, imageEntries[superMatch] ?: 0L))
                        } else {
                            actions.add(FastbootAction.SkippedNotice("Skipped wipe-super: $targetName not in archive"))
                        }
                        continue
                    }

                    val matchedEntry = imageEntries.keys.firstOrNull {
                        it.equals(task.fileName.trimStart('.', '/'), ignoreCase = true) ||
                            it.substringAfterLast('/').equals(targetName, ignoreCase = true)
                    }
                    if (matchedEntry == null) {
                        actions.add(
                            FastbootAction.SkippedNotice("Skipped '${task.partition}' ($targetName not matched as flashable image)")
                        )
                        continue
                    }
                    val size = imageEntries[matchedEntry] ?: 0L
                    val rawPart = task.partition
                    if (rawPart.endsWith("_ab", ignoreCase = true) && isAbDevice != false) {
                        val base = rawPart.dropLast(3)
                        actions.add(FastbootAction.Flash("${base}_a", matchedEntry, size, task.disableVerity, task.disableVerification))
                        actions.add(FastbootAction.Flash("${base}_b", matchedEntry, size, task.disableVerity, task.disableVerification))
                    } else if (rawPart.endsWith("_ab", ignoreCase = true) && isAbDevice == false) {
                        actions.add(FastbootAction.Flash(rawPart.dropLast(3), matchedEntry, size, task.disableVerity, task.disableVerification))
                    } else {
                        val resolvedPart = if (task.slot != null && !rawPart.endsWith("_a") && !rawPart.endsWith("_b")) {
                            "${rawPart}_${task.slot}"
                        } else {
                            rawPart
                        }
                        actions.add(FastbootAction.Flash(resolvedPart, matchedEntry, size, task.disableVerity, task.disableVerification))
                    }
                }
                TaskType.ERASE -> actions.add(FastbootAction.Erase(task.partition))
                TaskType.WIPE -> {
                    actions.add(FastbootAction.Erase("userdata"))
                    actions.add(FastbootAction.Erase("metadata"))
                }
                TaskType.SET_ACTIVE -> actions.add(FastbootAction.SetActiveSlot(task.slot ?: task.partition.ifBlank { "a" }))
                TaskType.DELETE_LOGICAL -> actions.add(FastbootAction.DeleteLogical(task.partition))
                TaskType.CREATE_LOGICAL -> {
                    val size = task.extraArgs.firstOrNull()?.toLongOrNull()
                    if (size == null || size <= 0L) {
                        return listOf(FastbootAction.SkippedNotice("Blocked invalid create-logical-partition size for ${task.partition}"))
                    }
                    actions.add(FastbootAction.CreateLogical(task.partition, size))
                }
                TaskType.RESIZE_LOGICAL -> {
                    val size = task.extraArgs.firstOrNull()?.toLongOrNull()
                    if (size == null || size <= 0L) {
                        return listOf(FastbootAction.SkippedNotice("Blocked invalid resize-logical-partition size for ${task.partition}"))
                    }
                    actions.add(FastbootAction.ResizeLogical(task.partition, size))
                }
                TaskType.REBOOT -> actions.add(FastbootAction.RebootTarget(""))
                TaskType.REBOOT_BOOTLOADER -> actions.add(FastbootAction.RebootTarget("bootloader"))
                TaskType.REBOOT_FASTBOOT -> actions.add(FastbootAction.RebootTarget("fastboot"))
                TaskType.REBOOT_RECOVERY -> actions.add(FastbootAction.RebootTarget("recovery"))
                TaskType.RAW -> when (task.partition.lowercase()) {
                    "oem" -> if (task.extraArgs.isNotEmpty()) {
                        actions.add(FastbootAction.OemCommand(task.extraArgs.joinToString(" ")))
                    }
                    "flashing" -> if (task.extraArgs.isNotEmpty()) {
                        actions.add(FastbootAction.OemCommand("flashing ${task.extraArgs.joinToString(" ")}"))
                    }
                    "snapshot-update" -> if (task.extraArgs.firstOrNull()?.equals("cancel", ignoreCase = true) == true) {
                        actions.add(FastbootAction.SnapshotCancel)
                    }
                    // `format`, `reboot-edl` and the like are not run by Mi Flash: say so instead of dropping them.
                    else -> actions.add(
                        FastbootAction.SkippedNotice("Skipped '${(listOf(task.partition) + task.extraArgs).joinToString(" ")}': not supported here")
                    )
                }
                TaskType.GETVAR -> Unit
            }
        }
        return actions
    }

    fun extractSafetyMetadata(scripts: Map<String, String>): Pair<String, String> {
        var product = ""
        var anti = ""
        val combined = scripts.values.joinToString("\n")

        Regex("""(?:CURRENT_PRODUCT\s*=|\^\s*product:\s*\*?|product\s*[:=]\s*\*?)([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE)
            .find(combined)
            ?.let { product = it.groupValues[1].trim() }

        if (product.isBlank()) {
            Regex("""grep\s+.*?"product:\s*([A-Za-z0-9_]+)"""", RegexOption.IGNORE_CASE)
                .find(combined)
                ?.let { product = it.groupValues[1].trim() }
        }

        Regex("""CURRENT_ANTI_VER\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(combined)
            ?.let { anti = it.groupValues[1].trim() }

        return product to anti
    }

    private fun tokenizeCommand(line: String): List<String> {
        val result = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuote: Char? = null
        for (ch in line) {
            when {
                inQuote != null -> {
                    if (ch == inQuote) inQuote = null else cur.append(ch)
                }
                ch == '"' || ch == '\'' -> inQuote = ch
                ch.isWhitespace() -> {
                    if (cur.isNotEmpty()) {
                        result.add(cur.toString())
                        cur.setLength(0)
                    }
                }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) result.add(cur.toString())
        return result
    }

    fun streamSelectedImages(
        rawStream: InputStream,
        neededImageNames: Set<String>,
        onImageLoaded: (imageName: String, bytes: ByteArray) -> Unit
    ) {
        openTarStream(rawStream).use { tar ->
            iterateTarEntries(tar) { name, size, entryStream ->
                val normalized = name.trimStart('.', '/')
                if (normalized in neededImageNames && size > 0L) {
                    val bytes = entryStream.readBytes()
                    onImageLoaded(normalized, bytes)
                }
            }
        }
    }

    /**
     * Streams ONLY the needed images sequentially to disk under [outputDir] using a 64 KB buffer
     * so multi-gigabyte Fastboot ROMs (`super.img`) never cause OutOfMemoryError on Android.
     */
    fun extractSelectedToDirectory(
        rawStream: InputStream,
        neededImageNames: Set<String>,
        outputDir: File,
        isCancelled: () -> Boolean = { false },
        onFileProgress: (entryName: String, bytesWritten: Long, totalSize: Long) -> Unit = { _, _, _ -> }
    ): Map<String, File> {
        outputDir.mkdirs()
        val extracted = linkedMapOf<String, File>()
        val copyBuf = ByteArray(64 * 1024)
        var idx = 0

        openTarStream(rawStream).use { tar ->
            iterateTarEntries(tar) { name, size, entryStream ->
                if (isCancelled()) error("Extraction cancelled")
                val normalized = name.trimStart('.', '/')
                if (normalized in neededImageNames && size > 0L) {
                    val safeName = "${idx++}_${normalized.substringAfterLast('/')}"
                    val outFile = File(outputDir, safeName)
                    var written = 0L
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            if (isCancelled()) error("Extraction cancelled")
                            val n = entryStream.read(copyBuf)
                            if (n <= 0) break
                            fos.write(copyBuf, 0, n)
                            written += n
                            onFileProgress(normalized, written, size)
                        }
                    }
                    extracted[normalized] = outFile
                }
            }
        }
        return extracted
    }

    private fun openTarStream(rawStream: InputStream): InputStream {
        val buffered = BufferedInputStream(rawStream, 64 * 1024)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        return if (b0 == 0x1F && b1 == 0x8B) {
            GZIPInputStream(buffered, 64 * 1024)
        } else {
            buffered
        }
    }

    private fun iterateTarEntries(
        tar: InputStream,
        onEntry: (name: String, size: Long, entryStream: InputStream) -> Unit
    ) {
        val header = ByteArray(BLOCK_SIZE)
        var pendingLongName: String? = null

        while (true) {
            val read = readFully(tar, header)
            if (read == 0) break
            require(read == BLOCK_SIZE) { "Truncated TAR header in Fastboot ROM archive." }
            if (header.all { it == 0.toByte() }) break

            val rawName = extractCString(header, 0, 100)
            val prefix = extractCString(header, 345, 155)
            val combinedName = if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
            val size = parseOctal(header, 124, 12)
            val typeFlag = header[156].toInt().toChar()

            if (typeFlag == 'L') {
                val nameBytes = readExactBytes(tar, size)
                pendingLongName = nameBytes.toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                skipPadding(tar, size)
                continue
            }

            val entryName = pendingLongName ?: combinedName
            pendingLongName = null

            if (typeFlag == 'x' || typeFlag == 'g') {
                skipExactBytes(tar, size)
                skipPadding(tar, size)
                continue
            }

            val bounded = BoundedInputStream(tar, size)
            onEntry(entryName, size, bounded)
            val remaining = bounded.remaining()
            if (remaining > 0) {
                skipExactBytes(tar, remaining)
            }
            skipPadding(tar, size)
        }
    }

    private fun parseOctal(buf: ByteArray, offset: Int, len: Int): Long {
        if ((buf[offset].toInt() and 0x80) != 0) {
            var value = 0L
            for (i in 1 until len) {
                value = (value shl 8) or (buf[offset + i].toLong() and 0xFFL)
            }
            return value
        }
        var result = 0L
        for (i in offset until offset + len) {
            val c = buf[i].toInt().toChar()
            if (c == '\u0000' || c == ' ') {
                if (result > 0L) break else continue
            }
            if (c in '0'..'7') {
                result = (result shl 3) + (c - '0')
            }
        }
        return result
    }

    private fun extractCString(buf: ByteArray, offset: Int, len: Int): String {
        var end = offset
        while (end < offset + len && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun readFully(stream: InputStream, target: ByteArray): Int {
        var total = 0
        while (total < target.size) {
            val n = stream.read(target, total, target.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun readExactBytes(stream: InputStream, count: Long): ByteArray {
        val out = ByteArrayOutputStream(count.toInt().coerceAtMost(65_536))
        val buf = ByteArray(8192)
        var remaining = count
        while (remaining > 0) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = stream.read(buf, 0, toRead)
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }

    private fun skipExactBytes(stream: InputStream, count: Long) {
        val buf = ByteArray(16 * 1024)
        var remaining = count
        while (remaining > 0) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = stream.read(buf, 0, toRead)
            if (n < 0) break
            remaining -= n
        }
    }

    private fun skipPadding(stream: InputStream, size: Long) {
        val mod = (size % BLOCK_SIZE).toInt()
        if (mod != 0) {
            skipExactBytes(stream, (BLOCK_SIZE - mod).toLong())
        }
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private var remainingBytes: Long
    ) : InputStream() {
        fun remaining(): Long = remainingBytes

        override fun read(): Int {
            if (remainingBytes <= 0) return -1
            val b = delegate.read()
            if (b >= 0) remainingBytes--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remainingBytes <= 0) return -1
            val maxLen = minOf(len.toLong(), remainingBytes).toInt()
            val n = delegate.read(b, off, maxLen)
            if (n > 0) remainingBytes -= n
            return n
        }
    }
}
