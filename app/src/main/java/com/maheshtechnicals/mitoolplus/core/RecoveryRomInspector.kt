package com.maheshtechnicals.mitoolplus.core

import java.io.InputStream
import java.util.zip.ZipInputStream

data class RecoveryRomInspection(
    val isValidZip: Boolean,
    val entryCount: Int,
    val hasPayloadBin: Boolean,
    val hasUpdaterScript: Boolean,
    val summary: String
)

/**
 * Inspects local Xiaomi Recovery ROM (.zip) archives to verify package structure before sideloading.
 */
object RecoveryRomInspector {

    fun inspect(inputStream: InputStream): RecoveryRomInspection {
        var count = 0
        var hasPayload = false
        var hasUpdater = false

        ZipInputStream(inputStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                count++
                when {
                    entry.name == "payload.bin" -> hasPayload = true
                    entry.name.endsWith("updater-script") -> hasUpdater = true
                }
                zis.closeEntry()
            }
        }

        if (count == 0) {
            return RecoveryRomInspection(
                isValidZip = false,
                entryCount = 0,
                hasPayloadBin = false,
                hasUpdaterScript = false,
                summary = "File is not a valid Recovery ROM ZIP archive."
            )
        }

        val typeLabel = when {
            hasPayload -> "A/B payload.bin OTA"
            hasUpdater -> "Legacy Recovery OTA"
            else -> "ZIP archive ($count files)"
        }
        return RecoveryRomInspection(
            isValidZip = true,
            entryCount = count,
            hasPayloadBin = hasPayload,
            hasUpdaterScript = hasUpdater,
            summary = "Verified $typeLabel ($count entries)"
        )
    }
}
