/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.script

import kotlinx.coroutines.CancellationException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import com.github.luben.zstd.ZstdInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.CheckedInputStream
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

internal object RomArchiveExtractor {
    private val suffixes = listOf(".tar.gz", ".tar.xz", ".tar.bz2", ".tar.zst", ".zip", ".7z", ".tar",
        ".tgz", ".txz", ".tbz2", ".tzst", ".gz", ".xz", ".bz2", ".zst")
    private enum class Kind { ZIP, SEVEN_Z, TAR, GZIP, XZ, BZIP2, ZSTD, PAYLOAD, UNKNOWN }

    /** How much an unpack may write: keeps 1/11 of the free space, and at least 1 GiB (a quarter on a nearly full phone). */
    fun unpackLimit(freeBytes: Long): Long = freeBytes - maxOf(freeBytes / 11, minOf(1L shl 30, freeBytes / 4))

    fun isArchiveName(name: String): Boolean = suffixes.any { name.endsWith(it, true) }

    fun isZip(input: BufferedInputStream, name: String): Boolean = detect(input, name) == Kind.ZIP

    private fun detect(input: BufferedInputStream, name: String): Kind {
        input.mark(512)
        val header = ByteArray(512).let { it.copyOf(readAtMost(input, it, it.size)) }
        input.reset()
        fun starts(vararg bytes: Int) = bytes.size <= header.size &&
            bytes.indices.all { header[it].toInt() and 255 == bytes[it] }
        return when {
            starts(0x50, 0x4b) -> Kind.ZIP
            starts(0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c) -> Kind.SEVEN_Z
            starts(0x1f, 0x8b) -> Kind.GZIP
            starts(0xfd, 0x37, 0x7a, 0x58) -> Kind.XZ
            starts(0x42, 0x5a, 0x68) -> Kind.BZIP2
            starts(0x28, 0xb5, 0x2f, 0xfd) -> Kind.ZSTD
            starts(0x43, 0x72, 0x41, 0x55) -> Kind.PAYLOAD
            header.size >= 262 && String(header, 257, 5, Charsets.US_ASCII) == "ustar" -> Kind.TAR
            else -> when (suffixes.firstOrNull { name.endsWith(it, true) }) {
                ".zip" -> Kind.ZIP
                ".7z" -> Kind.SEVEN_Z
                ".tar" -> Kind.TAR
                ".tar.gz", ".gz", ".tgz" -> Kind.GZIP
                ".tar.xz", ".xz", ".txz" -> Kind.XZ
                ".tar.bz2", ".bz2", ".tbz2" -> Kind.BZIP2
                ".tar.zst", ".zst", ".tzst" -> Kind.ZSTD
                else -> Kind.UNKNOWN
            }
        }
    }

    private fun readAtMost(input: InputStream, buffer: ByteArray, size: Int): Int {
        var offset = 0
        while (offset < size) {
            val count = input.read(buffer, offset, size - offset)
            if (count < 0) break
            offset += count
        }
        return offset
    }

    internal fun sameFileContents(first: File, second: File, isCancelled: () -> Boolean): Boolean {
        if (!first.isFile || !second.isFile || first.length() != second.length()) return false
        return first.inputStream().buffered().use { a ->
            second.inputStream().buffered().use { b ->
                val left = ByteArray(64 * 1024)
                val right = ByteArray(left.size)
                var remaining = first.length()
                while (remaining > 0) {
                    if (isCancelled()) throw CancellationException("Extraction cancelled")
                    val size = minOf(remaining, left.size.toLong()).toInt()
                    if (readAtMost(a, left, size) != size || readAtMost(b, right, size) != size ||
                        !left.contentEquals(right)
                    ) return false
                    remaining -= size
                }
                true
            }
        }
    }

    internal class NestedNames {
        private val fingerprints = mutableMapOf<String, Pair<Long, List<Byte>>>()

        fun isNew(name: String, file: File, isCancelled: () -> Boolean): Boolean {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (isCancelled()) throw CancellationException("Extraction cancelled")
                    val length = stream.read(buffer)
                    if (length < 0) break
                    digest.update(buffer, 0, length)
                }
            }
            val fingerprint = file.length() to digest.digest().toList()
            val existing = fingerprints.putIfAbsent(name, fingerprint)
            require(existing == null || existing == fingerprint) { "duplicate file name in archive: $name" }
            return existing == null
        }
    }

    internal fun extract(
        archive: File,
        displayName: String,
        output: File,
        freeBytes: Long,
        isCancelled: () -> Boolean = { false },
        initialDepth: Int = 0,
        nestedNames: NestedNames = NestedNames(),
        onPercent: (Int) -> Unit = {},
        onProgress: (String, Long) -> Unit = { _, _ -> }
    ) {
        require(output.isDirectory || output.mkdirs()) { "Cannot create ROM extraction directory" }
        val reader = Reader(output, freeBytes, isCancelled, onProgress, nestedNames, initialDepth, onPercent)
        var complete = false
        try {
            reader.unpack(archive, displayName, initialDepth)
            complete = true
        } finally {
            if (!complete) reader.cleanup()
        }
    }

    private class Reader(
        private val output: File,
        freeBytes: Long,
        private val cancelled: () -> Boolean,
        private val progress: (String, Long) -> Unit,
        private val nestedNames: NestedNames,
        private val rootDepth: Int,
        private val percent: (Int) -> Unit
    ) {
        private val limit = unpackLimit(freeBytes)
        private var written = 0L
        private val created = mutableListOf<File>()
        private val buffer = ByteArray(2 * 1024 * 1024)

        // How far the outermost archive has been worked through (G-35): bytes written for ZIP/7z, whose sizes are
        // listed up front, and compressed bytes read for TAR and single compressed files.
        private var expectedOutput = 0L
        private var readBefore = 0L
        private var readTotal = 0L

        private fun report(done: Long, total: Long) {
            if (total > 0L) percent((done * 100 / total).coerceIn(0L, 99L).toInt())
        }

        private fun counted(file: File, depth: Int): InputStream {
            val source = file.inputStream().buffered()
            if (depth != rootDepth || readTotal <= 0L) return source
            return object : FilterInputStream(source) {
                private var consumed = 0L
                override fun read(): Int = super.read().also { if (it >= 0) report(readBefore + ++consumed, readTotal) }
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
                    if (it > 0) {
                        consumed += it
                        report(readBefore + consumed, readTotal)
                    }
                }
            }
        }

        fun cleanup() = created.asReversed().forEach { it.delete() }

        private fun checkActive() {
            if (cancelled()) throw CancellationException("Extraction cancelled")
        }

        private fun checkedTotal(total: Long, size: Long): Long {
            checkActive()
            require(size >= 0 && total <= limit - size) { "Not enough free space to unpack ROM" }
            return total + size
        }

        private fun nameOf(path: String): String {
            val name = path.replace('\\', '/').substringAfterLast('/')   // Windows-made archives (audit C19)
            require(name.isNotBlank() && name != "." && name != ".." &&
                name.none { it == '/' || it == '\\' || it == '\u0000' }) { "Invalid archive entry name: $path" }
            return name
        }

        private fun streamFile(input: InputStream, destination: File, name: String, size: Long?) {
            var bytes = 0L
            progress(name, written)
            destination.outputStream().use { out ->
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    written = checkedTotal(written, count.toLong())
                    bytes += count
                    require(size == null || bytes <= size) { "Invalid entry size: $name" }
                    out.write(buffer, 0, count)
                    report(written, expectedOutput)
                    progress(name, written)
                }
            }
            require(size == null || bytes == size) { "Incomplete archive entry: $name" }
        }

        private fun entry(path: String, size: Long?, input: InputStream, depth: Int, crc: Long? = null) {
            val name = nameOf(path)
            val destination = File(output, name)
            val temporary = File.createTempFile("_archive_", ".tmp", output)
            try {
                val verified = if (crc == null) null else CheckedInputStream(input, CRC32())
                streamFile(verified ?: input, temporary, name, size)
                require(verified == null || verified.checksum.value == crc) { "Corrupt archive entry: $name" }
                if (isArchiveName(name)) {
                    if (nestedNames.isNew(name, temporary, cancelled)) unpack(temporary, name, depth + 1)
                } else if (destination.exists()) {
                    require(sameFileContents(destination, temporary, cancelled)) { "duplicate file name in archive: $name" }
                } else {
                    require(temporary.renameTo(destination)) { "Cannot save archive entry: $name" }
                    created.add(destination)
                }
            } finally {
                temporary.delete()
            }
        }

        private fun tar(open: () -> InputStream, depth: Int, sourceBytes: Long) {
            var declared = written
            for (preview in listOf(true, false)) {
                if (depth == rootDepth) readBefore = if (preview) 0L else sourceBytes
                open().buffered().use { raw ->
                    // Read both TAR end records and drain the stream so a truncated compressor trailer fails too.
                    var emptyRecords = 0
                    val tar = object : TarArchiveInputStream(raw, 512) {
                        override fun readRecord(): ByteArray {
                            val record = super.readRecord() ?: error("Incomplete TAR end marker")
                            emptyRecords = if (record.all { it == 0.toByte() }) emptyRecords + 1 else 0
                            return record
                        }
                    }
                    tar.use {
                        while (true) {
                            checkActive()
                            val item = tar.nextEntry ?: break
                            require(item.isCheckSumOK) { "Corrupt TAR header: ${item.name}" }
                            if (item.isDirectory) continue
                            require(item.isFile && !item.isSparse && !item.isLink && !item.isSymbolicLink) {
                                "Unsupported TAR entry: ${item.name}"
                            }
                            if (preview) {
                                nameOf(item.name)
                                declared = checkedTotal(declared, item.size)
                                progress(item.name, written)
                                var remaining = item.size
                                while (remaining > 0) {
                                    checkActive()
                                    val count = tar.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                                    require(count > 0) { "Incomplete TAR entry: ${item.name}" }
                                    remaining -= count
                                }
                            } else entry(item.name, item.size, tar, depth)
                        }
                        require(emptyRecords >= 2) { "Incomplete TAR end marker" }
                        var padding = 0
                        while (true) {
                            checkActive()
                            val count = raw.read(buffer)
                            if (count < 0) break
                            require(count <= 1024 * 1024 - padding && (0 until count).all { buffer[it] == 0.toByte() }) {
                                "Invalid TAR archive padding"
                            }
                            padding += count
                        }
                    }
                }
            }
        }

        fun unpack(file: File, name: String, depth: Int) {
            checkActive()
            require(depth <= 2) { "Nested ROM archive exceeds depth limit of 2" }
            when (val kind = file.inputStream().buffered().use { detect(it, name) }) {
                Kind.ZIP -> ZipFile(file).use { zip ->
                    val entries = zip.entries().asSequence().filterNot { it.isDirectory }.toList()
                    val total = entries.fold(written) { total, item -> checkedTotal(total, item.size) }
                    if (depth == rootDepth) expectedOutput = total
                    for (item in entries) zip.getInputStream(item).use { entry(item.name, item.size, it, depth, item.crc) }
                }
                Kind.SEVEN_Z -> SevenZFile.builder().setFile(file)
                    // A 7z may declare a multi-GB LZMA2 dictionary; refuse it with a clear error instead of an OutOfMemoryError (audit C12).
                    .setMaxMemoryLimitKiB(sevenZipMemoryLimitKb()).get().use { archive ->
                    val declaredTotal = archive.entries.filterNot { it.isDirectory }.fold(written) { total, item ->
                        checkedTotal(total, item.size)
                    }
                    if (depth == rootDepth) expectedOutput = declaredTotal
                    while (true) {
                        checkActive()
                        val item = archive.nextEntry ?: break
                        if (!item.isDirectory) {
                            require(!item.isAntiItem) { "Unsupported 7z entry: ${item.name}" }
                            archive.getInputStream(item).use { entry(item.name, item.size, it, depth) }
                        }
                    }
                }
                Kind.TAR -> {
                    if (depth == rootDepth) readTotal = file.length() * 2   // listed once, then unpacked
                    tar({ counted(file, depth) }, depth, file.length())
                }
                Kind.GZIP, Kind.XZ, Kind.BZIP2, Kind.ZSTD -> {
                    fun open(): BufferedInputStream {
                        val source = counted(file, depth)
                        return try {
                            when (kind) {
                                Kind.GZIP -> GZIPInputStream(source)
                                Kind.XZ -> XZInputStream(source, 128 * 1024)
                                Kind.BZIP2 -> BZip2CompressorInputStream(source, true)
                                else -> ZstdInputStream(source)
                            }.buffered()
                        } catch (failure: Exception) {
                            source.close()
                            throw failure
                        }
                    }
                    val uncompressedName = when {
                        name.endsWith(".tgz", true) || name.endsWith(".txz", true) ||
                            name.endsWith(".tbz2", true) || name.endsWith(".tzst", true) -> name.substringBeforeLast('.') + ".tar"
                        else -> name.substringBeforeLast('.')
                    }
                    val innerKind = open().use { detect(it, uncompressedName) }
                    if (depth == rootDepth) readTotal = file.length() * (if (innerKind == Kind.TAR) 2 else 1)
                    if (innerKind == Kind.TAR) tar(::open, depth, file.length())
                    else open().use {
                        val entryName = if (innerKind == Kind.PAYLOAD) "payload.bin" else uncompressedName
                        entry(entryName, null, it, depth)
                    }
                }
                Kind.PAYLOAD -> {
                    if (depth == rootDepth) expectedOutput = file.length()
                    file.inputStream().use { entry("payload.bin", file.length(), it, depth) }
                }
                Kind.UNKNOWN -> error("Unsupported ROM archive: $name")
            }
        }
    }

    /** Half of the Java heap (at most 512 MiB) may be used for one LZMA/LZMA2 dictionary. */
    internal fun sevenZipMemoryLimitKb(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Int =
        (maxHeapBytes / 2 / 1024).coerceIn(32L * 1024, 512L * 1024).toInt()
}
