package com.maheshtechnicals.mitoolplus.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

data class RecoveryRomInspection(
    val isValidZip: Boolean,
    val entryCount: Int,
    val hasPayloadBin: Boolean,
    val hasUpdaterScript: Boolean,
    val preDevice: String = "",
    val otaType: String = "",
    val buildId: String = "",
    val summary: String
) {
    val metadataSummary: String
        get() = buildList {
            if (preDevice.isNotBlank()) add("Device: $preDevice")
            if (otaType.isNotBlank()) add("Type: $otaType")
            if (buildId.isNotBlank()) add(buildId.take(40))
        }.joinToString(" • ")
}

/**
 * Inspects local Xiaomi Recovery / OTA (.zip) archives and parses `META-INF/com/android/metadata`
 * before Mi-Assistant sideloading.
 */
object RecoveryRomInspector {

    fun inspect(inputStream: InputStream): RecoveryRomInspection {
        var count = 0
        var hasPayload = false
        var hasUpdater = false
        var metadataText = ""

        ZipInputStream(inputStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                count++
                when {
                    entry.name == "payload.bin" -> hasPayload = true
                    entry.name.endsWith("updater-script") || entry.name.endsWith("update-binary") -> hasUpdater = true
                    entry.name.equals("META-INF/com/android/metadata", ignoreCase = true) &&
                        entry.size in -1..65_536L -> {
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        var total = 0
                        while (total < 65_536) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                        metadataText = out.toString(Charsets.UTF_8.name())
                    }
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

        // Any other ZIP (a Fastboot ROM, a wrapper around a .tgz) cannot be sideloaded.
        if (!hasPayload && !hasUpdater) {
            return RecoveryRomInspection(
                isValidZip = false,
                entryCount = count,
                hasPayloadBin = false,
                hasUpdaterScript = false,
                summary = "Not a Recovery ROM: the ZIP has no payload.bin or updater-script."
            )
        }

        val kv = parseMetadata(metadataText)
        val typeLabel = if (hasPayload) "A/B payload.bin OTA" else "Xiaomi Recovery OTA"
        return RecoveryRomInspection(
            isValidZip = true,
            entryCount = count,
            hasPayloadBin = hasPayload,
            hasUpdaterScript = hasUpdater,
            preDevice = kv["pre-device"].orEmpty(),
            otaType = kv["ota-type"].orEmpty(),
            buildId = kv["post-build-incremental"] ?: kv["post-build"].orEmpty(),
            summary = "Verified $typeLabel ($count entries)"
        )
    }

    private fun parseMetadata(text: String): Map<String, String> {
        if (text.isBlank()) return emptyMap()
        val map = linkedMapOf<String, String>()
        text.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq > 0) {
                map[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
        }
        return map
    }
}
