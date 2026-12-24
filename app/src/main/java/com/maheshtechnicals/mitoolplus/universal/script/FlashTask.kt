/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.script

import android.net.Uri
import com.maheshtechnicals.mitoolplus.universal.fastboot.CommandPolicy

enum class TaskType {
    FLASH,
    ERASE,
    REBOOT,
    REBOOT_FASTBOOT,
    REBOOT_BOOTLOADER,
    REBOOT_RECOVERY,
    SET_ACTIVE,
    DELETE_LOGICAL,
    CREATE_LOGICAL,
    RESIZE_LOGICAL,
    WIPE,
    GETVAR,
    RAW
}

enum class TaskStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    SKIPPED
}

enum class FlashingPhase {
    FIRMWARE_BOOTLOADER,
    FASTBOOTD_TRANSITION,
    LOGICAL_DYNAMIC,
    FINALIZATION
}

data class FlashTask(
    val id: Int,
    val type: TaskType,
    val rawCommandLine: String,
    val partition: String = "",
    val fileName: String = "",
    val fileUri: Uri? = null,
    val fileSize: Long = 0L,
    val slot: String? = null, // "a", "b", or null
    val disableVerity: Boolean = false,
    val disableVerification: Boolean = false,
    val extraArgs: List<String> = emptyList(),
    val resizeForNextImage: Boolean = false,

    // Classified Phase
    var phase: FlashingPhase = FlashingPhase.FIRMWARE_BOOTLOADER,

    // Dynamic runtime state
    var status: TaskStatus = TaskStatus.PENDING,
    var isFilePresent: Boolean = false,
    var progressBytes: Long = 0L,
    var progressPercent: Int = 0,
    var errorMessage: String? = null,
    var durationMs: Long = 0L,
    val sourceLine: Int = 0
) {
    val isDestructive: Boolean
        get() = CommandPolicy.isDestructive(rawCommandLine) || CommandPolicy.isDestructive(
            when (type) {
                TaskType.FLASH -> if (FlashScriptParser.isWipeSuperTask(this)) "wipe-super" else "flash $partition"
                TaskType.ERASE -> "erase $partition"
                TaskType.WIPE -> "-w"
                TaskType.DELETE_LOGICAL -> "delete-logical-partition $partition"
                TaskType.CREATE_LOGICAL -> "create-logical-partition $partition"
                TaskType.RESIZE_LOGICAL -> "resize-logical-partition $partition"
                else -> ""
            }
        )

    /** This step writing another file: the shown command follows, so a review never names the old one (G-01). */
    fun withImage(fileName: String, uri: Uri?, size: Long): FlashTask {
        val verb = if (FlashScriptParser.isWipeSuperTask(this)) "fastboot wipe-super" else "fastboot flash $partition"
        return copy(rawCommandLine = "$verb $fileName", fileName = fileName, fileUri = uri, fileSize = size, isFilePresent = true)
    }

    val displayName: String
        get() = when (type) {
            TaskType.FLASH -> "Flash $partition ($fileName)" +
                (if (disableVerity) " - dm-verity off" else "") + (if (disableVerification) " - verification off" else "")
            TaskType.ERASE -> "Erase $partition"
            TaskType.REBOOT -> "Reboot to System"
            TaskType.REBOOT_FASTBOOT -> "Reboot to Fastbootd"
            TaskType.REBOOT_BOOTLOADER -> "Reboot to Bootloader"
            TaskType.REBOOT_RECOVERY -> "Reboot to Recovery"
            TaskType.SET_ACTIVE -> "Set Active Slot: $slot"
            TaskType.DELETE_LOGICAL -> "Delete Logical: $partition"
            TaskType.CREATE_LOGICAL -> "Create Logical: $partition"
            TaskType.RESIZE_LOGICAL -> "Resize Logical: $partition"
            TaskType.WIPE -> "Wipe Data (-w)"
            TaskType.GETVAR -> "Query: $partition"
            TaskType.RAW -> "Execute: $rawCommandLine"
        }

    val isRebootTask: Boolean
        get() = type in setOf(
            TaskType.REBOOT,
            TaskType.REBOOT_FASTBOOT,
            TaskType.REBOOT_BOOTLOADER,
            TaskType.REBOOT_RECOVERY
        )
}

data class ScriptAnalysis(
    val tasks: List<FlashTask>,
    val firmwareTasks: List<FlashTask>,
    val rebootTransitionTask: FlashTask?,
    val logicalTasks: List<FlashTask>,
    val finalTasks: List<FlashTask>,
    val totalPartitionsCount: Int,
    val presentPartitionsCount: Int,
    val uniquePartitionsCount: Int = totalPartitionsCount
)

internal fun buildPostFlashRebootTask(id: Int, target: String): FlashTask {
    val (type, command) = when (target) {
        "bootloader" -> TaskType.REBOOT_BOOTLOADER to "fastboot reboot bootloader"
        "recovery" -> TaskType.REBOOT_RECOVERY to "fastboot reboot recovery"
        else -> TaskType.REBOOT to "fastboot reboot"
    }
    return FlashTask(id, type, command, phase = FlashingPhase.FINALIZATION)
}

internal data class ConfirmedFlashStep(
    val id: Int,
    val type: TaskType,
    val command: String,
    val target: String,
    val image: String,
    val imageUri: Uri?,
    val imageSize: Long,
    val arguments: List<String>,
    val resizeForNextImage: Boolean,
    // A confirmation covers what the step does to verified boot and which slot it targets (audit B21).
    val slot: String? = null,
    val disableVerity: Boolean = false,
    val disableVerification: Boolean = false
)

internal fun FlashTask.confirmationKey() =
    ConfirmedFlashStep(
        id, type, rawCommandLine, partition, fileName, fileUri, fileSize, extraArgs.toList(), resizeForNextImage,
        // The slot matters for steps that write or switch a slot; a resize step is identified by its partition name alone.
        slot.takeIf { type == TaskType.FLASH || type == TaskType.SET_ACTIVE }, disableVerity, disableVerification
    )

private val validPartition = Regex("[a-z0-9_.-]+")

internal fun partitionSlot(name: String): String? = when {
    name.endsWith("_a", ignoreCase = true) -> "a"
    name.endsWith("_b", ignoreCase = true) -> "b"
    else -> null
}

internal fun imageResizeTarget(flash: FlashTask, currentPlanSlot: String? = null): String? {
    val partition = flash.partition.lowercase()
    if (flash.type != TaskType.FLASH || flash.fileName.isBlank() ||
        !partition.matches(validPartition) || !FlashExecutor.isLogicalPartitionTarget(partition) ||
        CommandPolicy.stripSlot(partition) == "super" || FlashScriptParser.isWipeSuperTask(flash)
    ) return null

    // The image and explicit CLI slot have to agree with the destination. Only an unsuffixed
    // target can inherit an earlier set_active from the same reviewed plan.
    val explicitTargetSlot = partitionSlot(partition)
    val flagSlot = flash.slot?.lowercase()
    if (flagSlot != null && flagSlot != "a" && flagSlot != "b") return null
    val imageSlot = partitionSlot(flash.fileName.substringBeforeLast('.'))
    val slot = explicitTargetSlot ?: flagSlot ?: currentPlanSlot?.takeIf { it == "a" || it == "b" } ?: imageSlot
    if ((flagSlot != null && flagSlot != slot) || (imageSlot != null && imageSlot != slot)) return null
    return if (explicitTargetSlot == null && slot != null) "${partition}_$slot" else partition
}

internal fun reviewedImageResize(
    flash: FlashTask,
    resizeSize: Long,
    currentPlanSlot: String? = null
): Pair<FlashTask, FlashTask>? {
    if (flash.fileSize <= 0L || resizeSize <= 0L) return null
    val target = imageResizeTarget(flash, currentPlanSlot) ?: return null
    val slot = partitionSlot(target)
    val command = "resize-logical-partition:$target:$resizeSize"
    val resize = FlashTask(
        id = 0,
        type = TaskType.RESIZE_LOGICAL,
        rawCommandLine = command,
        partition = target,
        fileName = flash.fileName,
        fileUri = flash.fileUri,
        fileSize = flash.fileSize,
        slot = slot,
        extraArgs = listOf(resizeSize.toString()),
        resizeForNextImage = true,
        phase = FlashingPhase.LOGICAL_DYNAMIC
    )
    return resize to flash.copy(
        rawCommandLine = "fastboot flash $target ${flash.fileName}",
        partition = target,
        slot = slot,
        phase = FlashingPhase.LOGICAL_DYNAMIC
    )
}


internal fun List<FlashTask>.requiresRomAcknowledgement(): Boolean =
    any { it.isDestructive && !it.resizeForNextImage }
