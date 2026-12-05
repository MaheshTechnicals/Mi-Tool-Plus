package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.FastbootFlashStep
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

data class TgzInspectionResult(
    val scripts: Map<String, String>,
    val imageEntries: Map<String, Long>,
    val totalEntries: Int
)

/**
 * Pure-Kotlin streaming POSIX/USTAR TAR + GZIP reader for Xiaomi Fastboot ROM (.tgz) archives.
 */
object TgzRomParser {

    private const val BLOCK_SIZE = 512
    private val FLASH_CMD_REGEX = Regex("""fastboot\s+(?:-\S+\s+)*flash\s+([A-Za-z0-9_]+)\s+([^\s;|&]+)""")

    fun inspectTgz(rawStream: InputStream): TgzInspectionResult {
        val scripts = mutableMapOf<String, String>()
        val imageEntries = linkedMapOf<String, Long>()
        var totalEntries = 0

        openTarStream(rawStream).use { tar ->
            iterateTarEntries(tar) { name, size, entryStream ->
                totalEntries++
                val normalized = name.trimStart('.', '/')
                val baseName = normalized.substringAfterLast('/')
                if (baseName.endsWith(".sh") && size in 1..256_000L) {
                    scripts[baseName] = entryStream.readBytes().toString(Charsets.UTF_8)
                } else if ((normalized.endsWith(".img") || normalized.endsWith(".bin") || normalized.endsWith(".elf") || normalized.endsWith(".mbn")) && size > 0L) {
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

    fun resolveFlashSteps(
        inspection: TgzInspectionResult,
        mode: FlashMode
    ): List<FastbootFlashStep> {
        val scriptText = inspection.scripts[mode.scriptName]
            ?: inspection.scripts["flash_all.sh"]
            ?: inspection.scripts.values.firstOrNull()

        if (scriptText != null) {
            val steps = mutableListOf<FastbootFlashStep>()
            scriptText.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("#")) return@forEach
                val match = FLASH_CMD_REGEX.find(trimmed) ?: return@forEach
                val partition = match.groupValues[1]
                val rawPath = match.groupValues[2].trim('"', '\'')
                val targetName = rawPath.substringAfterLast('/')
                val matchedEntry = inspection.imageEntries.keys.firstOrNull {
                    it == rawPath.trimStart('.', '/') || it.substringAfterLast('/') == targetName
                }
                if (matchedEntry != null) {
                    steps.add(FastbootFlashStep(partition = partition, imageFileName = matchedEntry))
                }
            }
            if (steps.isNotEmpty()) return steps
        }

        // Fallback: map standard images/* files directly by filename
        return inspection.imageEntries.keys.mapNotNull { entryName ->
            val file = entryName.substringAfterLast('/')
            if (!file.endsWith(".img")) return@mapNotNull null
            val partition = file.removeSuffix(".img")
            FastbootFlashStep(partition = partition, imageFileName = entryName)
        }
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
                // GNU TAR long link name
                val nameBytes = readExactBytes(tar, size)
                pendingLongName = nameBytes.toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                skipPadding(tar, size)
                continue
            }

            val entryName = pendingLongName ?: combinedName
            pendingLongName = null

            if (typeFlag == 'x' || typeFlag == 'g') {
                // Skip PAX extended header payload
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
        // Handle base-256 big-endian encoding used for huge TAR entries (>8 GB)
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
