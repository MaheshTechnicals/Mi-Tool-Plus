/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.script

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.maheshtechnicals.mitoolplus.universal.fastboot.*
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import com.maheshtechnicals.mitoolplus.universal.script.FlashFailureDiagnostic.Kind
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

enum class FlashExecutionState {
    IDLE,
    RUNNING,
    WAITING_FOR_RECONNECT,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class FlashFailureDiagnostic(
    val kind: Kind,
    val title: String,
    val explanation: String,
    val canSwitchFastbootd: Boolean = false
) {
    enum class Kind { DISCONNECTED, NO_SPACE, PARTITION_NOT_FOUND, LOCKED, ERROR }
}

data class ExecutionProgress(
    val currentStep: Int = 0,
    val totalSteps: Int = 0,
    val currentTaskName: String = "",
    val stepPercent: Int = 0,
    val overallPercent: Int = 0,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val transferSpeedMbPerSec: Double = 0.0,
    val state: FlashExecutionState = FlashExecutionState.IDLE,
    val statusMessage: String = "Ready",
    /** Pause was asked for; the run is only PAUSED once the current step has finished (G-18). */
    val pauseRequested: Boolean = false
)

class FlashExecutor internal constructor(
    private val context: Context?,
    private val connectedDevice: () -> FastbootDevice?,
    private val currentMode: () -> FastbootMode,
    private val deviceInfo: () -> DeviceInfo?,
    private val reconnect: suspend (FastbootMode, (String) -> Unit) -> FastbootDevice?,
    private val writeLog: (String) -> Unit = {},
    private val exactImageSource: ((FlashTask) -> ResolvedSource?)? = null
) {
    constructor(context: Context, usbManager: FastbootUsbManager) : this(
        context, { usbManager.deviceFlow.value }, { usbManager.modeFlow.value },
        { usbManager.deviceInfoFlow.value },
        { mode, status -> usbManager.waitForReconnection(expectedMode = mode, onStatusUpdate = status) },
        UniLogger::log
    )


    internal data class ResolvedSource(
        val sizeBytes: Long,
        val openStream: () -> InputStream?
    )

    private val _progressFlow = MutableStateFlow(ExecutionProgress())
    val progressFlow: StateFlow<ExecutionProgress> = _progressFlow.asStateFlow()

    private val _lastFailureDiagnostic = MutableStateFlow<FlashFailureDiagnostic?>(null)
    val lastFailureDiagnostic = _lastFailureDiagnostic.asStateFlow()

    private val _logFlow = MutableStateFlow<List<String>>(emptyList())
    val logFlow: StateFlow<List<String>> = _logFlow.asStateFlow()

    private val logLock = Any()
    private var executionJob: Job? = null
    @Volatile private var isPaused = false
    @Volatile private var isCancelled = false

    companion object {
        private const val MAX_LOG_LINES = 5000
        private const val PROGRESS_EMIT_INTERVAL_MS = 65L
        fun isLogicalPartitionTarget(target: String): Boolean = FlashScriptParser.isKnownLogicalName(target)

        private val PARTITION_NAME = Regex("[A-Za-z0-9_.-]+|partition:[0-9]+")

        /** A name the bootloader accepts. `partition:0` is how Qualcomm and Xiaomi scripts address the GPT (G-09). */
        internal fun isValidPartitionName(name: String): Boolean = name.matches(PARTITION_NAME)

        internal fun isBenignMissingPartition(message: String): Boolean {
            val text = message.lowercase()
            return listOf("not found", "does not exist", "no such", "unknown partition", "failed to find")
                .any(text::contains)
        }

        /**
         * The line sent for a script step the app has no task type for. `format` is a PC-side command, so it becomes the
         * erase the phone understands; `oem` arguments go out exactly as written (G-17).
         */
        internal fun rawWireCommand(rawCommandLine: String): String {
            val line = rawCommandLine.trim()
            val args = if (line.startsWith("fastboot ", ignoreCase = true)) line.substring("fastboot ".length).trim() else line
            val words = args.split(Regex("\\s+"))
            val verb = words.first().lowercase()
            return when {
                verb == "oem" -> "oem " + args.substring(verb.length).trim()
                verb == "flashing" -> words.joinToString(" ").lowercase()
                verb == "snapshot-update" -> words.joinToString(":").lowercase()
                verb == "reboot" -> words.joinToString("-").lowercase()
                verb == "format" || verb.startsWith("format:") -> {
                    val target = words.drop(1).firstOrNull { !it.startsWith("-") }
                    requireNotNull(target) { "'$args' names no partition" }
                    "erase:$target"
                }
                else -> args
            }
        }

        private val USB_FAILURES = listOf(
            "disconnect", "usb ", "timed out", "timeout", "failed streaming", "failed writing", "out of sync"
        )
        private val LOCK_FAILURES = Regex("""\b(?:lock|locked|unlock|unlocked)\b|not allowed""")

        internal fun diagnoseFailure(message: String, inBootloader: Boolean): FlashFailureDiagnostic {
            val text = message.lowercase()
            return when {
                // Checked first: a cable problem in the middle of a transfer is not a partition or lock problem (G-33).
                USB_FAILURES.any { it in text } ->
                    FlashFailureDiagnostic(Kind.DISCONNECTED, "USB connection problem", message)
                "no space" in text || "not enough space" in text || "not enough super space" in text ->
                    FlashFailureDiagnostic(Kind.NO_SPACE, "Not enough logical partition space",
                        "For a custom ROM, attach the matching super_empty.img and review the resulting plan. No partitions were deleted automatically.")
                "not found" in text || "does not exist" in text || "is logical" in text || "fastbootd" in text ->
                    FlashFailureDiagnostic(Kind.PARTITION_NOT_FOUND, "Logical partition unavailable", message, inBootloader)
                LOCK_FAILURES.containsMatchIn(text) ->
                    FlashFailureDiagnostic(Kind.LOCKED, "Fastboot operation blocked", message)
                else -> FlashFailureDiagnostic(Kind.ERROR, "Flashing stopped", message)
            }
        }

        fun requiresFastbootd(tasks: List<FlashTask>): Boolean = tasks.any {
            it.type == TaskType.REBOOT_FASTBOOT ||
                (it.phase == FlashingPhase.LOGICAL_DYNAMIC && it.type != TaskType.SET_ACTIVE) ||
                it.type == TaskType.DELETE_LOGICAL ||
                it.type == TaskType.CREATE_LOGICAL ||
                it.type == TaskType.RESIZE_LOGICAL ||
                (it.type == TaskType.FLASH && isLogicalPartitionTarget(it.partition))
        }

        /**
         * Legacy devices (physical system/vendor, no super partition) have no fastbootd.
         * Their logical-looking partitions are flashed directly from the bootloader.
         */
        fun applyLegacyBootloaderLayout(tasks: List<FlashTask>) {
            for (task in tasks) {
                if (task.phase == FlashingPhase.LOGICAL_DYNAMIC) {
                    task.phase = FlashingPhase.FIRMWARE_BOOTLOADER
                }
            }
        }
    }

    private val fileResolverMap = ConcurrentHashMap<String, Uri>()

    /** The unpacked archive of the ROM that is loaded now; null for folder and file loads (G-10). */
    @Volatile var extractedImageDir: File? = null

    val isExecuting: Boolean get() = executionJob?.isActive == true

    fun setFileMap(map: Map<String, Uri>) {
        fileResolverMap.clear()
        fileResolverMap.putAll(map)
    }

    fun addLog(message: String) {
        val clean = message
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return
        writeLog(clean)
        synchronized(logLock) {
            val current = _logFlow.value
            if (current.lastOrNull() == clean) return
            val trimmed = if (current.size >= MAX_LOG_LINES) current.drop(current.size - (MAX_LOG_LINES - 1)) else current
            _logFlow.value = trimmed + clean
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            _logFlow.value = emptyList()
        }
    }

    fun resetProgress() {
        val currentState = _progressFlow.value.state
        if (currentState != FlashExecutionState.RUNNING &&
            currentState != FlashExecutionState.WAITING_FOR_RECONNECT &&
            currentState != FlashExecutionState.PAUSED) {
            _progressFlow.value = ExecutionProgress()
            _lastFailureDiagnostic.value = null
        }
    }

    fun cancel() {
        // A cancel that arrives when nothing runs (stale notification, double tap) must not overwrite a finished result.
        val st = _progressFlow.value.state
        if (st == FlashExecutionState.COMPLETED || st == FlashExecutionState.FAILED ||
            st == FlashExecutionState.CANCELLED || st == FlashExecutionState.IDLE
        ) return
        isCancelled = true
        executionJob?.cancel()
        _progressFlow.update { current -> current.copy(
            state = FlashExecutionState.CANCELLED,
            statusMessage = "Flash cancelled",
            pauseRequested = false
        ) }
        addLog("✗ Flash cancelled")
    }

    fun pause() {
        isPaused = true
        // Pause takes effect between steps: the image that is being written finishes first (audit B20). The state only
        // becomes PAUSED once the run really waits, so a reconnect message cannot lose the request (G-18).
        _progressFlow.update { current -> current.copy(
            pauseRequested = true,
            statusMessage = "Pausing - the current step finishes first"
        ) }
        addLog("Pause requested: the current step finishes first")
    }

    fun resume() {
        isPaused = false
        _progressFlow.update { current -> current.copy(
            pauseRequested = false,
            state = if (current.state == FlashExecutionState.PAUSED) FlashExecutionState.RUNNING else current.state,
            statusMessage = "Resuming..."
        ) }
        addLog("Flashing resumed")
    }

    internal fun executeTasks(
        tasks: List<FlashTask>,
        scope: CoroutineScope,
        confirmedSteps: Set<ConfirmedFlashStep> = emptySet(),
        onComplete: (Boolean) -> Unit = {}
    ) {
        if (tasks.isEmpty()) {
            addLog("No tasks queued")
            onComplete(false)
            return
        }
        if (executionJob?.isActive == true) {
            onComplete(false)
            return
        }

        isCancelled = false
        isPaused = false
        _lastFailureDiagnostic.value = null
        // Running from this moment, so Cancel also works while the phone is being checked (G-13).
        _progressFlow.value = ExecutionProgress(
            totalSteps = tasks.size, state = FlashExecutionState.RUNNING, statusMessage = "Checking the plan..."
        )

        executionJob = scope.launch(Dispatchers.IO) {
            val initialDevice = connectedDevice()
            val initialMode = currentMode()
            if (initialDevice == null || !initialDevice.isConnected || !initialMode.isBootloaderOrFastbootd) {
                _lastFailureDiagnostic.value = diagnoseFailure("Device disconnected", false)
                addLog("✗ Bootloader or Fastbootd not detected")
                _progressFlow.update { current -> current.copy(
                    state = FlashExecutionState.FAILED,
                    statusMessage = "Bootloader or Fastbootd required"
                ) }
                onComplete(false)
                return@launch
            }
            var activeDevice: FastbootDevice = initialDevice

            val hasBootloaderPhaseFlash = tasks.any {
                it.phase == FlashingPhase.FIRMWARE_BOOTLOADER && it.type == TaskType.FLASH
            }
            val expectedDeviceSerial = (deviceInfo()?.serialNumber ?: activeDevice.serialNumber)
                .trim()
                .takeIf { !ReconnectIdentityMatcher.isPlaceholderSerial(it) }

            fun checkSameDevice(candidate: FastbootDevice) {
                val candSerial = candidate.serialNumber.trim()
                    .takeIf { !ReconnectIdentityMatcher.isPlaceholderSerial(it) }
                if (expectedDeviceSerial != null) {
                    check(candSerial != null && candSerial.equals(expectedDeviceSerial, ignoreCase = true)) {
                        "Reconnected device mismatch (expected $expectedDeviceSerial, got ${candSerial ?: "unknown"})"
                    }
                }
            }

            if (initialMode == FastbootMode.FASTBOOTD && hasBootloaderPhaseFlash) {
                addLog("Rebooting Fastbootd -> Bootloader...")
                _progressFlow.update { current -> current.copy(
                    state = FlashExecutionState.WAITING_FOR_RECONNECT,
                    statusMessage = "Switching to Bootloader..."
                ) }
                val reboot = activeDevice.reboot("bootloader")
                if (!reboot.isSuccess) {
                    val message = reboot.payload.ifBlank { "Could not reboot to Bootloader" }
                    _lastFailureDiagnostic.value = diagnoseFailure(message, false)
                    _progressFlow.update { current -> current.copy(state = FlashExecutionState.FAILED, statusMessage = message) }
                    onComplete(false)
                    return@launch
                }
                val blDev = reconnect(
                    FastbootMode.BOOTLOADER,
                    { status ->
                        _progressFlow.update { current -> current.copy(statusMessage = status) }
                    }
                )
                if (blDev == null) {
                    _lastFailureDiagnostic.value = diagnoseFailure("Device disconnected during Bootloader reconnect", false)
                    addLog("✗ Bootloader reconnect timed out")
                    _progressFlow.update { current -> current.copy(
                        state = FlashExecutionState.FAILED,
                        statusMessage = "Bootloader reconnect failed"
                    ) }
                    onComplete(false)
                    return@launch
                }
                try {
                    checkSameDevice(blDev)
                } catch (e: IllegalStateException) {
                    val message = e.message ?: "Bootloader reconnect device mismatch"
                    _lastFailureDiagnostic.value = diagnoseFailure(message, false)
                    addLog("✗ $message")
                    _progressFlow.update { current -> current.copy(
                        state = FlashExecutionState.FAILED,
                        statusMessage = message
                    ) }
                    onComplete(false)
                    return@launch
                }
                activeDevice = blDev
                addLog("✓ Connected to Bootloader")
            }

            var liveSlotCache: String? = deviceInfo()?.currentSlot
                ?.takeIf { it.equals("a", true) || it.equals("b", true) }
                ?.lowercase()

            val flashCount = FlashScriptParser.countUniquePartitions(tasks).takeIf { it > 0 } ?: tasks.size
            addLog("Flashing $flashCount partitions...")

            // Legacy devices keep system/vendor as physical partitions and have no fastbootd.
            // Detect that early so we never send "reboot fastboot" (which lands in recovery on
            // those bootloaders) and flash their partitions directly from the bootloader.
            val fastbootdSupported = if (!requiresFastbootd(tasks) ||
                activeDevice.currentMode == FastbootMode.FASTBOOTD
            ) {
                true
            } else {
                val detected = FastbootCapabilities.supportsDynamicPartitions(activeDevice)
                if (detected == false) {
                    addLog("Legacy partition layout detected — flashing in bootloader (no fastbootd)")
                    applyLegacyBootloaderLayout(tasks)
                }
                detected != false
            }

            // Preflight: no name the bootloader would reject may be found after the first write (G-09).
            val namedSteps = setOf(TaskType.FLASH, TaskType.ERASE, TaskType.DELETE_LOGICAL, TaskType.CREATE_LOGICAL, TaskType.RESIZE_LOGICAL)
            val badName = tasks.firstOrNull {
                it.type in namedSteps && !(it.partition.isBlank() && it.fileName.startsWith("preloader", ignoreCase = true)) &&
                    !isValidPartitionName(it.partition)
            }
            if (badName != null) {
                val err = "Invalid partition: ${badName.partition.ifBlank { "(none)" }}. Nothing was written."
                badName.status = TaskStatus.FAILED
                badName.errorMessage = err
                addLog("✗ $err")
                _lastFailureDiagnostic.value = FlashFailureDiagnostic(Kind.ERROR, "Invalid partition name", err)
                _progressFlow.update { current -> current.copy(state = FlashExecutionState.FAILED, statusMessage = err) }
                onComplete(false)
                return@launch
            }

            // Preflight: verify every FLASH task has compatible slot naming and a resolvable image before any write.
            for (task in tasks) {
                if (task.type != TaskType.FLASH) continue
                val isWipeSuper = FlashScriptParser.isWipeSuperTask(task)
                if (isWipeSuper && !fastbootdSupported) continue
                val targetSlot = partitionSlot(task.partition) ?: task.slot?.lowercase()?.takeIf { it == "a" || it == "b" }
                val fileSlot = partitionSlot(task.fileName.substringBeforeLast('.'))
                if (targetSlot != null && fileSlot != null && targetSlot != fileSlot) {
                    val err = "Slot mismatch: ${task.fileName} cannot flash ${task.partition}"
                    task.status = TaskStatus.FAILED
                    task.errorMessage = err
                    addLog("✗ $err")
                    _lastFailureDiagnostic.value = FlashFailureDiagnostic(Kind.ERROR, "Slot mismatch", err)
                    _progressFlow.update { current -> current.copy(
                        state = FlashExecutionState.FAILED,
                        statusMessage = err
                    ) }
                    onComplete(false)
                    return@launch
                }
                if (exactImageSource == null) {
                    val isPreloader = task.partition.startsWith("preloader", ignoreCase = true) ||
                        task.fileName.startsWith("preloader", ignoreCase = true)
                    val initialTarget = if (isPreloader && task.partition.isBlank()) "preloader_a" else task.partition
                    val resolved = resolveFileSource(task.fileName, initialTarget, task.fileUri)
                        ?: resolveFileSource(task.fileName, task.partition, task.fileUri)
                    if (resolved == null) {
                        val err = "Missing image: ${task.fileName}"
                        task.status = TaskStatus.FAILED
                        task.errorMessage = err
                        addLog("✗ $err")
                        _lastFailureDiagnostic.value = FlashFailureDiagnostic(Kind.ERROR, "Missing image", err)
                        _progressFlow.update { current -> current.copy(
                            state = FlashExecutionState.FAILED,
                            statusMessage = err
                        ) }
                        onComplete(false)
                        return@launch
                    }
                }
            }

            // Device-level preflight (audit B3/B5): whatever the phone can tell us is checked before the first write, not at
            // the step that needs it - that step can be AFTER wipe-super already ran.
            val planError: String? = run {
                val writes = setOf(TaskType.FLASH, TaskType.ERASE, TaskType.WIPE, TaskType.DELETE_LOGICAL, TaskType.CREATE_LOGICAL, TaskType.RESIZE_LOGICAL)
                // A phone that reports no current slot may have no A/B slots at all; then `boot_a` and friends do not exist.
                if (deviceInfo() != null && liveSlotCache == null) {
                    val suffixed = tasks.filter { it.type in writes && partitionSlot(it.partition) != null }.map { it.partition }
                    if (suffixed.isNotEmpty() && activeDevice.getVariable("has-slot:boot").equals("no", true)) {
                        val wrong = suffixed.firstOrNull {
                            !activeDevice.getVariable("has-slot:${it.dropLast(2)}").equals("yes", true)
                        }
                        if (wrong != null) return@run "This phone has no A/B slots, but the plan writes $wrong. Nothing was written."
                    }
                }
                // Resize steps that only come after something was written (otherwise their own check is early enough).
                for ((i, task) in tasks.withIndex()) {
                    if (!task.resizeForNextImage || tasks.subList(0, i).none { it.type in writes }) continue
                    val name = task.partition
                    if (partitionSlot(name) == null && activeDevice.getVariable("has-slot:$name").equals("yes", true)) {
                        return@run "Choose an explicit slot for $name (for example ${name}_a or ${name}_b) and review the plan again. Nothing was written."
                    }
                    val next = tasks.getOrNull(i + 1) ?: continue
                    val size = task.extraArgs.singleOrNull()?.toLongOrNull() ?: continue
                    val problem = runCatching { exactResizeImage(next, size) }.exceptionOrNull()
                    if (problem != null) return@run "${problem.message} Nothing was written."
                }
                null
            }
            if (planError != null) {
                addLog("✗ $planError")
                _lastFailureDiagnostic.value = FlashFailureDiagnostic(Kind.ERROR, "Plan not valid for this phone", planError)
                _progressFlow.update { current -> current.copy(state = FlashExecutionState.FAILED, statusMessage = planError) }
                onComplete(false)
                return@launch
            }

            // The executor keeps its own state on the reviewed tasks; start every run from a clean slate (audit B20).
            tasks.forEach { it.status = TaskStatus.PENDING; it.errorMessage = null; it.progressBytes = 0L; it.progressPercent = 0 }

            _progressFlow.value = ExecutionProgress(
                currentStep = 0,
                totalSteps = tasks.size,
                state = FlashExecutionState.RUNNING,
                statusMessage = "Starting flash...",
                pauseRequested = isPaused
            )

            var success = true
            var lastFailureText: String? = null
            fun checkConfirmation(task: FlashTask, command: String = task.rawCommandLine) {
                if (task.isDestructive || CommandPolicy.isDestructive(command)) {
                    check(task.confirmationKey() in confirmedSteps) { "Review and confirm: $command" }
                }
            }

            suspend fun enterFastbootd(device: FastbootDevice): FastbootDevice {
                val response = device.reboot("fastboot")
                check(response.isSuccess) { response.payload.ifBlank { "Could not reboot to FastbootD" } }
                _progressFlow.update { current -> current.copy(
                    state = FlashExecutionState.WAITING_FOR_RECONNECT, statusMessage = "Waiting for FastbootD…"
                ) }
                val reconnected = reconnect(FastbootMode.FASTBOOTD) {
                    _progressFlow.update { current -> current.copy(statusMessage = it) }
                }
                check(reconnected?.currentMode == FastbootMode.FASTBOOTD && reconnected.isConnected) {
                    "Timed out waiting for Fastbootd"
                }
                checkSameDevice(reconnected)
                _progressFlow.update { current -> current.copy(state = FlashExecutionState.RUNNING) }
                return reconnected
            }

            for (index in tasks.indices) {
                if (isCancelled) {
                    addLog("✗ Flash cancelled")
                    success = false
                    break
                }

                if (isPaused && !isCancelled) {
                    _progressFlow.update { current -> current.copy(state = FlashExecutionState.PAUSED, statusMessage = "Paused") }
                    while (isPaused && !isCancelled) delay(250)
                }
                if (isCancelled) {
                    success = false
                    break
                }

                val task = tasks[index]
                task.status = TaskStatus.RUNNING

                val stepNum = index + 1
                val baseOverallPercent = ((index * 100) / tasks.size).coerceIn(0, 99)

                _progressFlow.update { current -> current.copy(
                    currentStep = stepNum,
                    totalSteps = tasks.size,
                    currentTaskName = task.displayName,
                    stepPercent = 0,
                    overallPercent = baseOverallPercent,
                    transferSpeedMbPerSec = 0.0,
                    state = FlashExecutionState.RUNNING,
                    statusMessage = "${task.displayName} ($stepNum/${tasks.size})"
                ) }

                val startTime = System.currentTimeMillis()

                try {
                    checkConfirmation(task)
                    when (task.type) {
                        TaskType.FLASH -> {
                            if (!activeDevice.isConnected) {
                                task.status = TaskStatus.FAILED
                                task.errorMessage = "Device disconnected"
                                addLog("✗ Fastboot device disconnected")
                                success = false
                                break
                            }

                            val isPreloader = task.partition.startsWith("preloader", ignoreCase = true) ||
                                              task.fileName.startsWith("preloader", ignoreCase = true)
                            val isSuperWipe = FlashScriptParser.isWipeSuperTask(task)

                            var initialTarget = if (isPreloader && task.partition.isBlank()) "preloader_a" else task.partition
                            require(isValidPartitionName(initialTarget)) { "Invalid partition: $initialTarget" }

                            val followsImageResize = tasks.getOrNull(index - 1)?.resizeForNextImage == true
                            val source = if (followsImageResize) {
                                exactResizeImage(task, tasks[index - 1].extraArgs.single().toLong())
                            } else {
                                resolveFileSource(task.fileName, initialTarget, task.fileUri)
                                    ?: resolveFileSource(task.fileName, task.partition, task.fileUri)
                            }
                            if (source == null) {
                                task.status = TaskStatus.FAILED
                                val err = "Missing image: ${task.fileName}"
                                task.errorMessage = err
                                addLog("✗ Missing image: ${task.fileName}")
                                success = false
                                break
                            }

                            if (isSuperWipe) {
                                if (!fastbootdSupported) {
                                    task.status = TaskStatus.SKIPPED
                                    task.errorMessage = "No super partition on this device"
                                    addLog("Skipping super wipe (legacy partition layout)")
                                    continue
                                }
                                // update-super only exists in fastbootd (G-22).
                                if (activeDevice.currentMode != FastbootMode.FASTBOOTD) activeDevice = enterFastbootd(activeDevice)
                                addLog("Wiping super partition...")
                                _progressFlow.update { current -> current.copy(
                                    statusMessage = "Wiping super partition..."
                                ) }

                                val superStream = source.openStream()
                                if (superStream == null) {
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = "Cannot open super_empty stream"
                                    addLog("✗ Failed opening super_empty.img")
                                    success = false
                                    break
                                }

                                var lastSuperEmitMs = 0L
                                val dlResp = superStream.use { stream ->
                                    activeDevice.downloadData(
                                        stream = stream,
                                        totalBytes = source.sizeBytes,
                                        progressCallback = { sent, total ->
                                            val percent = if (total > 0) ((sent * 100) / total).toInt().coerceIn(0, 100) else 0
                                            val now = System.currentTimeMillis()
                                            if (percent >= 100 || sent >= total || now - lastSuperEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                                lastSuperEmitMs = now
                                                _progressFlow.update { current -> current.copy(
                                                    stepPercent = percent,
                                                    overallPercent = (((index * 100) + percent) / tasks.size).coerceIn(0, 99),
                                                    bytesTransferred = sent,
                                                    totalBytes = total
                                                ) }
                                            }
                                        }
                                    )
                                }

                                if (!dlResp.isSuccess) {
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = "Super upload failed: ${dlResp.payload}"
                                    addLog("✗ Wipe super failed: ${dlResp.payload}")
                                    success = false
                                    break
                                }

                                val wipeInfos = mutableListOf<String>()
                                checkConfirmation(task, "update-super:super:wipe")
                                val wipeResp = activeDevice.sendCommand("update-super:super:wipe") { info ->
                                    if (info.isNotBlank()) wipeInfos.add(info)
                                }

                                check(wipeResp.isSuccess) { wipeResp.payload.ifBlank { wipeInfos.lastOrNull() ?: "Super wipe failed" } }
                                task.status = TaskStatus.COMPLETED
                                addLog("✓ Super partition wiped")
                                delay(120)
                                continue
                            }

                            val isLogicalTarget = task.phase == FlashingPhase.LOGICAL_DYNAMIC ||
                                isLogicalPartitionTarget(initialTarget)
                            // Per AOSP fastboot.cpp: resolve un-suffixed logical partitions to active slot in fastbootd
                            if (!followsImageResize && isLogicalTarget && partitionSlot(initialTarget) == null) {
                                val hasSlot = activeDevice.getVariable("has-slot:$initialTarget")?.equals("yes", ignoreCase = true) == true
                                if (hasSlot) {
                                    val resolvedSlot = liveSlotCache
                                        ?: activeDevice.getVariable("current-slot")?.lowercase()?.takeIf { it == "a" || it == "b" }
                                        ?: "a"
                                    liveSlotCache = resolvedSlot
                                    initialTarget = "${initialTarget}_$resolvedSlot"
                                }
                            }

                            val isLogical = fastbootdSupported && isLogicalTarget
                            if (isLogical && activeDevice.currentMode != FastbootMode.FASTBOOTD &&
                                isLogicalPartitionTarget(initialTarget) && initialTarget != "super"
                            ) activeDevice = enterFastbootd(activeDevice)

                            checkConfirmation(task, "flash:$initialTarget")
                            addLog("Flashing $initialTarget...")

                            var lastBytes = 0L
                            var lastTime = System.currentTimeMillis()
                            var lastProgressEmitMs = 0L
                            var currentSpeed = 0.0
                            val flashInfos = mutableListOf<String>()

                            val effectiveOpenStream = FlashScriptParser.wrapStreamWithAvbPatch(
                                openStream = source.openStream,
                                disableVerity = task.disableVerity,
                                disableVerification = task.disableVerification
                            )

                            var resp = activeDevice.flashPartitionChunked(
                                partition = initialTarget,
                                totalBytes = source.sizeBytes,
                                openStream = effectiveOpenStream,
                                progressCallback = { sent, total ->
                                    val now = System.currentTimeMillis()
                                    val elapsedSec = (now - lastTime) / 1000.0
                                    if (elapsedSec >= 0.4) {
                                        val bytesDelta = sent - lastBytes
                                        if (bytesDelta >= 0) {
                                            currentSpeed = (bytesDelta / (1024.0 * 1024.0)) / elapsedSec
                                        }
                                        lastBytes = sent
                                        lastTime = now
                                    }

                                    val percent = if (total > 0) ((sent * 100) / total).toInt().coerceIn(0, 100) else 0
                                    if (percent >= 100 || sent >= total || now - lastProgressEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                        lastProgressEmitMs = now
                                        _progressFlow.update { current -> current.copy(
                                            stepPercent = percent,
                                            overallPercent = (((index * 100) + percent) / tasks.size).coerceIn(0, 99),
                                            bytesTransferred = sent,
                                            totalBytes = total,
                                            transferSpeedMbPerSec = currentSpeed
                                        ) }
                                    }
                                },
                                infoCallback = { info ->
                                    if (info.isNotBlank()) flashInfos.add(info.trim())
                                }
                            )

                            // A missing partition is reported as it is. Trying other names (preloader1, preloader_raw...) would write
                            // to partitions the user never reviewed - the classic way to brick an MTK phone (audit B8).

                            // Preserve the original no-space error.
                            val noSpaceFailure = !resp.isSuccess && isLogical && (
                                resp.payload.contains("no space", ignoreCase = true) ||
                                resp.payload.contains("not enough space", ignoreCase = true)
                            )
                            if (noSpaceFailure) {
                                // Never widen the scope as a retry: no deletion, no resize (audit F04).
                                addLog("✗ Not enough super space for $initialTarget. Nothing else was deleted or resized.")
                            }

                            // Auto-retry once on a transient USB error,
                            // but NEVER blindly retry permanent protocol FAIL (e.g. Lock State, Invalid size).
                            val shouldRetry = !resp.isSuccess && !isPreloader && (
                                // A timeout may hide a committed write, and "no space" needs a layout change that was never
                                // reviewed: neither is retried blindly (audit F04/U07).
                                (!noSpaceFailure && resp.type == ResponseType.ERROR)
                            )
                            if (shouldRetry) {
                                val errDetail = resp.payload.ifBlank { resp.type.name }
                                addLog("Retrying $initialTarget ($errDetail)...")
                                delay(400)
                                var lastRetryEmitMs = 0L
                                resp = activeDevice.flashPartitionChunked(
                                    partition = initialTarget,
                                    totalBytes = source.sizeBytes,
                                    openStream = effectiveOpenStream,
                                    progressCallback = { sent, total ->
                                        val percent = if (total > 0) ((sent * 100) / total).toInt().coerceIn(0, 100) else 0
                                        val now = System.currentTimeMillis()
                                        if (percent >= 100 || sent >= total || now - lastRetryEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                            lastRetryEmitMs = now
                                            _progressFlow.update { current -> current.copy(
                                                stepPercent = percent,
                                                overallPercent = (((index * 100) + percent) / tasks.size).coerceIn(0, 99),
                                                bytesTransferred = sent,
                                                totalBytes = total
                                            ) }
                                        }
                                    },
                                    infoCallback = { info ->
                                        if (info.isNotBlank()) flashInfos.add(info.trim())
                                    }
                                )
                            }

                            if (!resp.isSuccess) {
                                if (isPreloader) {
                                    val payloadLower = resp.payload.lowercase()
                                    val isNotExist = payloadLower.contains("does not exist") ||
                                            payloadLower.contains("not found") ||
                                            payloadLower.contains("no such partition") ||
                                            payloadLower.contains("cannot determine") ||
                                            payloadLower.contains("partition table does not exist") ||
                                            payloadLower.contains("not supported")

                                    if (isNotExist) {
                                        task.status = TaskStatus.SKIPPED
                                        task.errorMessage = "Safe skip: ${resp.payload}"
                                        addLog("Skipping $initialTarget (not in GPT)")
                                        delay(80)
                                    } else {
                                        task.status = TaskStatus.FAILED
                                        task.errorMessage = resp.payload
                                        addLog("✗ Failed $initialTarget: ${resp.payload}")
                                        success = false
                                        break
                                    }
                                } else {
                                    val detail = resp.payload.ifBlank { flashInfos.lastOrNull() ?: resp.type.name }
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = detail
                                    addLog("✗ Failed $initialTarget: $detail")
                                    success = false
                                    break
                                }
                            } else {
                                task.status = TaskStatus.COMPLETED
                                addLog("✓ Flashed $initialTarget")
                                val settleDelay = if (source.sizeBytes >= 32 * 1024 * 1024L) 100L else 30L
                                delay(settleDelay)
                            }
                        }

                        TaskType.ERASE -> {
                            require(isValidPartitionName(task.partition)) { "Invalid partition: ${task.partition}" }
                            checkConfirmation(task, "erase:${task.partition}")
                            addLog("Erasing ${task.partition}...")
                            val resp = activeDevice.erasePartition(task.partition)
                            if (!resp.isSuccess) {
                                task.status = TaskStatus.FAILED
                                task.errorMessage = resp.payload
                                addLog("✗ Erase failed ${task.partition}: ${resp.payload}")
                                success = false
                                break
                            } else {
                                task.status = TaskStatus.COMPLETED
                                addLog("✓ Erased ${task.partition}")
                            }
                        }

                        TaskType.SET_ACTIVE -> {
                            val slot = task.slot ?: "a"
                            val resp = activeDevice.setActiveSlot(slot)
                            check(resp.isSuccess) { resp.payload.ifBlank { "Could not set active slot" } }
                            task.status = TaskStatus.COMPLETED
                            liveSlotCache = slot.removePrefix("_").lowercase()
                            addLog("✓ Active slot: ${slot.uppercase()}")
                            delay(80)
                        }

                        TaskType.REBOOT_FASTBOOT -> {
                            if (!fastbootdSupported) {
                                task.status = TaskStatus.SKIPPED
                                addLog("Skipping Fastbootd reboot (device already in bootloader)")
                            } else {
                                addLog("Rebooting to Fastbootd...")
                                checkedReboot(activeDevice, "fastboot")

                                _progressFlow.update { current -> current.copy(
                                    state = FlashExecutionState.WAITING_FOR_RECONNECT,
                                    statusMessage = "Waiting for Fastbootd..."
                                ) }

                                val reconnectedDevice = reconnect(
                                    FastbootMode.FASTBOOTD,
                                    { status ->
                                        _progressFlow.update { current -> current.copy(statusMessage = status) }
                                    }
                                )

                                if (reconnectedDevice != null) {
                                    checkSameDevice(reconnectedDevice)
                                    val fdInfo = deviceInfo() ?: reconnectedDevice.fetchDeviceInfo()
                                    if (!fdInfo.isVerifiedFastboot || !fdInfo.isUserspace) {
                                        task.status = TaskStatus.FAILED
                                        task.errorMessage = "Device did not enter Fastbootd mode"
                                        addLog("✗ Device did not enter Fastbootd mode")
                                        success = false
                                        break
                                    }
                                    activeDevice = reconnectedDevice
                                    fdInfo.currentSlot.takeIf { it.equals("a", true) || it.equals("b", true) }?.let {
                                        liveSlotCache = it.lowercase()
                                    }
                                    task.status = TaskStatus.COMPLETED
                                    addLog("✓ Connected to Fastbootd")
                                } else {
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = "Timed out waiting for Fastbootd"
                                    addLog("✗ Fastbootd reconnect timed out")
                                    success = false
                                    break
                                }
                            }
                        }

                        TaskType.REBOOT_BOOTLOADER -> {
                            val hasMoreTasksAfter = index < tasks.lastIndex && task.phase != FlashingPhase.FINALIZATION
                            addLog("Rebooting to Bootloader...")
                            checkedReboot(activeDevice, "bootloader")
                            if (!hasMoreTasksAfter) {
                                task.status = TaskStatus.COMPLETED
                            } else {
                                _progressFlow.update { current -> current.copy(
                                    state = FlashExecutionState.WAITING_FOR_RECONNECT,
                                    statusMessage = "Waiting for Bootloader..."
                                ) }

                                val reconnectedDevice = reconnect(
                                    FastbootMode.BOOTLOADER,
                                    { status ->
                                        _progressFlow.update { current -> current.copy(statusMessage = status) }
                                    }
                                )

                                if (reconnectedDevice != null) {
                                    checkSameDevice(reconnectedDevice)
                                    activeDevice = reconnectedDevice
                                    task.status = TaskStatus.COMPLETED
                                    addLog("✓ Connected to Bootloader")
                                } else {
                                    task.status = TaskStatus.FAILED
                                    addLog("✗ Bootloader reconnect timed out")
                                    success = false
                                    break
                                }
                            }
                        }

                        TaskType.REBOOT_RECOVERY -> {
                            addLog("Rebooting to Recovery...")
                            checkedReboot(activeDevice, "recovery")
                            task.status = TaskStatus.COMPLETED
                        }

                        TaskType.REBOOT -> {
                            addLog("Rebooting to System...")
                            checkedReboot(activeDevice, "")
                            task.status = TaskStatus.COMPLETED
                        }

                        TaskType.WIPE -> {
                            addLog("Wiping user data...")
                            for (partition in listOf("userdata", "metadata", "cache")) {
                                checkConfirmation(task, "erase:$partition")
                                val result = activeDevice.erasePartition(partition)
                                // Like `fastboot -w`: only userdata is mandatory; metadata and cache are wiped when the phone has them (audit B19).
                                check(result.isSuccess || (partition != "userdata" && isBenignMissingPartition(result.payload))) {
                                    result.payload.ifBlank { "Could not erase $partition" }
                                }
                            }
                            addLog("✓ User data wiped")
                            task.status = TaskStatus.COMPLETED
                        }

                        TaskType.GETVAR -> {
                            val varVal = activeDevice.getVariable(task.partition)
                            addLog("${task.partition}: $varVal")
                            task.status = TaskStatus.COMPLETED
                        }

                        TaskType.DELETE_LOGICAL, TaskType.CREATE_LOGICAL, TaskType.RESIZE_LOGICAL -> {
                            val operation = when (task.type) {
                                TaskType.DELETE_LOGICAL -> "delete-logical-partition"
                                TaskType.CREATE_LOGICAL -> "create-logical-partition"
                                else -> "resize-logical-partition"
                            }
                            require(task.partition.matches(Regex("[A-Za-z0-9_.-]+"))) { "Invalid logical partition name" }
                            val command = if (task.type == TaskType.DELETE_LOGICAL) "$operation:${task.partition}" else {
                                val value = task.extraArgs.singleOrNull()?.takeIf { it.matches(Regex("[0-9]+")) }?.toLongOrNull()
                                require(value != null && value > 0L) { "${task.displayName} requires an explicit positive size" }
                                "$operation:${task.partition}:$value"
                            }
                            check(fastbootdSupported) { "FastbootD is required for $operation" }
                            if (activeDevice.currentMode != FastbootMode.FASTBOOTD) activeDevice = enterFastbootd(activeDevice)
                            if (task.resizeForNextImage) {
                                val next = tasks.getOrNull(index + 1)
                                val resizeSize = task.extraArgs.single().toLong()
                                val pair = next?.let { reviewedImageResize(it, resizeSize) }
                                check(task.type == TaskType.RESIZE_LOGICAL && next != null && pair != null &&
                                    pair.first.copy(id = task.id).confirmationKey() == task.confirmationKey() &&
                                    next.partition == task.partition && command == task.rawCommandLine
                                ) { "Resize must match the next reviewed image, partition and size" }
                                checkConfirmation(next, "flash:${next.partition}")
                                if (partitionSlot(task.partition) == null) {
                                    check(activeDevice.getVariable("has-slot:${task.partition}").equals("no", true)) {
                                        "Choose an explicit slot for ${task.partition} and review the plan again."
                                    }
                                }
                                val resizedSrc = exactResizeImage(next, resizeSize)
                                val probeHeader = ByteArray(4)
                                val probeRead = resizedSrc.openStream()?.use { st ->
                                    var n = 0
                                    while (n < 4) {
                                        val r = st.read(probeHeader, n, 4 - n)
                                        if (r < 0) break
                                        n += r
                                    }
                                    n
                                } ?: 0
                                val nextIsSparse = probeRead >= 4 && SparseChunkHelper.isSparse(probeHeader)
                                if (!nextIsSparse) {
                                    val queriedLimit = deviceInfo()?.maxDownloadSize?.takeIf { it > 0L }
                                        ?: activeDevice.fetchDeviceInfo().maxDownloadSize
                                    val chunkLimit = SparseChunkHelper.effectiveChunkLimit(queriedLimit)
                                        ?: error("Device reports an unusable max-download-size ($queriedLimit bytes)")
                                    val wireSpan = SparseChunkHelper.rawTransferWireSpan(resizedSrc.sizeBytes, chunkLimit, isSparse = false)
                                    check(wireSpan <= resizeSize) {
                                        "Cannot resize ${task.partition} to $resizeSize bytes: raw ${next.fileName} exceeds download limit ($chunkLimit bytes) and chunked sparse padding ($wireSpan bytes) exceeds the reviewed resize."
                                    }
                                }
                            }
                            checkConfirmation(task, command)
                            val response = activeDevice.sendCommand(command)
                            if (!response.isSuccess && task.type == TaskType.DELETE_LOGICAL &&
                                response.type == ResponseType.FAIL && isBenignMissingPartition(response.payload)
                            ) {
                                addLog("✓ ${task.displayName}: already absent")
                            } else if (!response.isSuccess && task.resizeForNextImage && response.type == ResponseType.FAIL &&
                                !response.payload.contains("space", ignoreCase = true) &&
                                activeDevice.getVariable("is-logical:${task.partition}").equals("no", true)
                            ) {
                                // The partition list is by name; the phone knows better. A physical partition needs no resize (audit B18).
                                addLog("✓ ${task.partition} is not a logical partition on this phone - no resize needed")
                            } else {
                                check(response.isSuccess) { response.payload.ifBlank { "${task.displayName} failed" } }
                                addLog("✓ ${task.displayName}")
                            }
                            task.status = TaskStatus.COMPLETED
                        }

                        TaskType.RAW -> {
                            if (!fastbootdSupported && task.partition == "super" &&
                                CommandPolicy.normalize(task.rawCommandLine) == "snapshot-update cancel"
                            ) {
                                task.status = TaskStatus.SKIPPED
                                continue
                            }
                            val tokens = CommandPolicy.normalize(task.rawCommandLine).split(' ')
                            val command = rawWireCommand(task.rawCommandLine)
                            check(tokens.first() !in setOf("delete-logical-partition", "create-logical-partition", "resize-logical-partition")) {
                                "Logical partition commands must be structured plan steps"
                            }
                            checkConfirmation(task, command)
                            val response = activeDevice.sendCommand(command)
                            if (!response.isSuccess) {
                                lastFailureText = response.payload
                                error(response.payload.ifBlank { "${task.displayName} failed" })
                            }
                            task.status = TaskStatus.COMPLETED
                            addLog("✓ ${task.displayName}")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    task.status = TaskStatus.FAILED
                    task.errorMessage = e.message
                    addLog("✗ Error: ${e.message}")
                    success = false
                    break
                }

                task.durationMs = System.currentTimeMillis() - startTime
            }

            val finalState = when {
                isCancelled -> FlashExecutionState.CANCELLED
                success -> FlashExecutionState.COMPLETED
                else -> FlashExecutionState.FAILED
            }
            val finalMsg = when (finalState) {
                FlashExecutionState.CANCELLED -> "Flash cancelled"
                FlashExecutionState.COMPLETED -> "Flashing completed!"
                else -> lastFailureText?.takeIf { it.isNotBlank() }
                    ?: tasks.firstOrNull { it.status == TaskStatus.FAILED }?.errorMessage
                    ?: "Flashing failed"
            }

            _progressFlow.update { current -> current.copy(
                overallPercent = if (success) 100 else current.overallPercent,
                stepPercent = if (success) 100 else current.stepPercent,
                state = finalState,
                statusMessage = finalMsg,
                pauseRequested = false
            ) }

            if (finalState == FlashExecutionState.FAILED) {
                _lastFailureDiagnostic.value = diagnoseFailure(
                    finalMsg, activeDevice.isConnected && activeDevice.currentMode == FastbootMode.BOOTLOADER
                )
            }
            addLog(if (success) "✓ Flash completed successfully!" else "✗ Flashing stopped due to error")
            onComplete(success && !isCancelled)
        }.also { job ->
            job.invokeOnCompletion { cause ->
                if (cause != null) {
                    // A run that died without reporting (cancelled scope) must not stay "running".
                    _progressFlow.update { current ->
                        if (current.state == FlashExecutionState.COMPLETED || current.state == FlashExecutionState.FAILED) current
                        else current.copy(state = FlashExecutionState.CANCELLED, statusMessage = "Flash cancelled", pauseRequested = false)
                    }
                    onComplete(false)
                }
            }
        }
    }

    private suspend fun checkedReboot(device: FastbootDevice, target: String) {
        val response = device.reboot(target)
        check(response.isSuccess) { response.payload.ifBlank { "Reboot failed" } }
    }

    internal fun exactImageSize(uri: Uri): Long = resolveUriMetadataSize(uri)

    internal data class ImageResizeSize(
        val fileBytes: Long,
        val expandedBytes: Long,
        val resolvedUri: Uri
    )

    internal fun clearStagedResizeFiles() {
        val ctx = context ?: return
        val dir = File(ctx.cacheDir, "uni_staged_resize")
        if (dir.exists()) dir.deleteRecursively()
    }

    /** Deletes size-probe copies no plan refers to any more; each rebuild used to leave another full image behind (audit B17). */
    internal fun pruneStagedResizeFiles(keep: Collection<Uri>) {
        val ctx = context ?: return
        val wanted = keep.mapNotNull { it.path }.toSet()
        File(ctx.cacheDir, "uni_staged_resize").listFiles()?.forEach { if (it.absolutePath !in wanted) it.delete() }
    }

    internal fun readImageResizeSize(uri: Uri): ImageResizeSize {
        val metaSize = exactImageSize(uri)
        if (metaSize > 0L) {
            val source = ResolvedSource(metaSize) { openStreamFromUri(uri) }
            return ImageResizeSize(source.sizeBytes, source.expandedSize(), uri)
        }
        // Fallback for streaming DocumentsProviders where neither statSize nor OpenableColumns.SIZE is known.
        val ctx = context ?: throw IllegalArgumentException("Image size is zero or unavailable")
        val stageDir = File(ctx.cacheDir, "uni_staged_resize").apply { mkdirs() }
        val availBytes = runCatching { android.os.StatFs(stageDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        val maxAllowed = minOf(8L * 1024L * 1024L * 1024L, (availBytes - 64L * 1024L * 1024L).coerceAtLeast(0L))
        require(maxAllowed > 0L) { "Insufficient cache space to verify streaming image size" }
        val stagedFile = File.createTempFile("resize_stage_", ".img", stageDir)
        var stagedOk = false
        try {
            val input = openStreamFromUri(uri) ?: throw IllegalArgumentException("Cannot read selected image")
            var total = 0L
            input.use { stream ->
                stagedFile.outputStream().use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        total += read
                        require(total <= maxAllowed) { "Streaming image exceeds size/storage limit" }
                        out.write(buf, 0, read)
                    }
                }
            }
            require(total > 0L) { "Image size is zero or unavailable" }
            val expanded = stagedFile.inputStream().use { SparseChunkHelper.computeTargetPartitionSize(it, total) }
            stagedOk = true
            return ImageResizeSize(total, expanded, Uri.fromFile(stagedFile))
        } finally {
            if (!stagedOk) stagedFile.delete()
        }
    }

    private fun exactSource(uri: Uri): ResolvedSource =
        ResolvedSource(exactImageSize(uri)) { openStreamFromUri(uri) }

    private fun ResolvedSource.expandedSize(): Long {
        require(sizeBytes > 0) { "Image size is zero or unavailable" }
        val stream = checkNotNull(openStream()) { "Cannot read selected image" }
        return stream.use { SparseChunkHelper.computeTargetPartitionSize(it, sizeBytes) }
    }

    private fun exactResizeImage(task: FlashTask, reviewedSize: Long): ResolvedSource {
        val source = exactImageSource?.invoke(task) ?: task.fileUri?.let(::exactSource)
        checkNotNull(source) { "Cannot read ${task.fileName}" }
        val expandedSize = source.expandedSize()
        check(source.sizeBytes == task.fileSize && expandedSize == reviewedSize) {
            "Image size changed. Reload the image and review the steps again."
        }
        return source
    }

    private fun resolveUriMetadataSize(uri: Uri): Long {
        try {
            if (uri.scheme == "file" && uri.path != null) {
                return File(uri.path!!).takeIf { it.exists() }?.length() ?: 0L
            }
            val pfdSize = requireNotNull(context).contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                pfd.statSize
            } ?: -1L
            if (pfdSize > 0L) return pfdSize

            // Fallback for custom ROM SAF providers that report statSize = -1
            requireNotNull(context).contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        val colSize = cursor.getLong(idx)
                        if (colSize > 0L) return colSize
                    }
                }
            }
        } catch (_: Exception) {}
        return 0L
    }

    private fun openStreamFromUri(uri: Uri): InputStream? {
        return try {
            if (uri.scheme == "file" && uri.path != null) {
                val f = File(uri.path!!)
                if (f.exists()) f.inputStream() else null
            } else {
                requireNotNull(context).contentResolver.openInputStream(uri)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveFileSource(fileName: String, partition: String, fileUri: Uri?): ResolvedSource? {
        val targetSlot = partitionSlot(partition)
        val fileSlot = partitionSlot(fileName.substringBeforeLast('.'))
        if (targetSlot != null && fileSlot != null && targetSlot != fileSlot) return null

        // 1. Direct Uri if provided on task
        // A task that was reviewed with a concrete file never silently falls back to a different one (audit B2).
        if (fileUri != null) {
            val size = resolveUriMetadataSize(fileUri)
            return if (size > 0) ResolvedSource(size) { openStreamFromUri(fileUri) } else null
        }

        // 2. Lookup in fileResolverMap with candidate keys (only same-slot or unslotted shared names)
        for (k in imageCandidateKeys(fileName, partition)) {
            val uri = fileResolverMap[k]
            if (uri != null) {
                val size = resolveUriMetadataSize(uri)
                if (size > 0) {
                    return ResolvedSource(size) { openStreamFromUri(uri) }
                }
            }
        }

        // 3. Search the unpacked archive recursively, only while that archive is the loaded ROM (G-10)
        extractedImageDir?.let { extractedDir ->
            if (extractedDir.exists()) {
                val matchingFile = extractedDir.walkTopDown().firstOrNull { f ->
                    if (!f.isFile || f.length() <= 0L) return@firstOrNull false
                    if (!isSlotCompatible(f.name, targetSlot)) return@firstOrNull false
                    extractedFileMatches(fileName, partition, f.name, targetSlot)
                }
                if (matchingFile != null) {
                    val size = matchingFile.length()
                    return ResolvedSource(size) { matchingFile.inputStream() }
                }
            }
        }

        return null
    }
}

private fun isSlotCompatible(candidateName: String, targetSlot: String?): Boolean {
    if (targetSlot == null) return true
    val candidateSlot = partitionSlot(candidateName.substringBeforeLast('.'))
    return candidateSlot == null || candidateSlot == targetSlot
}

/** The file-map names that can stand for a step's image, best first. The plan's "file present" check uses them too. */
internal fun imageCandidateKeys(fileName: String, partition: String): List<String> {
    val targetSlot = partitionSlot(partition)
    val cleanPart = partition.lowercase().removeSuffix("_a").removeSuffix("_b")
    val cleanFile = fileName.lowercase().removeSuffix(".img").removeSuffix(".bin").removeSuffix(".raw")
    val keys = linkedSetOf(
        fileName,
        fileName.lowercase(),
        "$fileName.img",
        "${fileName.lowercase()}.img",
        cleanFile,
        "$cleanFile.img",
        partition,
        partition.lowercase(),
        "${partition}.img",
        "${partition.lowercase()}.img",
        cleanPart,
        "${cleanPart}.img",
        "${cleanPart}.bin",
        "${cleanPart}.raw"
    )
    if (targetSlot != null) {
        keys.add("${cleanFile}_${targetSlot}.img")
        keys.add("${cleanPart}_${targetSlot}.img")
        keys.add("${partition}_${targetSlot}.img")
    }
    return keys.filter { it.isNotEmpty() && isSlotCompatible(it, targetSlot) }
}

/**
 * Whether [candidateName] (a file in the extracted ROM folder) is the image for [partition]. Exact names only: a prefix
 * match used to let `vendor` take `vendor_boot.img` and `system` take `system_ext.img` (audit B2).
 */
internal fun extractedFileMatches(fileName: String, partition: String, candidateName: String, targetSlot: String?): Boolean {
    val cleanPart = partition.lowercase().removeSuffix("_a").removeSuffix("_b")
    val cleanFile = fileName.lowercase().removeSuffix(".img").removeSuffix(".bin").removeSuffix(".raw")
    val fn = candidateName.lowercase()
    val fnNoExt = candidateName.substringBeforeLast('.', candidateName).lowercase()
    return fn.equals(fileName, ignoreCase = true) ||
        fn.equals("$fileName.img", ignoreCase = true) ||
        (cleanFile.isNotEmpty() && fnNoExt == cleanFile) ||
        fn.equals("$partition.img", ignoreCase = true) ||
        fn.equals("$cleanPart.img", ignoreCase = true) ||
        fn.equals("$cleanPart.bin", ignoreCase = true) ||
        fnNoExt == cleanPart ||
        (targetSlot != null && fnNoExt == "${cleanPart}_$targetSlot")
}
