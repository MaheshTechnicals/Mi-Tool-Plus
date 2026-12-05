/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.fastboot

import kotlinx.coroutines.CancellationException

object FastbootCapabilities {

    private val SUPER_PARTITION_PROBES = listOf(
        "partition-size:super",
        "partition-type:super"
    )

    private val PHYSICAL_SYSTEM_TYPE_PROBES = listOf(
        "partition-type:system",
        "partition-type:system_a"
    )

    private val PHYSICAL_SYSTEM_SIZE_PROBES = listOf(
        "partition-size:system",
        "partition-size:system_a"
    )

    suspend fun supportsDynamicPartitions(device: FastbootDevice): Boolean? {
        try {
            if (device.currentMode == FastbootMode.FASTBOOTD) return true

            val userspace = device.getVariable("is-userspace")
            if (userspace.equals("yes", ignoreCase = true)) return true

            if (device.getVariable("super-partition-name")?.isNotBlank() == true) return true

            for (probe in SUPER_PARTITION_PROBES) {
                if (device.getVariable(probe)?.isNotBlank() == true) return true
            }

            for (probe in PHYSICAL_SYSTEM_TYPE_PROBES) {
                if (device.getVariable(probe)?.isNotBlank() == true) return false
            }
            for (probe in PHYSICAL_SYSTEM_SIZE_PROBES) {
                if (parsePositiveSize(device.getVariable(probe))) return false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return null
    }

    private fun parsePositiveSize(raw: String?): Boolean {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return false
        val size = if (value.startsWith("0x", ignoreCase = true)) {
            value.substring(2).toLongOrNull(16)
        } else {
            value.toLongOrNull()
        }
        return size != null && size > 0L
    }
}
