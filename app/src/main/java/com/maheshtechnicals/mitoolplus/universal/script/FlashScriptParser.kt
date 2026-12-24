/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.script

import com.maheshtechnicals.mitoolplus.universal.fastboot.CommandPolicy

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.SequenceInputStream

object FlashScriptParser {

    /**
     * Normalizes a filename or partition name into its canonical partition stem.
     * Examples: "boot.img" -> "boot", "vendor_boot_a.img" -> "vendor_boot",
     * "super_empty.img" -> "super_empty", "preloader_raw.img" -> "preloader".
     */
    fun normalizePartitionStem(name: String): String {
        val noExt = name
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.')
            .lowercase()
            .trim()
        val stem = noExt.removeSuffix("_ab").removeSuffix("_a").removeSuffix("_b")   // Xiaomi "_ab" = both slots
        return when {
            stem == "super_empty" || stem.startsWith("super_empty") || stem.endsWith("_super_empty") -> "super_empty"
            stem == "preloader_raw" || stem.startsWith("preloader") -> "preloader"
            stem in setOf("stock_lk", "lk_stock", "patched_lk", "lk_patched") -> "lk"
            else -> stem
        }
    }

    fun isWipeSuperTask(task: FlashTask): Boolean =
        CommandPolicy.normalize(task.rawCommandLine).substringBefore(' ') == "wipe-super"

    /**
     * Counts distinct target partitions being flashed (excludes wipe-super meta commands and avoids
     * doubling physical A+B slot targets such as boot_a + boot_b).
     */
    fun countUniquePartitions(tasks: List<FlashTask>): Int {
        return tasks
            .asSequence()
            .filter { it.type == TaskType.FLASH && !isWipeSuperTask(it) && it.partition.isNotBlank() }
            .map { normalizePartitionStem(it.partition) }
            .filter { it.isNotEmpty() }
            .distinct()
            .count()
    }

    /**
     * Patches Android Verified Boot (AVB 2.0 "AVB0") header byte 123 (flags LSB) in-place on a copy:
     * bit 0 (0x01) = HASHTREE_DISABLED (--disable-verity)
     * bit 1 (0x02) = VERIFICATION_DISABLED (--disable-verification)
     */
    fun patchVbmetaHeaderBytes(
        data: ByteArray,
        disableVerity: Boolean = true,
        disableVerification: Boolean = true
    ): ByteArray {
        if ((!disableVerity && !disableVerification) || data.size < 124) return data
        if (data[0] != 'A'.code.toByte() ||
            data[1] != 'V'.code.toByte() ||
            data[2] != 'B'.code.toByte() ||
            data[3] != '0'.code.toByte()
        ) {
            return data
        }
        var bits = 0
        if (disableVerity) bits = bits or 0x01
        if (disableVerification) bits = bits or 0x02
        val copy = data.copyOf()
        copy[123] = (copy[123].toInt() or bits).toByte()
        return copy
    }

    /**
     * Enables AVB disable-verity & disable-verification flags on vbmeta flash tasks
     * when the user opts to disable dm-verity verification (e.g. for Port ROMs).
     */
    fun applyVbmetaVerityOption(
        tasks: List<FlashTask>,
        disableVerityAndVerification: Boolean
    ): List<FlashTask> {
        if (!disableVerityAndVerification) return tasks
        return tasks.map { task ->
            if (task.type == TaskType.FLASH) {
                val stem = normalizePartitionStem(task.partition.ifBlank { task.fileName })
                if (stem == "vbmeta" || stem.startsWith("vbmeta_")) {
                    task.copy(disableVerity = true, disableVerification = true)
                } else {
                    task
                }
            } else {
                task
            }
        }
    }

    /**
     * Wraps a stream opener to apply AVB disable flags across the first 256 header bytes when
     * targeting a vbmeta image, without loading the whole file into memory.
     */
    fun wrapStreamWithAvbPatch(
        openStream: () -> InputStream?,
        disableVerity: Boolean,
        disableVerification: Boolean
    ): () -> InputStream? {
        if (!disableVerity && !disableVerification) return openStream
        return {
            val raw = openStream()
            if (raw == null) {
                null
            } else {
                val bis = if (raw is BufferedInputStream) raw else BufferedInputStream(raw, 8192)
                val headerBuf = ByteArray(256)
                var readCount = 0
                while (readCount < headerBuf.size) {
                    val n = bis.read(headerBuf, readCount, headerBuf.size - readCount)
                    if (n <= 0) break
                    readCount += n
                }
                val actualHeader = if (readCount == headerBuf.size) headerBuf else headerBuf.copyOf(readCount)
                val patchedHeader = patchVbmetaHeaderBytes(actualHeader, disableVerity, disableVerification)
                SequenceInputStream(ByteArrayInputStream(patchedHeader), bis)
            }
        }
    }

    private val KNOWN_LOGICAL_PARTITIONS = setOf(
        "system", "vendor", "product", "system_ext", "odm", "odm_dlkm", "vendor_dlkm",
        "system_dlkm", "mi_ext", "my_product", "my_stock", "my_region", "my_bigball",
        "my_carrier", "my_heytap", "my_engineering", "my_manifest", "my_company", "my_preload", "super"
    )

    internal fun isKnownLogicalName(partition: String): Boolean {
        val stem = partition.lowercase().removeSuffix("_a").removeSuffix("_b")
        return stem in KNOWN_LOGICAL_PARTITIONS || stem.startsWith("my_") || stem.endsWith("_dlkm")
    }

    data class ScriptCapabilities(
        val hasSlotSelection: Boolean = false,
        val hasFormatCommand: Boolean = false,
        val prefersDirectFastbootd: Boolean = false,
        val hasScriptWipePrompt: Boolean = false
    ) {
        val hidesFourWayWizard: Boolean get() = hasSlotSelection && hasFormatCommand
    }

    fun detectScriptCapabilities(tasks: List<FlashTask>, rawScript: String = ""): ScriptCapabilities {
        val wipePrompt = Regex("""\bformat_data\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawScript)
        return ScriptCapabilities(
            hasSlotSelection = tasks.any { it.type == TaskType.SET_ACTIVE || it.slot in setOf("a", "b") ||
                it.partition.endsWith("_a", true) || it.partition.endsWith("_b", true) },
            hasFormatCommand = wipePrompt || tasks.any {
                it.type == TaskType.WIPE ||
                    (it.type == TaskType.ERASE && normalizePartitionStem(it.partition) in setOf("userdata", "metadata")) ||
                    it.rawCommandLine.startsWith("fastboot format ", true)
            },
            prefersDirectFastbootd = FlashExecutor.requiresFastbootd(tasks) &&
                tasks.none { it.type == TaskType.FLASH && it.phase == FlashingPhase.FIRMWARE_BOOTLOADER },
            hasScriptWipePrompt = wipePrompt
        )
    }

    data class ScriptParseResult(
        val tasks: List<FlashTask>,
        val blockingIssues: List<String> = emptyList(),
        val expectedProduct: String? = null
    )

    private data class IndexedLine(val lineNumber: Int, val text: String)

    /**
     * Parses Windows .bat, .cmd or Bash / Termux .sh script content into structured FlashTask list.
     * Evaluates variable assignments and static conditionals in source order, expands static loops,
     * and preserves source line numbers.
     */
    fun parseScript(scriptContent: String): List<FlashTask> =
        parseScriptDetailed(scriptContent).tasks

    fun parseScriptDetailed(scriptContent: String): ScriptParseResult {
        val lines = scriptContent.lines()
        val blockingIssues = mutableListOf<String>()
        val expandedLines = preprocessAndExpand(lines, blockingIssues)

        val tasks = mutableListOf<FlashTask>()
        var taskId = 1

        for (entry in expandedLines) {
            var added = false
            for (text in splitWipeOption(entry.text, entry.lineNumber, blockingIssues)) {
                val task = parseCommandLine(text, taskId, entry.lineNumber, blockingIssues) ?: continue
                tasks.add(task)
                taskId++
                added = true
            }
            if (added) {
                if (fastbootMentions(entry.text) > 1) {
                    blockingIssues.add("Line ${entry.lineNumber}: several fastboot commands on one line (&&, ||, ;) are not supported; only the first is in the plan")
                }
            } else if (looksLikeFastbootWrite(entry.text)) {
                blockingIssues.add("Line ${entry.lineNumber}: could not understand '${entry.text.trim().take(80)}'; it is NOT in the plan")
            }
        }

        val slotted = normalizeFlashSlots(tasks, blockingIssues)
        classifyPhases(slotted)
        val expectedProduct = extractExpectedProduct(scriptContent)
        return ScriptParseResult(
            tasks = slotted,
            blockingIssues = blockingIssues.distinct(),
            expectedProduct = expectedProduct
        )
    }

    /**
     * `-w` is an option that can sit on the same line as a command (`fastboot -w reboot`, `fastboot -w flash boot b.img`).
     * One line builds one task, so the two used to swallow each other. Split them in AOSP's order: the wipe runs after
     * the other command, but before a reboot.
     */
    private fun splitWipeOption(line: String, lineNumber: Int, issues: MutableList<String>): List<String> {
        val (command, prefixed) = cleanCommand(line) ?: return listOf(line)
        val words = tokenize(command).map { it.lowercase() }
        if ("-w" !in words || (!prefixed && words.firstOrNull() != "-w")) return listOf(line)
        if (words.any { it == "update" || it == "flashall" }) {
            issues.add("Line $lineNumber: 'fastboot -w' together with update/flashall is not supported")
        }
        val other = words.firstOrNull { it != "-w" && (it in FASTBOOT_VERBS || it.startsWith("--set-active=")) }
            ?: return listOf(line)
        val rest = "fastboot " + command.replace(Regex("""(?<!\S)-w(?!\S)"""), " ").trim()
        return if (other.startsWith("reboot")) listOf("fastboot -w", rest) else listOf(rest, "fastboot -w")
    }

    /** Known fastboot action verbs. */
    private val FASTBOOT_VERBS = setOf(
        "flash", "erase", "reboot", "reboot-fastboot", "reboot-bootloader",
        "reboot-recovery", "wipe-super", "set_active", "--set-active",
        "delete-logical-partition", "create-logical-partition", "resize-logical-partition",
        "snapshot-update", "oem", "flashing", "format", "reboot-edl", "-w"
    )

    private val FASTBOOT_WORD = Regex("""(?<![\w-])(?:termux-)?fastboot(?![\w-])""", RegexOption.IGNORE_CASE)
    private val NOT_A_COMMAND = Regex("""^\s*(?:@?echo|printf|print|rem|@rem|::|#|//)\b|^\s*(?:#|::)""", RegexOption.IGNORE_CASE)
    private val FASTBOOT_WRITE = Regex(
        """\b(?:flash|flash:raw|flashall|update|erase|format|wipe-super|delete-logical-partition|create-logical-partition|""" +
            """resize-logical-partition|set_active|--set-active|oem|flashing|boot|snapshot-update|-w)\b""",
        RegexOption.IGNORE_CASE
    )

    private fun fastbootMentions(text: String): Int =
        if (NOT_A_COMMAND.containsMatchIn(text)) 0 else FASTBOOT_WORD.findAll(text).count()

    /** A line that calls fastboot with a writing verb but produced no task: it must not vanish from the plan silently. */
    private fun looksLikeFastbootWrite(text: String): Boolean =
        !NOT_A_COMMAND.containsMatchIn(text) && FASTBOOT_WORD.containsMatchIn(text) &&
            FASTBOOT_WRITE.containsMatchIn(text.substringAfter(FASTBOOT_WORD.find(text)!!.value))

    /**
     * Moves a script to the slot the user picked: its slot-specific writes are renamed to that slot and that slot is
     * activated, so the phone never boots a slot the plan did not write (G-04). Null when this cannot be done safely:
     * a step names no slot (the phone decides where it goes), or logical partitions are created/resized by name.
     */
    fun retargetSlot(tasks: List<FlashTask>, slot: String): List<FlashTask>? {
        if (slot != "a" && slot != "b") return null
        val layoutEdits = setOf(TaskType.DELETE_LOGICAL, TaskType.CREATE_LOGICAL, TaskType.RESIZE_LOGICAL)
        if (tasks.any { it.type in layoutEdits }) return null
        fun writes(t: FlashTask) = (t.type == TaskType.FLASH && !isWipeSuperTask(t)) || t.type == TaskType.ERASE
        val targets = tasks.filter(::writes).map { it.partition }
        if (targets.any { partitionSlot(it) == null && !it.endsWith("_ab") && !isSlotless(it) }) return null
        val slotted = targets.filter { partitionSlot(it) != null }
        if (slotted.isEmpty()) return null
        // A partition the script writes to both slots stays as it is; one written to a single slot moves to [slot].
        val written = slotted.groupBy({ it.dropLast(2).lowercase() }, { partitionSlot(it) })
        val moved = tasks.map { t ->
            val current = partitionSlot(t.partition)
            when {
                t.type == TaskType.SET_ACTIVE -> t.copy(slot = slot, rawCommandLine = "fastboot --set-active=$slot")
                writes(t) && current != null && current != slot && written[t.partition.dropLast(2).lowercase()]?.distinct()?.size == 1 -> {
                    val name = t.partition.dropLast(1) + slot
                    t.copy(partition = name, slot = t.slot?.let { slot }, rawCommandLine = t.rawCommandLine.replaceFirst(t.partition, name))
                }
                else -> t
            }
        }
        return if (moved.any { it.type == TaskType.SET_ACTIVE }) moved else moved + FlashTask(
            id = moved.size + 1, type = TaskType.SET_ACTIVE, rawCommandLine = "fastboot --set-active=$slot",
            slot = slot, phase = FlashingPhase.FINALIZATION
        )
    }

    internal fun isSlotless(partition: String): Boolean = CommandPolicy.stripSlot(partition.lowercase()) in SLOTLESS_PARTITIONS

    /** The partition an image file is obviously meant for, or null when its name says nothing certain (G-38). */
    fun guessPartition(fileName: String, known: Collection<String>): String? {
        val stem = normalizePartitionStem(fileName)
        if (stem in known || isKnownLogicalName(stem)) return stem
        val name = fileName.substringAfterLast('/').substringBeforeLast('.').lowercase()
        val hits = known.distinct().filter { Regex("(^|[^a-z0-9])${Regex.escape(it)}($|[^a-z0-9])").containsMatchIn(name) }
        val longest = hits.maxOfOrNull { it.length } ?: return null
        return hits.singleOrNull { it.length == longest }
    }

    /** Partitions that exist once per device; `--slot=` does not suffix them (AOSP fastboot checks `has-slot:`). */
    private val SLOTLESS_PARTITIONS = setOf(
        "super", "super_empty", "userdata", "metadata", "cache", "misc", "frp", "persist", "devinfo", "efs", "modemst1", "modemst2", "fsg", "fsc"
    )

    /**
     * Makes `--slot=` visible and real: the executor only sends the partition name, so `--slot=all` used to write one slot
     * and `--slot=b` the active one while the plan showed neither (audit B1). A slot of a or b becomes `<part>_a/_b`,
     * `all` becomes one task per slot, and anything that cannot be resolved without the phone (`other`, `current`,
     * unresolved variables) is reported as a blocking issue instead of being guessed.
     */
    internal fun normalizeFlashSlots(tasks: List<FlashTask>, issues: MutableList<String>): List<FlashTask> {
        val out = mutableListOf<FlashTask>()
        for (task in tasks) {
            val slot = task.slot?.trim()?.lowercase()
            if (task.type != TaskType.FLASH || slot.isNullOrEmpty()) {
                out += task
                continue
            }
            val base = task.partition
            val explicit = when {
                base.endsWith("_a") -> "a"
                base.endsWith("_b") -> "b"
                else -> null
            }
            fun named(target: String): FlashTask {
                val name = if (explicit != null || CommandPolicy.stripSlot(base) in SLOTLESS_PARTITIONS) base else "${base}_$target"
                return task.copy(
                    partition = name,
                    slot = target,
                    rawCommandLine = listOf("fastboot", "flash", name, task.fileName).filter { it.isNotBlank() }.joinToString(" ")
                )
            }
            when (slot) {
                "a", "b" -> {
                    if (explicit != null && explicit != slot) {
                        issues += "Line ${task.sourceLine}: --slot=$slot conflicts with the partition name '$base'"
                    } else out += named(slot)
                }
                "all" -> if (explicit != null) out += named(explicit) else {
                    val unslotted = CommandPolicy.stripSlot(base) in SLOTLESS_PARTITIONS
                    out += named("a")
                    if (!unslotted) out += named("b")
                }
                else -> issues += "Line ${task.sourceLine}: --slot=$slot cannot be resolved without the phone; choose a or b explicitly"
            }
        }
        return out.mapIndexed { index, t -> t.copy(id = index + 1) }
    }

    /** The only lines that name the device a script was written for (G-21): a comment or echo never does. */
    private val PRODUCT_LINE = Regex(
        """getvar[\s:]+product\b|\^\s*product:|CURRENT_PRODUCT\s*=|\b(?:grep|findstr)\b.*product:""",
        RegexOption.IGNORE_CASE
    )
    private val PRODUCT_VALUES = listOf(
        Regex("""CURRENT_PRODUCT\s*=\s*["']?([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE),
        Regex("""\^\s*product:\s*\*?\s*([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE),
        Regex("""["']\s*product:\s*\*?\s*([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE)
    )

    private fun extractExpectedProduct(scriptContent: String): String? {
        val lines = scriptContent.lines().filter { !NOT_A_COMMAND.containsMatchIn(it) && PRODUCT_LINE.containsMatchIn(it) }
        return PRODUCT_VALUES.firstNotNullOfOrNull { regex -> lines.firstNotNullOfOrNull { regex.find(it)?.groupValues?.get(1) } }
    }

    fun parseStream(stream: InputStream): List<FlashTask> {
        val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
        val lines = reader.readLines()
        return parseScript(lines.joinToString("\n"))
    }

    // ---- Shell functions, batch subroutines and jumps (G-03, G-20) ----

    /** A line that runs fastboot, whatever the script calls the binary. */
    private val FASTBOOT_REF = Regex(
        """\b(?:termux-)?fastboot\b|\$\{?(?:FASTBOOT_CMD|FASTBOOT|FB)(?![A-Za-z0-9_])\}?|%(?:FASTBOOT|FB)%|!(?:FASTBOOT|FB)!""",
        RegexOption.IGNORE_CASE
    )
    private val COMMAND_SEPARATOR = Regex("""[&|;]""")
    private val COMMENT = Regex("""^(?:@?rem\b|::|#|//)""", RegexOption.IGNORE_CASE)

    private fun runsFastboot(text: String): Boolean =
        !(NOT_A_COMMAND.containsMatchIn(text) && !COMMAND_SEPARATOR.containsMatchIn(text)) && FASTBOOT_REF.containsMatchIn(text)

    private fun runsFastbootWrite(text: String): Boolean {
        if (!runsFastboot(text)) return false
        val binary = FASTBOOT_REF.find(text) ?: return false
        return FASTBOOT_WRITE.containsMatchIn(text.substring(binary.range.last + 1))
    }

    private val FUNCTION_HEADER = Regex(
        """^(?:function\s+([A-Za-z_][\w.-]*)(?:\s*\(\s*\))?|([A-Za-z_][\w.-]*)\s*\(\s*\))\s*(\{.*)?$"""
    )

    private class FunctionBlock(val name: String, val body: List<String>, val end: Int, val closed: Boolean)

    /** The shell function defined at [at] (`name() {`, one-line or not), or null when that line is something else. */
    private fun functionAt(lines: List<String>, at: Int): FunctionBlock? {
        val header = FUNCTION_HEADER.matchEntire(lines[at].trim()) ?: return null
        val name = header.groupValues[1].ifEmpty { header.groupValues[2] }
        var i = at
        if (header.groupValues[3].isEmpty()) {
            // `name()` alone is a definition only when its `{` follows; otherwise it is a call.
            i = at + 1
            while (i < lines.size && lines[i].isBlank()) i++
            if (i >= lines.size || !lines[i].trim().startsWith("{")) return null
        }
        val body = mutableListOf<String>()
        var depth = 0
        var opened = false
        while (i < lines.size) {
            var text = if (i == at) header.groupValues[3] else lines[i].trim()
            if (!text.startsWith("#")) {
                depth += text.count { it == '{' } - text.count { it == '}' }
                if (!opened && '{' in text) {
                    opened = true
                    text = text.substringAfter('{')
                }
                val closes = opened && depth <= 0
                if (closes) text = text.substringBeforeLast('}')
                text.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { body.add(it) }
                if (closes) return FunctionBlock(name, body, i + 1, true)
            }
            i++
        }
        return FunctionBlock(name, body, lines.size, false)
    }

    private val BATCH_LABEL = Regex("""^:([^:\s]\S*)""")
    private val SUBROUTINE_END = Regex("""^(?:exit\s+/b\b|goto\s+:?eof\b)""", RegexOption.IGNORE_CASE)
    private val CALL_LABEL = Regex("""\bcall\s+:([A-Za-z0-9_.-]+)""", RegexOption.IGNORE_CASE)

    /** The lines of a batch label, up to the next label or the end of the subroutine. */
    private fun labelSection(lines: List<String>, label: Int): List<String> =
        lines.drop(label + 1).takeWhile { !BATCH_LABEL.containsMatchIn(it) && !SUBROUTINE_END.containsMatchIn(it) }

    private fun invokes(text: String, function: String): Boolean =
        Regex("""(?:^|[;&|]\s*|\b(?:then|do|else)\s+)${Regex.escape(function)}(?=$|[\s;&|)])""").containsMatchIn(text)

    private class Callables(val functions: Set<String>, val labels: Set<String>) {
        fun calledBy(text: String): String? =
            CALL_LABEL.find(text)?.groupValues?.get(1)?.takeIf { it.lowercase() in labels }?.let { "call :$it" }
                ?: functions.firstOrNull { invokes(text, it) }
    }

    /** Shell functions and batch subroutines that write to the phone, directly or through each other. */
    private fun writingCallables(lines: List<String>): Callables {
        val trimmed = lines.map { it.trim().trimStart('@').trim() }
        val functions = mutableMapOf<String, List<String>>()
        var at = 0
        while (at < lines.size) {
            val block = functionAt(lines, at)
            if (block == null) at++ else {
                // These two are understood by name: a call becomes the command itself.
                if (!block.name.startsWith("FlashImage") && block.name != "RebootFastbootD") functions[block.name] = block.body
                at = block.end
            }
        }
        val labels = mutableMapOf<String, List<String>>()
        trimmed.forEachIndexed { index, line ->
            BATCH_LABEL.find(line)?.let { labels[it.groupValues[1].lowercase()] = labelSection(trimmed, index) }
        }
        var found = Callables(emptySet(), emptySet())
        while (true) {
            fun writes(body: List<String>) = body.any { !COMMENT.containsMatchIn(it) && (runsFastbootWrite(it) || found.calledBy(it) != null) }
            val next = Callables(functions.filterValues(::writes).keys, labels.filterValues(::writes).keys)
            if (next.functions == found.functions && next.labels == found.labels) return next
            found = next
        }
    }

    private val GOTO = Regex("""\bgoto\s+:?([A-Za-z0-9_.-]+)""", RegexOption.IGNORE_CASE)
    private val ERRORLEVEL_FAILURE = Regex(
        """(?<!not )errorlevel\s+1\b|[%!]errorlevel[%!]"?\s*(?:neq|gtr|!=)\s*"?0|[%!]errorlevel[%!]"?\s*equ\s*"?1|not\s+"?[%!]errorlevel[%!]"?\s*(?:==|equ)\s*"?0""",
        RegexOption.IGNORE_CASE
    )
    private val FAILURE_LABEL = Regex("""err|fail|abort|wrong|mismatch|invalid""", RegexOption.IGNORE_CASE)

    /**
     * A forward `goto` over fastboot writes means the script decides at run time whether they happen ("wipe data?"), so
     * they cannot simply be put in the plan. Jumps that only leave after a failed command are not such a decision.
     */
    private fun findSkippingGotos(lines: List<String>, issues: MutableList<String>) {
        val trimmed = lines.map { it.trim().trimStart('@').trim() }
        val labels = HashMap<String, Int>()
        trimmed.forEachIndexed { index, line ->
            BATCH_LABEL.find(line)?.let { labels.putIfAbsent(it.groupValues[1].lowercase(), index) }
        }
        val blocks = mutableListOf<Pair<String, String>>()   // open `(` blocks: header line and the command before it
        var command = ""
        trimmed.forEachIndexed { index, line ->
            if (line.isEmpty() || COMMENT.containsMatchIn(line)) return@forEachIndexed
            if (line.startsWith(")")) blocks.removeLastOrNull()
            val conditional = line.startsWith("if ", true)
            for (jump in GOTO.findAll(line)) {
                val before = line.substring(0, jump.range.first)
                if (before.startsWith("echo", true) && !COMMAND_SEPARATOR.containsMatchIn(before)) continue
                val target = jump.groupValues[1].lowercase()
                val to = if (target == "eof") lines.size else labels[target] ?: continue
                if (to <= index) continue
                val condition = if (conditional) line else blocks.lastOrNull()?.first.orEmpty()
                val checked = if (conditional) command else blocks.lastOrNull()?.second.orEmpty()
                val leavesOnFailure = "||" in before ||
                    (ERRORLEVEL_FAILURE.containsMatchIn(condition) && runsFastboot(checked)) ||
                    (FAILURE_LABEL.containsMatchIn(target) && to < lines.size && labelSection(trimmed, to).none(::runsFastboot))
                if (!leavesOnFailure && (index + 1 until to).any { runsFastbootWrite(trimmed[it]) }) {
                    issues.add("Line ${index + 1}: 'goto $target' can skip fastboot commands; the script decides at run time which ones run")
                }
            }
            if (line.endsWith("(")) blocks.add(line to command)
            if (!conditional && !line.startsWith(")") && !line.startsWith("goto", true) && !NOT_A_COMMAND.containsMatchIn(line)) {
                command = line
            }
        }
    }

    /** `if [ ... ]`, `if test ...` and `if ...; then` are shell; every other `if` is a batch one-liner (G-02). */
    private val SHELL_IF = Regex("""^if\s+(?:!\s*)?(?:\[\[?\s|test\s|\(\()|;\s*then\b""", RegexOption.IGNORE_CASE)

    /**
     * Preprocesses script strictly in source order: tracks variable assignments/reassignments,
     * evaluates a bounded static conditional subset (rejecting dynamic conditional branches that
     * contain fastboot writes), expands bash/bat static loops, and strips function definitions.
     */
    private fun preprocessAndExpand(
        lines: List<String>,
        blockingIssues: MutableList<String>
    ): List<IndexedLine> {
        val variables = mutableMapOf("OTH" to "a", "CUR" to "b")
        val expanded = mutableListOf<IndexedLine>()

        val assignment = Regex("""^(?:@?set\s+)?["']?([a-zA-Z_]\w*)=(.*?)["']?\s*$""", RegexOption.IGNORE_CASE)
        val reference = Regex("""\$\{([a-zA-Z_]\w*)\}|\$([a-zA-Z_]\w*)|%([a-zA-Z_]\w*)%|!([a-zA-Z_]\w*)!""")
        fun substituteVars(input: String, local: Map<String, String> = variables): String =
            reference.replace(input) { match ->
                val name = match.groupValues.drop(1).first { it.isNotEmpty() }
                local[name] ?: if (match.value.startsWith('%') || match.value.startsWith('!')) {
                    local[name.uppercase()] ?: match.value
                } else match.value
            }

        val bashLoop = Regex("""for\s+([a-zA-Z_]\w*)\s+in\s+([^;]+);\s*do\b\s*(.*)""")
        val batchLoop = Regex("""for\s+%%([a-zA-Z0-9_]+)\s+in\s+\((.*?)\)\s+do\s+(.*)""", RegexOption.IGNORE_CASE)
        val dynamicLoop = Regex("""for\s+/f\b.*""", RegexOption.IGNORE_CASE)
        val separator = Regex("""[\s,]+""")
        val bashEnd = Regex(""";\s*done\s*$""")
        val batchIfBlockStart = Regex("""^if\s+(?:not\s+)?(.+?)\s*\(\s*$""", RegexOption.IGNORE_CASE)
        val batchElseStart = Regex("""^\)\s*else\s*\(\s*$|^else\s*\(\s*$""", RegexOption.IGNORE_CASE)
        val batchSingleIf = Regex("""^if\s+(?:not\s+)?(?:"[^"]*"\s*(?:==|equ|neq)\s*"[^"]*"|\S+\s*(?:==|equ|neq)\s*\S+|exist\s+\S+|errorlevel\s+\S+|defined\s+\S+)\s+(.+)$""", RegexOption.IGNORE_CASE)
        val bashIfStart = Regex("""^if\s+(.+)$""", RegexOption.IGNORE_CASE)
        val caseStart = Regex("""^case\s+.+?\s+in(?:\s|$)""")

        fun evalStaticEquality(exprRaw: String, negated: Boolean): Boolean? {
            val expr = substituteVars(exprRaw.trim()).trim()
            if (reference.containsMatchIn(expr) || expr.contains("$(")) return null
            // Strip optional [ ... ] or [[ ... ]] and ; then
            val cleaned = expr
                .replace(Regex(""";\s*then\b.*$""", RegexOption.IGNORE_CASE), "")
                .trim()
                .let {
                    // Only a shell test (`[ x = y ]`) is wrapped; in batch `[%x%] EQU []` the brackets are the text.
                    when {
                        it.startsWith("[[ ") && it.endsWith("]]") -> it.removeSurrounding("[[", "]]")
                        it.startsWith("[ ") && it.endsWith("]") -> it.removeSurrounding("[", "]")
                        else -> it
                    }
                }
                .trim()
            if (cleaned.equals("true", ignoreCase = true)) return !negated
            if (cleaned.equals("false", ignoreCase = true)) return negated
            val eqMatch = Regex("""^("([^"]*)"|'([^']*)'|([^\s=!]+))\s*(==|=|!=|equ|neq)\s*("([^"]*)"|'([^']*)'|([^\s=!]+))$""", RegexOption.IGNORE_CASE)
                .matchEntire(cleaned) ?: return null
            val lhs = eqMatch.groupValues[2].ifEmpty { eqMatch.groupValues[3].ifEmpty { eqMatch.groupValues[4] } }
            val op = eqMatch.groupValues[5].lowercase()
            val rhs = eqMatch.groupValues[6].ifEmpty { eqMatch.groupValues[7].ifEmpty { eqMatch.groupValues[8] } }
            val eq = lhs == rhs
            val result = if (op == "!=" || op == "neq") !eq else eq
            return if (negated) !result else result
        }

        fun transformLine(lineNumber: Int, rawText: String, localVars: Map<String, String>): IndexedLine? {
            val t = substituteVars(rawText.trim(), localVars)
            if ("%%" in t) return null
            val flashCallRegex = Regex("""FlashImage(?:Silent|Verbose)\s+["']?([^"'\s]+)["']?\s+["']?([^"'\s]+)["']?""")
            val flashMatch = flashCallRegex.find(t)
            if (flashMatch != null) {
                var part = flashMatch.groupValues[1]
                val img = flashMatch.groupValues[2]
                if (part.equals("preloader_a", ignoreCase = true) || part.equals("preloader_b", ignoreCase = true)) {
                    part = "preloader"
                }
                return IndexedLine(lineNumber, "fastboot flash $part $img")
            }
            if (t.equals("RebootFastbootD", ignoreCase = true) || t.equals("RebootFastbootD()", ignoreCase = true)) {
                return IndexedLine(lineNumber, "fastboot reboot fastboot")
            }
            return IndexedLine(lineNumber, t)
        }

        val callables = writingCallables(lines)

        fun containsFastbootWrite(blockLines: List<IndexedLine>): Boolean {
            return blockLines.any { entry ->
                if (callables.calledBy(entry.text) != null) return@any true
                val transformed = transformLine(entry.lineNumber, entry.text, variables) ?: return@any false
                val parsed = parseCommandLine(transformed.text, 0, entry.lineNumber, null)
                (parsed != null && parsed.type != TaskType.GETVAR) || runsFastbootWrite(transformed.text)
            }
        }

        // After a branch that could not be evaluated, anything it assigns is unknown: later uses must block, not use the
        // earlier value (audit B15).
        fun forgetAssigned(body: List<IndexedLine>) {
            for (entry in body) {
                val name = assignment.matchEntire(entry.text.trim().trimStart('@').trim())?.groupValues?.get(1) ?: continue
                variables.remove(name)
                variables.remove(name.uppercase())
            }
        }

        fun processBlock(blockLines: List<IndexedLine>) {
            var index = 0
            val texts = blockLines.map { it.text }

            fun readBody(end: String): List<IndexedLine> {
                val body = mutableListOf<IndexedLine>()
                var depth = 1
                while (index < blockLines.size) {
                    val item = blockLines[index++]
                    val line = item.text.trim()
                    if (line == end) {
                        if (--depth == 0) return body
                    } else if ((end == ")" && line.endsWith('(')) ||
                        (end == "done" && bashLoop.matches(line) && !bashEnd.containsMatchIn(line))
                    ) depth++
                    body.add(IndexedLine(item.lineNumber, line))
                }
                return emptyList()
            }

            fun readCaseBody(): List<IndexedLine> {
                val body = mutableListOf<IndexedLine>()
                var depth = 1
                while (index < blockLines.size) {
                    val item = blockLines[index++]
                    val line = item.text.trim()
                    if (line == "esac" || line.startsWith("esac ") || line.startsWith("esac;")) {
                        if (--depth == 0) break
                    } else if (caseStart.containsMatchIn(line) && !line.endsWith("esac")) depth++
                    body.add(IndexedLine(item.lineNumber, line))
                }
                return body
            }

            fun readBashIfBlock(header: IndexedLine): Pair<List<Pair<String?, List<IndexedLine>>>, Boolean> {
                // Returns branches: (condExprOrNullForElse, lines) and whether `fi` closed cleanly
                val branches = mutableListOf<Pair<String?, MutableList<IndexedLine>>>()
                val headerText = header.text.trim()
                val inlineThenSplit = Regex("""^if\s+(.+?);\s*then\b(.*)$""", RegexOption.IGNORE_CASE).matchEntire(headerText)
                var currentCond: String? = inlineThenSplit?.groupValues?.get(1)?.trim()
                    ?: headerText.removePrefix("if").removePrefix("IF").trim()
                var currentBody = mutableListOf<IndexedLine>()
                // Single-line `if ...; then cmd; fi`
                if (inlineThenSplit != null) {
                    val rest = inlineThenSplit.groupValues[2].trim()
                    if (rest.endsWith("; fi") || rest.endsWith(";fi") || rest == "fi") {
                        val inner = rest.removeSuffix("fi").trim().removeSuffix(";").trim()
                        if (inner.isNotEmpty()) currentBody.add(IndexedLine(header.lineNumber, inner))
                        branches.add(currentCond to currentBody)
                        return branches to true
                    } else if (rest.isNotEmpty()) {
                        currentBody.add(IndexedLine(header.lineNumber, rest))
                    }
                }
                var depth = 1
                while (index < blockLines.size) {
                    val item = blockLines[index++]
                    val t = item.text.trim()
                    if (depth == 1 && (t.equals("then", ignoreCase = true))) continue
                    if (t.matches(Regex("""^if\b.*""", RegexOption.IGNORE_CASE)) && !t.contains("; fi", true)) {
                        depth++
                        currentBody.add(IndexedLine(item.lineNumber, t))
                        continue
                    }
                    if (t == "fi" || t.startsWith("fi ", true) || t.endsWith("; fi", true)) {
                        if (t.endsWith("; fi", true)) {
                            val beforeFi = t.dropLast(4).trim()
                            if (beforeFi.isNotEmpty()) currentBody.add(IndexedLine(item.lineNumber, beforeFi))
                        }
                        if (--depth == 0) {
                            branches.add(currentCond to currentBody)
                            return branches to true
                        }
                        currentBody.add(IndexedLine(item.lineNumber, t))
                        continue
                    }
                    if (depth == 1 && t.matches(Regex("""^elif\s+.*""", RegexOption.IGNORE_CASE))) {
                        branches.add(currentCond to currentBody)
                        currentCond = t.replaceFirst(Regex("""^elif\s+""", RegexOption.IGNORE_CASE), "")
                        currentBody = mutableListOf()
                        continue
                    }
                    if (depth == 1 && t.equals("else", ignoreCase = true)) {
                        branches.add(currentCond to currentBody)
                        currentCond = null
                        currentBody = mutableListOf()
                        continue
                    }
                    currentBody.add(IndexedLine(item.lineNumber, t))
                }
                branches.add(currentCond to currentBody)
                return branches to false
            }

            while (index < blockLines.size) {
                val item = blockLines[index++]
                val line = item.text.trim()
                val control = line.trimStart('@').trim()

                // A function body only runs when it is called; calls to writing functions are reported below.
                val function = functionAt(texts, index - 1)
                if (function != null) {
                    if (!function.closed && containsFastbootWrite(blockLines.drop(index))) {
                        blockingIssues.add("Line ${item.lineNumber}: function '${function.name}' is not closed; fastboot commands after it are not in the plan")
                    }
                    index = function.end
                    continue
                }
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("::") ||
                    line.startsWith("rem ", true) || line.equals("rem", true) ||
                    line.startsWith("@rem", true) || line.startsWith("//")
                ) {
                    continue
                }

                // Source-order variable assignment (including reassignments)
                val assignMatch = assignment.matchEntire(control)
                if (assignMatch != null) {
                    val varName = assignMatch.groupValues[1]
                    val rawVal = assignMatch.groupValues[2].trim().trim('"', '\'')
                    val resolvedVal = substituteVars(rawVal)
                    val isBatchSet = control.startsWith("set ", true)
                    if (resolvedVal.isNotBlank() && !resolvedVal.startsWith('!') && !resolvedVal.startsWith('%') &&
                        !reference.containsMatchIn(resolvedVal) && !resolvedVal.contains("$(")
                    ) {
                        variables[varName] = resolvedVal
                        if (isBatchSet) variables[varName.uppercase()] = resolvedVal
                    } else {
                        variables.remove(varName)
                        if (isBatchSet) variables.remove(varName.uppercase())
                    }
                    continue
                }

                // Dynamic for /f loops are never executed
                if (dynamicLoop.matches(control)) {
                    if (control.endsWith('(')) readBody(")")
                    continue
                }

                // Batch `if ... (` block (with optional `) else (`)
                val batchIfMatch = batchIfBlockStart.matchEntire(control)
                if (batchIfMatch != null) {
                    val negated = Regex("""^if\s+not\b""", RegexOption.IGNORE_CASE).containsMatchIn(control)
                    val condExpr = batchIfMatch.groupValues[1].trim()
                    val trueBody = mutableListOf<IndexedLine>()
                    var elseBody: List<IndexedLine> = emptyList()
                    var closed = false
                    var depth = 1
                    while (index < blockLines.size) {
                        val bItem = blockLines[index++]
                        val bLine = bItem.text.trim()
                        if (depth == 1 && batchElseStart.matches(bLine)) {
                            elseBody = readBody(")")
                            closed = true
                            break
                        }
                        if (bLine == ")") {
                            if (--depth == 0) {
                                closed = true
                                if (index < blockLines.size && batchElseStart.matches(blockLines[index].text.trim())) {
                                    index++
                                    elseBody = readBody(")")
                                }
                                break
                            }
                        } else if (bLine.endsWith('(')) {
                            depth++
                        }
                        trueBody.add(IndexedLine(bItem.lineNumber, bLine))
                    }
                    if (!closed && trueBody.isNotEmpty() && containsFastbootWrite(trueBody)) {
                        blockingIssues.add("Line ${item.lineNumber}: Unclosed conditional block contains fastboot commands")
                        continue
                    }
                    val staticCond = evalStaticEquality(condExpr, negated)
                    when (staticCond) {
                        true -> processBlock(trueBody)
                        false -> if (elseBody.isNotEmpty()) processBlock(elseBody)
                        null -> {
                            val combined = trueBody + elseBody
                            forgetAssigned(combined)
                            if (containsFastbootWrite(combined)) {
                                blockingIssues.add("Line ${item.lineNumber}: Unsupported conditional block contains fastboot commands")
                            }
                        }
                    }
                    continue
                }

                // `case` arms are picked at run time, so their writes cannot be planned (G-20).
                if (caseStart.containsMatchIn(control)) {
                    val body = if (control.endsWith("esac")) listOf(item) else readCaseBody()
                    forgetAssigned(body.flatMap { entry ->
                        entry.text.substringAfter(')').split(';').map { IndexedLine(entry.lineNumber, it) }
                    })
                    if (containsFastbootWrite(body)) {
                        blockingIssues.add("Line ${item.lineNumber}: 'case' block contains fastboot commands; the script decides at run time which ones run")
                    }
                    continue
                }

                // Batch single-line `if ... <cmd>`
                if (control.startsWith("if ", true) && !SHELL_IF.containsMatchIn(control) &&
                    !(index < blockLines.size && blockLines[index].text.trim().equals("then", true))
                ) {
                    val negated = Regex("""^if\s+not\b""", RegexOption.IGNORE_CASE).containsMatchIn(control)
                    val afterIf = control.replaceFirst(Regex("""^if\s+(?:not\s+)?""", RegexOption.IGNORE_CASE), "").trim()
                    val condAndCmd = Regex("""^("[^"]*"\s*(?:==|equ|neq|gtr|geq|lss|leq)\s*"[^"]*"|\S+\s*(?:==|equ|neq)\s*\S+|\S+\s+(?:gtr|geq|lss|leq)\s+\S+)\s+(.+)$""", RegexOption.IGNORE_CASE)
                        .matchEntire(afterIf)
                    if (condAndCmd != null) {
                        val staticCond = evalStaticEquality(condAndCmd.groupValues[1], negated)
                        val cmdLine = IndexedLine(item.lineNumber, condAndCmd.groupValues[2].trim())
                        when (staticCond) {
                            true -> processBlock(listOf(cmdLine))
                            false -> Unit
                            null -> {
                                forgetAssigned(listOf(cmdLine))
                                if (containsFastbootWrite(listOf(cmdLine))) {
                                    blockingIssues.add("Line ${item.lineNumber}: Unsupported conditional fastboot command")
                                }
                            }
                        }
                    } else if (containsFastbootWrite(listOf(item))) {
                        blockingIssues.add("Line ${item.lineNumber}: Unsupported conditional fastboot command")
                    }
                    continue
                }

                // Bash `if ...` block
                if (bashIfStart.matches(control)) {
                    val (branches, closed) = readBashIfBlock(item)
                    if (!closed) {
                        blockingIssues.add("Line ${item.lineNumber}: Unclosed conditional block")
                        continue
                    }
                    var matchedBranch = false
                    var unsupported = false
                    for ((cond, body) in branches) {
                        val staticCond = cond?.let { evalStaticEquality(it, negated = false) }
                        if (unsupported) {
                            // An earlier branch may or may not have run, so no later branch can be chosen either.
                            if (staticCond != false && containsFastbootWrite(body)) {
                                blockingIssues.add("Line ${item.lineNumber}: Unsupported conditional branch contains fastboot commands")
                            }
                            forgetAssigned(body)
                        } else if (cond == null) {
                            if (!matchedBranch) {
                                processBlock(body)
                                matchedBranch = true
                            }
                        } else if (staticCond == null) {
                            if (!matchedBranch) {
                                unsupported = true
                                if (containsFastbootWrite(body)) {
                                    blockingIssues.add("Line ${item.lineNumber}: Unsupported conditional branch contains fastboot commands")
                                }
                                forgetAssigned(body)
                            }
                        } else if (staticCond && !matchedBranch) {
                            processBlock(body)
                            matchedBranch = true
                        }
                    }
                    continue
                }

                // Loops
                val bash = bashLoop.matchEntire(control)
                val batch = batchLoop.matchEntire(control)
                val loop = bash ?: batch
                if (loop == null) {
                    transformLine(item.lineNumber, line, variables)?.let { expanded.add(it) }
                    continue
                }
                val (variable, values, tail) = loop.destructured
                val body = when {
                    batch != null && tail == "(" -> readBody(")")
                    bash != null && bashEnd.containsMatchIn(tail) -> tail.replace(bashEnd, "").split(';')
                        .map { IndexedLine(item.lineNumber, it) }
                    bash != null && tail.isBlank() -> readBody("done")
                    else -> listOf(IndexedLine(item.lineNumber, tail))
                }
                // NOTE: Nested or conditional blocks are unsupported. Never lift their commands into the outer plan.
                if (body.any {
                        val bt = it.text.trim()
                        bt == ")" || bt == "done" || bt.endsWith('(') || bt.startsWith("for ", true) || bt.startsWith("if ", true)
                    }
                ) {
                    if (containsFastbootWrite(body)) {
                        blockingIssues.add("Line ${item.lineNumber}: Unsupported nested control block contains fastboot commands")
                    }
                    continue
                }
                val rawItems = substituteVars(values).trim().trim('"', '\'').split(separator).filter { it.isNotBlank() }
                val items = rawItems.filter { it.matches(Regex("""[A-Za-z0-9_.-]+""")) }
                // A list that is dynamic ($(cat x), *.img, an unresolved variable) is only partly known: dropping the rest
                // silently would flash a subset of the ROM and call it the whole plan (audit B7).
                if ((items.size != rawItems.size || values.contains("$(") || values.contains('`') || values.contains('*')) &&
                    containsFastbootWrite(body)
                ) {
                    blockingIssues.add("Line ${item.lineNumber}: Loop list '${values.trim()}' cannot be fully expanded; its fastboot commands are not in the plan")
                }
                for (loopVal in items) {
                    for (instruction in body) {
                        val instText = if (batch != null) {
                            instruction.text.replace("%%$variable", loopVal, ignoreCase = true)
                        } else {
                            instruction.text
                        }
                        val localMap = if (batch != null) variables else variables + (variable to loopVal)
                        transformLine(instruction.lineNumber, instText, localMap)?.let { expanded.add(it) }
                    }
                }
            }
        }

        val indexedInput = lines.mapIndexed { idx, s -> IndexedLine(idx + 1, s) }
        processBlock(indexedInput)
        for (entry in expanded) {
            val name = callables.calledBy(entry.text) ?: continue
            blockingIssues.add("Line ${entry.lineNumber}: '$name' runs fastboot commands that are NOT in the plan")
        }
        findSkippingGotos(lines, blockingIssues)
        return expanded
    }

    fun parseCommandLine(
        rawLine: String,
        id: Int,
        sourceLine: Int = 0,
        blockingIssues: MutableList<String>? = null
    ): FlashTask? {
        val (cleanLine, prefixed) = cleanCommand(rawLine) ?: return null
        return tokenizeAndBuildTask(id, cleanLine, prefixed, sourceLine, blockingIssues)
    }

    /** The fastboot arguments of a script line, and whether it started with a fastboot binary. Null for non-commands. */
    private fun cleanCommand(rawLine: String): Pair<String, Boolean>? {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return null

        // Strip comments
        if (trimmed.startsWith("#") ||
            trimmed.startsWith("::") ||
            trimmed.startsWith("rem", ignoreCase = true) ||
            trimmed.startsWith("@rem", ignoreCase = true) ||
            trimmed.startsWith("//")) {
            return null
        }

        // Strip shell noise, driver checks, pauses, pings, terminal echo
        val lower = trimmed.lowercase()
        if (lower.startsWith("@echo") ||
            lower.startsWith("echo.") ||
            lower.startsWith("echo ") ||
            lower == "echo" ||
            lower == "pause" ||
            lower.startsWith("pause ") ||
            lower == "cls" ||
            lower == "clear" ||
            lower.startsWith("title ") ||
            lower.startsWith("color ") ||
            lower.startsWith("pnputil") ||
            lower.startsWith("ping ") ||
            lower.startsWith("timeout ") ||
            lower.startsWith("sleep ") ||
            lower.startsWith("if ") ||
            lower.startsWith("goto ") ||
            lower.startsWith(":") ||
            lower.startsWith("exit") ||
            lower.startsWith("set ") ||
            lower.startsWith("setlocal") ||
            lower.startsWith("endlocal") ||
            lower.startsWith("cd ") ||
            lower.startsWith("path ") ||
            lower.startsWith("pkg ") ||
            lower.startsWith("apt ") ||
            lower.startsWith("git ") ||
            lower.startsWith("chmod ") ||
            (lower.startsWith("termux-") && !lower.startsWith("termux-fastboot")) ||
            lower.startsWith("read ") ||
            lower.startsWith("cat ") ||
            lower.startsWith("setupenvironment") ||
            lower.startsWith("updateprogress") ||
            lower.startsWith("checkdevice") ||
            lower.contains("fastboot devices") ||
            lower.contains("getvar max-download-size")) {
            return null
        }

        // Clean redirection and pipelines: e.g. >> log.txt 2>&1, | while ..., &
        var cleanLine = trimmed.replace("%~dp0", "", ignoreCase = true)
            .replace("`dirname $0`/", "")
            .replace("$(dirname $0)/", "")
            .replace("$(dirname \"$0\")/", "")
        cleanLine = cleanLine.replace(Regex("""\s*\d*>>?\s*(&\d+|"[^"]*"|'[^']*'|[^\s&|]+)"""), " ")
        val pipeIdx = cleanLine.indexOf('|')
        if (pipeIdx >= 0) {
            cleanLine = cleanLine.substring(0, pipeIdx)
        }
        val bgIdx = cleanLine.indexOf('&')
        if (bgIdx >= 0 && !cleanLine.contains("2>&1")) {
            cleanLine = cleanLine.substring(0, bgIdx)
        }
        cleanLine = cleanLine.trim()

        if (cleanLine.startsWith("@")) {
            cleanLine = cleanLine.substring(1).trim()
        }

        if ("%%" in cleanLine) return null
        val binary = Regex("""^("[^"]+"|'[^']+'|\S+)""").find(cleanLine)?.value ?: return null
        val token = binary.trim('"', '\'')
        val wrappers = setOf("%FASTBOOT%", "!FB!", "%FB%", "\$FASTBOOT_CMD", "\$FASTBOOT", "\$FB")
        val prefixed = token.contains("fastboot", true) || wrappers.any { it.equals(token, true) }
        if (prefixed) cleanLine = cleanLine.drop(binary.length).trim()
        return cleanLine to prefixed
    }

    private fun tokenizeAndBuildTask(
        id: Int,
        cmdLine: String,
        prefixed: Boolean,
        sourceLine: Int = 0,
        blockingIssues: MutableList<String>? = null
    ): FlashTask? {
        val allTokens = tokenize(cmdLine)
        if (allTokens.isEmpty()) return null

        var disableVerity = false
        var disableVerification = false
        var slot: String? = null

        // Find the action verb index
        var verbIndex = -1
        var verb = ""

        for (i in allTokens.indices) {
            val t = allTokens[i].lowercase()
            if (t in FASTBOOT_VERBS || t.startsWith("--set-active=")) {
                verbIndex = i
                verb = if (t.startsWith("--set-active=")) "--set-active" else t
                break
            }
        }

        if (verbIndex == -1 || (!prefixed && verbIndex != 0)) {
            return null
        }

        // Process options/flags anywhere before or after the verb
        val remainingArgs = mutableListOf<String>()
        var i = 0
        while (i < allTokens.size) {
            if (i == verbIndex) {
                val tokAtVerb = allTokens[i]
                if (tokAtVerb.startsWith("--set-active=", ignoreCase = true)) {
                    slot = tokAtVerb.substringAfter("=").trim()
                }
                i++
                continue
            }
            val tok = allTokens[i]
            when {
                tok == "--disable-verity" -> disableVerity = true
                tok == "--disable-verification" -> disableVerification = true
                tok.startsWith("--set-active=") -> {
                    slot = tok.removePrefix("--set-active=").trim()
                }
                tok.startsWith("--slot=") -> {
                    slot = tok.removePrefix("--slot=").trim()
                }
                tok == "--slot" && i + 1 < allTokens.size -> {
                    slot = allTokens[i + 1].trim()
                    i++
                }
                tok == "-s" && i + 1 < allTokens.size -> {
                    i++ // Skip serial argument
                }
                tok == "-S" && i + 1 < allTokens.size -> {
                    i++ // Skip max sparse size argument (e.g. -S 512M)
                }
                tok == "$*" || tok == "%*" || tok == "%1" || tok == "%2" || tok == "-u" || tok == "--skip-secondary" -> {
                    // Ignore shell/batch argument pass-throughs
                }
                else -> {
                    remainingArgs.add(tok)
                }
            }
            i++
        }

        val rawCommandLine = if (verb == "--set-active" && slot != null) "fastboot --set-active=$slot"
            else (listOf("fastboot", verb) + remainingArgs).joinToString(" ")
        // `--slot=%X%` / `--set-active=$X` with an unresolved variable must not become the literal slot "%X%" (audit B15).
        if (slot != null && Regex("""[!%$]""").containsMatchIn(slot!!)) {
            if (sourceLine > 0) blockingIssues?.add("Line $sourceLine: Unresolved variable in slot: ${slot}")
            return null
        }
        if (remainingArgs.any { Regex("""[!%$]""").containsMatchIn(it) }) {
            if (sourceLine > 0) {
                blockingIssues?.add("Line $sourceLine: Unresolved variable in command: $rawCommandLine")
            }
            return null
        }

        val built = when (verb) {
            "flash" -> {
                if (remainingArgs.isNotEmpty()) {
                    val partition = remainingArgs[0]
                    val fileToken = if (remainingArgs.size > 1) remainingArgs[1] else ""
                    val cleanFileName = extractFileName(fileToken)
                    FlashTask(
                        id = id,
                        type = TaskType.FLASH,
                        rawCommandLine = rawCommandLine,
                        partition = partition,
                        fileName = cleanFileName,
                        slot = slot,
                        disableVerity = disableVerity,
                        disableVerification = disableVerification
                    )
                } else null
            }

            "erase" -> {
                val partition = if (remainingArgs.isNotEmpty()) remainingArgs[0] else ""
                FlashTask(
                    id = id,
                    type = TaskType.ERASE,
                    rawCommandLine = rawCommandLine,
                    partition = partition
                )
            }

            "wipe-super" -> {
                val superFile = if (remainingArgs.isNotEmpty()) extractFileName(remainingArgs[0]) else "super_empty.img"
                FlashTask(
                    id = id,
                    type = TaskType.FLASH,
                    rawCommandLine = rawCommandLine,
                    partition = "super",
                    fileName = superFile
                )
            }

            "-w" -> {
                FlashTask(
                    id = id,
                    type = TaskType.WIPE,
                    rawCommandLine = rawCommandLine
                )
            }

            "reboot" -> {
                val target = if (remainingArgs.isNotEmpty()) remainingArgs[0].lowercase() else ""
                when (target) {
                    "edl" -> FlashTask(id, TaskType.RAW, rawCommandLine, partition = "reboot-edl")
                    "fastboot", "fastbootd" -> FlashTask(
                        id = id,
                        type = TaskType.REBOOT_FASTBOOT,
                        rawCommandLine = rawCommandLine
                    )
                    "bootloader" -> FlashTask(
                        id = id,
                        type = TaskType.REBOOT_BOOTLOADER,
                        rawCommandLine = rawCommandLine
                    )
                    "recovery" -> FlashTask(
                        id = id,
                        type = TaskType.REBOOT_RECOVERY,
                        rawCommandLine = rawCommandLine
                    )
                    else -> FlashTask(
                        id = id,
                        type = TaskType.REBOOT,
                        rawCommandLine = rawCommandLine
                    )
                }
            }

            "reboot-fastboot" -> FlashTask(
                id = id,
                type = TaskType.REBOOT_FASTBOOT,
                rawCommandLine = rawCommandLine
            )

            "reboot-bootloader" -> FlashTask(
                id = id,
                type = TaskType.REBOOT_BOOTLOADER,
                rawCommandLine = rawCommandLine
            )

            "reboot-recovery" -> FlashTask(
                id = id,
                type = TaskType.REBOOT_RECOVERY,
                rawCommandLine = rawCommandLine
            )

            "set_active", "--set-active" -> {
                val targetSlot = if (remainingArgs.isNotEmpty()) remainingArgs[0] else slot ?: "a"
                FlashTask(
                    id = id,
                    type = TaskType.SET_ACTIVE,
                    rawCommandLine = rawCommandLine,
                    slot = targetSlot
                )
            }

            "delete-logical-partition" -> {
                val partition = if (remainingArgs.isNotEmpty()) remainingArgs[0] else ""
                FlashTask(
                    id = id,
                    type = TaskType.DELETE_LOGICAL,
                    rawCommandLine = rawCommandLine,
                    partition = partition
                )
            }

            "create-logical-partition" -> {
                val partition = if (remainingArgs.isNotEmpty()) remainingArgs[0] else ""
                val size = if (remainingArgs.size > 1) remainingArgs[1] else ""
                FlashTask(
                    id = id,
                    type = TaskType.CREATE_LOGICAL,
                    rawCommandLine = rawCommandLine,
                    partition = partition,
                    extraArgs = listOf(size)
                )
            }

            "resize-logical-partition" -> {
                val partition = if (remainingArgs.isNotEmpty()) remainingArgs[0] else ""
                val size = if (remainingArgs.size > 1) remainingArgs[1] else ""
                FlashTask(
                    id = id,
                    type = TaskType.RESIZE_LOGICAL,
                    rawCommandLine = rawCommandLine,
                    partition = partition,
                    extraArgs = listOf(size)
                )
            }

            "snapshot-update" -> FlashTask(
                id = id,
                type = TaskType.RAW,
                rawCommandLine = rawCommandLine,
                partition = "snapshot-update",
                extraArgs = remainingArgs.toList()
            )

            "oem", "flashing", "format", "reboot-edl" -> FlashTask(
                id = id,
                type = TaskType.RAW,
                rawCommandLine = rawCommandLine,
                partition = verb,
                extraArgs = remainingArgs.toList()
            )

            else -> null
        }
        return built?.copy(sourceLine = sourceLine)
    }

    private fun classifyPhases(tasks: List<FlashTask>) {
        val rebootIndex = tasks.indexOfFirst { it.type == TaskType.REBOOT_FASTBOOT }

        for (i in tasks.indices) {
            val t = tasks[i]
            when {
                t.type == TaskType.REBOOT_FASTBOOT -> {
                    t.phase = FlashingPhase.FASTBOOTD_TRANSITION
                }
                t.type == TaskType.REBOOT ||
                (t.type == TaskType.REBOOT_BOOTLOADER && i == tasks.lastIndex) ||
                t.type == TaskType.WIPE ||
                (t.type == TaskType.ERASE && (t.partition.contains("userdata") || t.partition.contains("metadata"))) -> {
                    t.phase = FlashingPhase.FINALIZATION
                }
                t.type in setOf(TaskType.DELETE_LOGICAL, TaskType.CREATE_LOGICAL, TaskType.RESIZE_LOGICAL, TaskType.SET_ACTIVE) -> {
                    t.phase = FlashingPhase.LOGICAL_DYNAMIC
                }
                t.type == TaskType.FLASH -> {
                    if (rebootIndex >= 0) {
                        t.phase = if (i < rebootIndex) FlashingPhase.FIRMWARE_BOOTLOADER else FlashingPhase.LOGICAL_DYNAMIC
                    } else {
                        t.phase = if (isKnownLogicalName(t.partition)) FlashingPhase.LOGICAL_DYNAMIC else FlashingPhase.FIRMWARE_BOOTLOADER
                    }
                }
                else -> {
                    t.phase = if (rebootIndex in 0..i) FlashingPhase.LOGICAL_DYNAMIC else FlashingPhase.FIRMWARE_BOOTLOADER
                }
            }
        }
    }

    fun analyzeScript(tasks: List<FlashTask>, fileMap: Map<String, *>): ScriptAnalysis {
        val firmware = mutableListOf<FlashTask>()
        var rebootTask: FlashTask? = null
        val logical = mutableListOf<FlashTask>()
        val final = mutableListOf<FlashTask>()

        var totalPartitions = 0
        var presentCount = 0

        for (task in tasks) {
            if (task.type == TaskType.FLASH) {
                totalPartitions++
                // The same lookup the executor uses, so "present" here means it will be found when flashing (G-08).
                val exists = task.fileUri != null ||
                    imageCandidateKeys(task.fileName, task.partition).any { fileMap.containsKey(it) }
                task.isFilePresent = exists
                if (exists) presentCount++
            }

            when (task.phase) {
                FlashingPhase.FIRMWARE_BOOTLOADER -> firmware.add(task)
                FlashingPhase.FASTBOOTD_TRANSITION -> rebootTask = task
                FlashingPhase.LOGICAL_DYNAMIC -> logical.add(task)
                FlashingPhase.FINALIZATION -> final.add(task)
            }
        }

        return ScriptAnalysis(
            tasks = tasks,
            firmwareTasks = firmware,
            rebootTransitionTask = rebootTask,
            logicalTasks = logical,
            finalTasks = final,
            totalPartitionsCount = totalPartitions,
            presentPartitionsCount = presentCount,
            uniquePartitionsCount = countUniquePartitions(tasks)
        )
    }

    private fun extractFileName(pathToken: String): String {
        var clean = pathToken.trim().removeSurrounding("\"").removeSurrounding("'")
        clean = clean.replace("%~dp0", "")
        clean = clean.replace("%CD%\\", "")
        clean = clean.replace("%CD%/", "")
        clean = clean.replace("\\", "/")
        val lastSlash = clean.lastIndexOf('/')
        return if (lastSlash >= 0) {
            clean.substring(lastSlash + 1)
        } else {
            clean
        }
    }

    private fun tokenize(line: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inQuote = false
        var quoteChar = ' '

        for (i in line.indices) {
            val c = line[i]
            when {
                (c == '"' || c == '\'') && !inQuote -> {
                    inQuote = true
                    quoteChar = c
                }
                c == quoteChar && inQuote -> {
                    inQuote = false
                }
                c.isWhitespace() && !inQuote -> {
                    if (current.isNotEmpty()) {
                        result.add(current.toString())
                        current.clear()
                    }
                }
                else -> {
                    current.append(c)
                }
            }
        }

        if (current.isNotEmpty()) {
            result.add(current.toString())
        }

        return result
    }
}
