package com.maheshtechnicals.mitoolplus.core

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.maheshtechnicals.mitoolplus.data.model.FastbootAction
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.data.model.RomPackageType
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

data class UnifiedRomInspection(
    val packageType: RomPackageType,
    val displayName: String,
    val scripts: Map<String, String> = emptyMap(),
    val imageEntries: Map<String, Long> = emptyMap(),
    val imageDocumentUris: Map<String, Uri> = emptyMap(),
    val targetProductCodename: String = "",
    val antiRollbackRequired: String = "",
    val isRecoveryOta: Boolean = false,
    val recoveryOtaHint: String = "",
    val defaultSinglePartition: String = "boot",
    val totalEntries: Int = 0
)

/**
 * Inspects and streams ALL Xiaomi / HyperOS ROM formats supported by Mi Flash:
 * - Fastboot `.tgz`, `.tar.gz`, `.tar`
 * - Fastboot `.zip` (official wrapped or Xiaomi.eu / custom Fastboot ZIPs)
 * - Extracted Fastboot ROM directories (SAF DocumentTree)
 * - Single partition images (`.img`, `.bin`, `.elf`, `.mbn`)
 * - Recovery / A/B `payload.bin` OTA ZIP detection (routes cleanly to Mi Assistant)
 */
object MiFlashRomManager {

    private const val ZIP_LOCAL_HEADER_SIG = 0x04034B50

    fun inspectUri(
        resolver: ContentResolver,
        uri: Uri,
        displayName: String,
        isTreeUri: Boolean = false
    ): UnifiedRomInspection {
        if (isTreeUri) {
            return inspectDocumentTree(resolver, uri, displayName)
        }

        val lower = displayName.lowercase()
        if (lower.endsWith(".img") || lower.endsWith(".bin") || lower.endsWith(".elf") || lower.endsWith(".mbn")) {
            val size = queryFileSize(resolver, uri)
            val partName = inferPartitionFromFilename(displayName)
            return UnifiedRomInspection(
                packageType = if (displayName.equals("payload.bin", ignoreCase = true)) {
                    RomPackageType.PAYLOAD_OTA
                } else {
                    RomPackageType.SINGLE_IMAGE
                },
                displayName = displayName,
                imageEntries = mapOf(displayName to size),
                imageDocumentUris = mapOf(displayName to uri),
                isRecoveryOta = displayName.equals("payload.bin", ignoreCase = true),
                recoveryOtaHint = if (displayName.equals("payload.bin", ignoreCase = true)) {
                    "payload.bin is an A/B OTA payload. Sideload the full OTA .zip via Mi Assistant or extract individual .img partitions."
                } else "",
                defaultSinglePartition = partName,
                totalEntries = 1
            )
        }

        // Sniff magic bytes to distinguish ZIP vs GZIP vs TAR reliably even if filename was renamed
        val magic = resolver.openInputStream(uri)?.use { stream ->
            val buf = ByteArray(4)
            val n = stream.read(buf)
            if (n >= 2) buf.copyOf(n) else ByteArray(0)
        } ?: error("Unable to open ROM file")

        val isZip = magic.size >= 4 &&
            magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
            magic[2] == 0x03.toByte() && magic[3] == 0x04.toByte()

        if (isZip || lower.endsWith(".zip")) {
            return resolver.openInputStream(uri)?.use { stream ->
                inspectZip(stream, displayName)
            } ?: error("Unable to open ZIP archive")
        }

        // Fastboot .tgz / .tar.gz / .tar
        val tgz = resolver.openInputStream(uri)?.use { stream ->
            TgzRomParser.inspectTgz(stream)
        } ?: error("Unable to inspect TAR/TGZ archive")

        val (product, anti) = TgzRomParser.extractSafetyMetadata(tgz.scripts)
        return UnifiedRomInspection(
            packageType = RomPackageType.TGZ_FASTBOOT,
            displayName = displayName,
            scripts = tgz.scripts,
            imageEntries = tgz.imageEntries,
            targetProductCodename = product,
            antiRollbackRequired = anti,
            totalEntries = tgz.totalEntries
        )
    }

    fun inspectZip(rawStream: InputStream, displayName: String): UnifiedRomInspection {
        val scripts = linkedMapOf<String, String>()
        val imageEntries = linkedMapOf<String, Long>()
        var hasPayloadBin = false
        var hasUpdateBinary = false
        var hasBrotliOrDat = false
        var nestedTgzEntry: String? = null
        var totalEntries = 0

        ZipInputStream(BufferedInputStream(rawStream, 64 * 1024)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                totalEntries++
                val normalized = entry.name.trimStart('.', '/')
                val baseName = normalized.substringAfterLast('/')
                val lowerBase = baseName.lowercase()

                if (!entry.isDirectory) {
                    when {
                        (lowerBase.endsWith(".sh") || lowerBase.endsWith(".bat")) && entry.size in -1..256_000L -> {
                            val bytes = readLimited(zis, 256_000)
                            if (bytes.isNotEmpty()) scripts[baseName] = bytes.toString(Charsets.UTF_8)
                        }
                        lowerBase == "payload.bin" -> hasPayloadBin = true
                        normalized.contains("META-INF/com/google/android/update-binary", ignoreCase = true) -> {
                            hasUpdateBinary = true
                        }
                        lowerBase.endsWith(".new.dat.br") || lowerBase.endsWith(".new.dat") -> {
                            hasBrotliOrDat = true
                        }
                        lowerBase.endsWith(".tgz") || lowerBase.endsWith(".tar.gz") -> {
                            nestedTgzEntry = normalized
                        }
                        TgzRomParser.isFlashableImageName(normalized) -> {
                            val size = if (entry.size > 0L) entry.size else measureEntryBytes(zis)
                            if (size > 0L) imageEntries[normalized] = size
                        }
                    }
                }
                zis.closeEntry()
            }
        }

        val (product, anti) = TgzRomParser.extractSafetyMetadata(scripts)

        if (imageEntries.isNotEmpty() || scripts.isNotEmpty()) {
            return UnifiedRomInspection(
                packageType = RomPackageType.ZIP_FASTBOOT,
                displayName = displayName,
                scripts = scripts,
                imageEntries = imageEntries,
                targetProductCodename = product,
                antiRollbackRequired = anti,
                totalEntries = totalEntries
            )
        }

        if (hasPayloadBin) {
            return UnifiedRomInspection(
                packageType = RomPackageType.PAYLOAD_OTA,
                displayName = displayName,
                isRecoveryOta = true,
                recoveryOtaHint = "This ZIP contains an A/B OTA payload.bin. Use Mi Assistant (Sideload) in Recovery mode or extract firmware images via Firmware Extractor.",
                totalEntries = totalEntries
            )
        }

        if (hasUpdateBinary || hasBrotliOrDat) {
            return UnifiedRomInspection(
                packageType = RomPackageType.RECOVERY_OTA_ZIP,
                displayName = displayName,
                isRecoveryOta = true,
                recoveryOtaHint = "This is a Xiaomi Recovery OTA package (not a Fastboot ROM). Flash it using Mi Assistant (Sideload) without wiping or unlocking!",
                totalEntries = totalEntries
            )
        }

        if (nestedTgzEntry != null) {
            return UnifiedRomInspection(
                packageType = RomPackageType.RECOVERY_OTA_ZIP,
                displayName = displayName,
                isRecoveryOta = true,
                recoveryOtaHint = "This ZIP wraps nested archive $nestedTgzEntry. Extract it first or select the inner .tgz file directly."
            )
        }

        return UnifiedRomInspection(
            packageType = RomPackageType.ZIP_FASTBOOT,
            displayName = displayName,
            totalEntries = totalEntries
        )
    }

    private fun inspectDocumentTree(
        resolver: ContentResolver,
        treeUri: Uri,
        folderName: String
    ): UnifiedRomInspection {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val scripts = linkedMapOf<String, String>()
        val imageEntries = linkedMapOf<String, Long>()
        val imageUris = linkedMapOf<String, Uri>()
        var total = 0

        fun scanDir(parentDocId: String, prefix: String, depth: Int) {
            if (depth > 2) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            )
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(idIdx)
                    val name = cursor.getString(nameIdx) ?: continue
                    val mime = cursor.getString(mimeIdx) ?: ""
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val relPath = if (prefix.isEmpty()) name else "$prefix/$name"
                    total++

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth == 0 && (name.equals("images", ignoreCase = true) || name.equals("firmware-update", ignoreCase = true) || depth < 1)) {
                            scanDir(docId, relPath, depth + 1)
                        }
                    } else {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        val lower = name.lowercase()
                        if ((lower.endsWith(".sh") || lower.endsWith(".bat")) && size in 1..256_000L) {
                            resolver.openInputStream(docUri)?.use { s ->
                                scripts[name] = s.readBytes().toString(Charsets.UTF_8)
                            }
                        } else if (TgzRomParser.isFlashableImageName(name) && size > 0L) {
                            imageEntries[relPath] = size
                            imageUris[relPath] = docUri
                        }
                    }
                }
            }
        }

        scanDir(rootDocId, "", 0)
        val (product, anti) = TgzRomParser.extractSafetyMetadata(scripts)
        return UnifiedRomInspection(
            packageType = RomPackageType.FOLDER_FASTBOOT,
            displayName = folderName,
            scripts = scripts,
            imageEntries = imageEntries,
            imageDocumentUris = imageUris,
            targetProductCodename = product,
            antiRollbackRequired = anti,
            totalEntries = total
        )
    }

    fun resolveActions(
        inspection: UnifiedRomInspection,
        mode: FlashMode,
        singlePartitionName: String,
        isAbDevice: Boolean? = null
    ): List<FastbootAction> {
        return when (inspection.packageType) {
            RomPackageType.SINGLE_IMAGE -> {
                val entry = inspection.imageEntries.entries.firstOrNull() ?: return emptyList()
                val cleanPart = singlePartitionName.trim().ifBlank { inspection.defaultSinglePartition }
                listOf(FastbootAction.Flash(cleanPart, entry.key, entry.value))
            }
            RomPackageType.TGZ_FASTBOOT,
            RomPackageType.ZIP_FASTBOOT,
            RomPackageType.FOLDER_FASTBOOT -> TgzRomParser.resolveFlashActions(
                scripts = inspection.scripts,
                imageEntries = inspection.imageEntries,
                mode = mode,
                isAbDevice = isAbDevice
            )
            else -> emptyList()
        }
    }

    fun extractZipSelectedToDirectory(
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

        ZipInputStream(BufferedInputStream(rawStream, 64 * 1024)).use { zis ->
            while (true) {
                if (isCancelled()) error("Extraction cancelled")
                val entry = zis.nextEntry ?: break
                val normalized = entry.name.trimStart('.', '/')
                if (!entry.isDirectory && normalized in neededImageNames) {
                    val safeName = "${idx++}_${normalized.substringAfterLast('/')}"
                    val outFile = File(outputDir, safeName)
                    val total = entry.size.coerceAtLeast(1L)
                    var written = 0L
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            if (isCancelled()) error("Extraction cancelled")
                            val n = zis.read(copyBuf)
                            if (n <= 0) break
                            fos.write(copyBuf, 0, n)
                            written += n
                            onFileProgress(normalized, written, total)
                        }
                    }
                    extracted[normalized] = outFile
                }
                zis.closeEntry()
            }
        }
        return extracted
    }

    fun inferPartitionFromFilename(fileName: String): String {
        val base = fileName.substringAfterLast('/').substringBeforeLast('.').lowercase()
        return when {
            base.startsWith("init_boot") -> "init_boot"
            base.startsWith("vendor_boot") -> "vendor_boot"
            base.startsWith("boot") -> "boot"
            base.startsWith("recovery") -> "recovery"
            base.startsWith("vbmeta_system") -> "vbmeta_system"
            base.startsWith("vbmeta") -> "vbmeta"
            base.startsWith("dtbo") -> "dtbo"
            base.startsWith("super") -> "super"
            else -> base.replace(Regex("[^a-z0-9_]"), "_").ifBlank { "boot" }
        }
    }

    private fun queryFileSize(resolver: ContentResolver, uri: Uri): Long {
        return resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst() && idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else 0L
        } ?: 0L
    }

    private fun readLimited(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun measureEntryBytes(stream: InputStream): Long {
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
        }
        return total
    }
}
