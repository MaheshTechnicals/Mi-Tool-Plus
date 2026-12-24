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
import kotlin.coroutines.cancellation.CancellationException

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
    private const val MAX_TAR_METADATA = 1L shl 20
    private const val BLOCKED_PREFIX = "Blocked"
    private val IMAGE_EXTENSIONS = listOf(".img", ".bin", ".elf", ".mbn", ".raw", ".melf")
    // Stock scripts flash these two text lists; they are the only non-image files a script may name.
    private val LIST_FILES = setOf("crclist.txt", "sparsecrclist.txt")
    private val USER_DATA = setOf("userdata", "metadata", "data")
    private val FORMAT_AS_ERASE = setOf("userdata", "metadata", "cache")

    private val COMMENT_OR_ECHO = Regex("""^(?:#|::|//|@?rem\b|@?echo\b)""", RegexOption.IGNORE_CASE)
    private val CURRENT_ANTI = Regex("""CURRENT_ANTI_VER\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
    // `^product: *fuxi`, `product:\s*(a|b)`, `^product: *\(a\|b\)`, `device: .*fuxi`, `product=fuxi`
    private val PRODUCT_PATTERN = Regex(
        """\b(?:product|device)\s*[:=](?:\s|\\s)*(?:\.?\*\s*)?\\?\(?["']?([A-Za-z0-9_]+(?:\\?\|[A-Za-z0-9_]+)*)""",
        RegexOption.IGNORE_CASE
    )
    private val ALTERNATIVE = Regex("""\\?\|""")
    private val PRODUCT_ASSIGN = Regex("""CURRENT_PRODUCT\s*=\s*["']?\*?([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE)
    private val PRODUCT_VARIABLE_TEST = Regex(
        """(?:\$\{?|%+|!)(?:product|device)\w*\}?[%!]*["']?\s*(?:==|!=|=|\bEQU\b|\bNEQ\b)\s*(?:x(?=["']))?["']?([A-Za-z0-9_]+)""",
        RegexOption.IGNORE_CASE
    )
    private val COMPARED = Regex("""(?:==|!=|\bEQU\b|\bNEQ\b)\s*(?:x(?=["']))?["']?([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE)
    private val PRODUCT_QUERY = Regex("""getvar[\s:]+(?:product|device)\b""", RegexOption.IGNORE_CASE)
    private val ANSWER_FILTER = Regex("""\b(?:grep|findstr)\b""", RegexOption.IGNORE_CASE)
    private val USED_AS_GATE = Regex("""\|\||&&|\$\(|`|^(?:if|for)\b""", RegexOption.IGNORE_CASE)

    fun inspectTgz(rawStream: InputStream, isCancelled: () -> Boolean = { false }): TgzInspectionResult {
        val scripts = linkedMapOf<String, String>()
        val imageEntries = linkedMapOf<String, Long>()
        var totalEntries = 0

        openTarStream(rawStream).use { tar ->
            iterateTarEntries(tar, isCancelled) { name, size, entryStream ->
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

    fun hasImageExtension(path: String): Boolean {
        val lower = path.lowercase()
        return IMAGE_EXTENSIONS.any { lower.endsWith(it) }
    }

    fun isFlashableImageName(path: String): Boolean =
        hasImageExtension(path) || path.substringAfterLast('/').lowercase() in LIST_FILES

    fun isFlashingCommand(command: String): Boolean = command.trim().startsWith("flashing ", ignoreCase = true)

    private fun blocked(reason: String) = FastbootAction.SkippedNotice("$BLOCKED_PREFIX: $reason")

    internal fun isBlockingNotice(action: FastbootAction): Boolean =
        action is FastbootAction.SkippedNotice && action.reason.startsWith(BLOCKED_PREFIX)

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
        // An image-only package carries no wipe/lock intent, so it may only be used to keep data - never to
        // pretend it is a clean install or a relock.
        if (scripts.isEmpty()) {
            return if (mode == FlashMode.SAVE_USER_DATA) imageOnlyPlan(imageEntries) else emptyList()
        }

        // A package with scripts is flashed the way its script says or not at all: file names are never turned into
        // partitions behind a script that is missing, unreadable or incomplete.
        val scriptText = selectBestScript(scripts, mode)
            ?: return listOf(blocked("this ROM has no script for ${mode.title} (${mode.scriptName})"))
        val actions = parseScriptActions(scriptText, imageEntries, isAbDevice)
        if (actions.none { it is FastbootAction.Flash }) {
            return actions.filter { isBlockingNotice(it) }
                .ifEmpty { listOf(blocked("the ${mode.title} script flashes none of the files in this package")) }
        }
        // The mode is a promise: a "keep my data" plan whose final actions touch user data is refused,
        // whatever the script is called (audit F01).
        if (mode == FlashMode.SAVE_USER_DATA) {
            actions.firstOrNull { violatesPreserveMode(it) }?.let {
                return listOf(blocked("this script would not keep your data (${it.summaryLabel()})"))
            }
        }
        // The same promise for the lock state (audit B13): never relock unless the lock mode was chosen, and
        // never call a plan "and lock" when its script does not lock.
        val relocks = actions.any { it is FastbootAction.OemCommand && isRelockCommand(it.command) }
        if (mode == FlashMode.CLEAN_ALL && relocks) {
            return listOf(blocked("this script locks the bootloader, but lock was not chosen"))
        }
        if (mode == FlashMode.CLEAN_ALL_AND_LOCK) {
            if (!relocks) return listOf(blocked("lock was chosen, but this script has no lock command"))
            if (actions.any { it is FastbootAction.Flash && (it.disableVerity || it.disableVerification) }) {
                return listOf(blocked("this script disables verified boot and then locks the bootloader, which would brick the phone"))
            }
        }
        // A model check that cannot be read must not be skipped silently.
        if (extractSafetyMetadata(scripts).first.isBlank() && hasProductGate(scriptText)) {
            return listOf(blocked("this script checks the phone model in a way Mi Tool Plus cannot read")) + actions
        }
        return actions
    }

    private fun imageOnlyPlan(imageEntries: Map<String, Long>): List<FastbootAction> =
        imageEntries.entries.mapNotNull { (entryName, size) ->
            val file = entryName.substringAfterLast('/')
            if (!file.endsWith(".img", ignoreCase = true)) return@mapNotNull null
            val partition = file.substringBeforeLast('.')
            // User data, per-device calibration, and super_empty (not a partition) are never flashed by file name.
            if (partition.lowercase() in USER_DATA + setOf("cache", "persist", "super_empty")) return@mapNotNull null
            FastbootAction.Flash(partition = partition, imageFileName = entryName, sizeBytes = size)
        }

    /** True when an action would erase, overwrite or relock in a way "Save User Data" must never do. */
    fun violatesPreserveMode(a: FastbootAction): Boolean = when (a) {
        is FastbootAction.Erase -> a.partition.lowercase().removeSuffix("_a").removeSuffix("_b") in USER_DATA
        is FastbootAction.Flash -> a.partition.lowercase().removeSuffix("_a").removeSuffix("_b") in USER_DATA
        is FastbootAction.WipeSuper, is FastbootAction.DeleteLogical -> true
        is FastbootAction.OemCommand -> isRelockCommand(a.command)
        else -> false
    }

    /** `oem lock` / `flashing lock` / `flashing lock_critical`, never the unlock variants. */
    private fun isRelockCommand(command: String): Boolean =
        command.trim().lowercase().removePrefix("flashing ").trim().let { it == "lock" || it == "lock_critical" }

    private fun scriptNames(mode: FlashMode): List<String> = when (mode) {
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

    /** True for the script names a Fastboot ROM uses (as opposed to any other `.sh` inside a package). */
    fun isFlashScriptName(name: String): Boolean =
        FlashMode.entries.any { mode -> scriptNames(mode).any { it.equals(name, ignoreCase = true) } }

    fun selectBestScript(scripts: Map<String, String>, mode: FlashMode): String? {
        for (name in scriptNames(mode)) {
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
                            actions.add(blocked("the script needs $targetName for wipe-super, but it is not in the package"))
                        }
                        continue
                    }

                    val matchedEntry = imageEntries.keys.firstOrNull {
                        it.equals(task.fileName.trimStart('.', '/'), ignoreCase = true) ||
                            it.substringAfterLast('/').equals(targetName, ignoreCase = true)
                    }
                    if (matchedEntry == null) {
                        // The stock script stops here too (`|| exit 1`). Only the two text lists may be absent.
                        actions.add(
                            if (targetName.lowercase() in LIST_FILES) {
                                FastbootAction.SkippedNotice("Skipped '${task.partition}': $targetName is not in the package")
                            } else {
                                blocked("the script needs ${targetName.ifBlank { "an image" }} for '${task.partition}', but it is not in the package")
                            }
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
                    "snapshot-update" -> actions.add(
                        if (task.extraArgs.firstOrNull()?.equals("cancel", ignoreCase = true) == true) {
                            FastbootAction.SnapshotCancel
                        } else {
                            FastbootAction.SkippedNotice("Skipped 'snapshot-update ${task.extraArgs.joinToString(" ")}': not supported here")
                        }
                    )
                    "format" -> {
                        val target = task.extraArgs.firstOrNull().orEmpty()
                        if (target.lowercase().removeSuffix("_a").removeSuffix("_b") in FORMAT_AS_ERASE) {
                            actions.add(FastbootAction.Erase(target))
                            actions.add(FastbootAction.SkippedNotice("format $target is done as an erase; Android formats it on the next start"))
                        } else {
                            actions.add(blocked("the script formats '$target', which Mi Flash cannot do"))
                        }
                    }
                    // `reboot-edl` and the like are not run by Mi Flash: say so instead of dropping them.
                    else -> actions.add(
                        FastbootAction.SkippedNotice("Skipped '${(listOf(task.partition) + task.extraArgs).joinToString(" ")}': not supported here")
                    )
                }
                TaskType.GETVAR -> Unit
            }
        }
        return actions
    }

    /**
     * The codename(s) the ROM's scripts accept ("a|b" when several) and the anti-rollback version they declare.
     * Both are blank when the scripts do not say.
     */
    fun extractSafetyMetadata(scripts: Map<String, String>): Pair<String, String> {
        val combined = scripts.values.joinToString("\n")
        val anti = CURRENT_ANTI.find(combined)?.groupValues?.get(1)?.trim().orEmpty()
        return productCodenames(combined).joinToString("|") to anti
    }

    private fun codeLines(script: String): Sequence<String> =
        script.lineSequence().map { it.trim() }.filterNot { COMMENT_OR_ECHO.containsMatchIn(it) }

    private fun productCodenames(script: String): Collection<String> {
        val names = linkedMapOf<String, String>()
        codeLines(script).forEach { line ->
            // The part after `||` is the failure message, not the check.
            val test = line.substringBefore("||")
            val found = mutableListOf<String>()
            PRODUCT_PATTERN.findAll(test).forEach { found += it.groupValues[1].split(ALTERNATIVE) }
            PRODUCT_ASSIGN.findAll(test).forEach { found += it.groupValues[1] }
            PRODUCT_VARIABLE_TEST.findAll(test).forEach { found += it.groupValues[1] }
            if (PRODUCT_QUERY.containsMatchIn(test)) COMPARED.findAll(test).forEach { found += it.groupValues[1] }
            found.filter { it.isNotBlank() }.forEach { names.getOrPut(it.lowercase()) { it } }
        }
        return names.values
    }

    /** True when the script asks the phone for its model and acts on the answer. */
    private fun hasProductGate(script: String): Boolean = codeLines(script).any {
        PRODUCT_QUERY.containsMatchIn(it) && ANSWER_FILTER.containsMatchIn(it) && USED_AS_GATE.containsMatchIn(it)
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
            iterateTarEntries(tar, isCancelled) { name, size, entryStream ->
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
                    // A `.tar` cut off inside an image ends quietly: never flash the shorter file.
                    check(written == size) {
                        "Truncated archive: ${normalized.substringAfterLast('/')} has $written of $size bytes"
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
        isCancelled: () -> Boolean = { false },
        onEntry: (name: String, size: Long, entryStream: InputStream) -> Unit
    ) {
        val header = ByteArray(BLOCK_SIZE)
        var pendingLongName: String? = null
        var pax = emptyMap<String, String>()

        while (true) {
            if (isCancelled()) throw CancellationException("Cancelled while reading the archive")
            val read = readFully(tar, header)
            if (read == 0) break
            require(read == BLOCK_SIZE) { "Truncated TAR header in Fastboot ROM archive." }
            if (header.all { it == 0.toByte() }) {
                // Read on to the end: GZIP only checks its CRC-32 and length once the trailer is reached.
                drain(tar, isCancelled)
                break
            }

            val rawName = extractCString(header, 0, 100)
            val prefix = extractCString(header, 345, 155)
            val combinedName = if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
            val headerSize = parseOctal(header, 124, 12)
            val typeFlag = header[156].toInt().toChar()

            // Blocks that describe the next entry: GNU long name / long link and PAX headers.
            if (typeFlag == 'L' || typeFlag == 'K' || typeFlag == 'x' || typeFlag == 'g') {
                require(headerSize in 0L..MAX_TAR_METADATA) { "Invalid TAR metadata block in Fastboot ROM archive." }
                val data = readExactBytes(tar, headerSize)
                require(data.size.toLong() == headerSize) { "Truncated TAR archive." }
                skipPadding(tar, headerSize)
                if (typeFlag == 'L') pendingLongName = data.toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                if (typeFlag == 'x') pax = parsePaxRecords(data)
                continue
            }

            val entryName = pax["path"] ?: pendingLongName ?: combinedName
            val size = pax["size"]?.toLongOrNull() ?: headerSize
            require(typeFlag != 'S' && typeFlag != 'M' && pax.keys.none { it.startsWith("GNU.sparse") }) {
                "Unsupported TAR entry (sparse or multi-volume): $entryName. Extract the ROM and pick the folder."
            }
            pendingLongName = null
            pax = emptyMap()

            // Links, devices, directories and FIFOs carry no data.
            if (typeFlag in '1'..'6') continue
            val bounded = BoundedInputStream(tar, size)
            // '0', NUL and '7' are regular files; anything else is a vendor extension and is never flashed.
            if (typeFlag == '0' || typeFlag == '\u0000' || typeFlag == '7') onEntry(entryName, size, bounded)
            skipExactBytes(tar, bounded.remaining(), isCancelled)
            skipPadding(tar, size)
        }
    }

    /** PAX extended header: records of the form "<length> <key>=<value>\n", the length counting the whole record. */
    private fun parsePaxRecords(data: ByteArray): Map<String, String> {
        val records = mutableMapOf<String, String>()
        var pos = 0
        while (pos < data.size) {
            var space = pos
            while (space < data.size && data[space] != ' '.code.toByte()) space++
            val length = String(data, pos, space - pos, Charsets.US_ASCII).toIntOrNull() ?: break
            require(length > space - pos + 1 && length <= data.size - pos) { "Invalid PAX header in Fastboot ROM archive." }
            val record = String(data, space + 1, pos + length - space - 2, Charsets.UTF_8)
            val eq = record.indexOf('=')
            if (eq > 0) records[record.substring(0, eq)] = record.substring(eq + 1)
            pos += length
        }
        return records
    }

    private fun drain(stream: InputStream, isCancelled: () -> Boolean) {
        val buf = ByteArray(16 * 1024)
        while (stream.read(buf) >= 0) {
            if (isCancelled()) throw CancellationException("Cancelled while reading the archive")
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

    private fun skipExactBytes(stream: InputStream, count: Long, isCancelled: () -> Boolean = { false }) {
        val buf = ByteArray(16 * 1024)
        var remaining = count
        while (remaining > 0) {
            if (isCancelled()) throw CancellationException("Cancelled while reading the archive")
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = stream.read(buf, 0, toRead)
            if (n < 0) break
            remaining -= n
        }
        require(remaining <= 0L) { "Truncated TAR archive." }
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

/** A notice that refuses the whole plan. */
val FastbootAction.isBlocking: Boolean get() = TgzRomParser.isBlockingNotice(this)

/** [FastbootAction.summaryLabel] plus what it hides: `flashing …` is not an `oem` command, and the vbmeta flags. */
fun FastbootAction.displayLabel(): String = when {
    this is FastbootAction.OemCommand && TgzRomParser.isFlashingCommand(command) -> command
    this is FastbootAction.Flash && (disableVerity || disableVerification) -> summaryLabel() +
        (if (disableVerity) " --disable-verity" else "") + (if (disableVerification) " --disable-verification" else "")
    else -> summaryLabel()
}
