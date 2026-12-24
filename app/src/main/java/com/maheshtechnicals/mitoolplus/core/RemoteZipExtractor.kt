package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.RemoteArchiveInfo
import com.maheshtechnicals.mitoolplus.data.model.RemotePayloadPartition
import com.maheshtechnicals.mitoolplus.data.model.RemoteZipEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

data class RemoteInspectionResult(
    val archiveInfo: RemoteArchiveInfo,
    val entries: List<RemoteZipEntry>,
    val partitions: List<RemotePayloadPartition>,
    /** Why the partitions of the payload.bin inside the ZIP could not be listed. */
    val payloadError: String? = null
)

/**
 * Remote firmware archive & OTA payload inspector/extractor:
 * - Full ZIP32 & ZIP64 (>4 GB HyperOS ROMs) support over HTTP Range requests
 * - Automatic detection & parsing of Android OTA `payload.bin` (inside ZIP or direct URL)
 * - Cross-protocol HTTP redirect handling (`http -> https`) with `Range` preservation
 */
class RemoteZipExtractor {

    companion object {
        private const val EOCD_SIGNATURE = 0x06054b50
        private const val ZIP64_EOCD_LOCATOR_SIGNATURE = 0x07064b50
        private const val ZIP64_EOCD_SIGNATURE = 0x06064b50
        private const val CENTRAL_DIR_SIGNATURE = 0x02014b50
        private const val LOCAL_HEADER_SIGNATURE = 0x04034b50
        private const val ZIP64_EXTRA_HEADER_ID = 0x0001
        private const val ZIP32_MAX_UINT = 0xFFFFFFFFL
        private const val ZIP32_MAX_USHORT = 0xFFFF
        private const val TAIL_FETCH_SIZE = 65_557L
        private const val MAX_REDIRECTS = 6
        private val CONTENT_RANGE_TOTAL_REGEX = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)
        private val CONTENT_RANGE_INTERVAL_REGEX = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
        private const val MAX_METADATA_RANGE_BYTES = 32L * 1024L * 1024L
        private const val DATA_DESCRIPTOR_SIGNATURE = 0x08074b50
        private const val DATA_DESCRIPTOR_FLAG = 0x08
        // The only host network_security_config allows cleartext for.
        private const val CLEARTEXT_HOST = "update.miui.com"
        private val XIAOMI_DOMAINS = listOf("miui.com", "xiaomi.com", "mi.com")

        /** The https form of an `http://` link, because cleartext requests are blocked on the device. */
        fun toHttps(url: String): String {
            if (!url.startsWith("http://", ignoreCase = true)) return url
            val authority = url.substring(7).substringBefore('/').substringBefore('?')
            if (authority.substringAfterLast('@').substringBefore(':').equals(CLEARTEXT_HOST, ignoreCase = true)) return url
            val rest = url.substring(7 + authority.length)
            return "https://" + authority.removeSuffix(":80") + rest
        }

        /** Redirects never downgrade to cleartext, and Xiaomi's CDNs always speak https. */
        internal fun secureRedirect(from: URL, to: URL): String {
            val host = to.host.lowercase()
            val xiaomi = XIAOMI_DOMAINS.any { host == it || host.endsWith(".$it") }
            return if (to.protocol.equals("http", true) && (from.protocol.equals("https", true) || xiaomi)) {
                toHttps(to.toString())
            } else to.toString()
        }

        internal fun parseCentralDirectoryBytes(cd: ByteArray): List<RemoteZipEntry> {
            val entries = mutableListOf<RemoteZipEntry>()
            val buf = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 0
            while (pos + 46 <= cd.size) {
                if (buf.getInt(pos) != CENTRAL_DIR_SIGNATURE) break
                val method = buf.getShort(pos + 10).toInt() and 0xFFFF
                var compSize = buf.getInt(pos + 20).toLong() and 0xFFFFFFFFL
                var uncompSize = buf.getInt(pos + 24).toLong() and 0xFFFFFFFFL
                val nameLen = buf.getShort(pos + 28).toInt() and 0xFFFF
                val extraLen = buf.getShort(pos + 30).toInt() and 0xFFFF
                val commentLen = buf.getShort(pos + 32).toInt() and 0xFFFF
                var localOffset = buf.getInt(pos + 42).toLong() and 0xFFFFFFFFL

                if (pos + 46 + nameLen > cd.size) break
                val name = String(cd, pos + 46, nameLen, Charsets.UTF_8)

                // Decode ZIP64 extended information extra field (0x0001) when 32-bit fields overflow
                val extraStart = pos + 46 + nameLen
                if (extraLen > 0 && extraStart + extraLen <= cd.size &&
                    (uncompSize == ZIP32_MAX_UINT || compSize == ZIP32_MAX_UINT || localOffset == ZIP32_MAX_UINT)
                ) {
                    val zip64 = readZip64ExtraField(
                        cd = cd,
                        extraStart = extraStart,
                        extraLen = extraLen,
                        needUncomp = uncompSize == ZIP32_MAX_UINT,
                        needComp = compSize == ZIP32_MAX_UINT,
                        needOffset = localOffset == ZIP32_MAX_UINT
                    )
                    if (zip64 != null) {
                        uncompSize = zip64.first ?: uncompSize
                        compSize = zip64.second ?: compSize
                        localOffset = zip64.third ?: localOffset
                    }
                }

                if (!name.endsWith("/")) {
                    entries.add(
                        RemoteZipEntry(
                            fileName = name,
                            compressedSize = compSize,
                            uncompressedSize = uncompSize,
                            localHeaderOffset = localOffset,
                            compressionMethod = method
                        )
                    )
                }
                pos += 46 + nameLen + extraLen + commentLen
            }
            // Two entries of one name: the later one wins, as unzip tools do (and the list keys stay unique).
            return entries.associateBy { it.fileName }.values.toList()
        }

        private fun readZip64ExtraField(
            cd: ByteArray,
            extraStart: Int,
            extraLen: Int,
            needUncomp: Boolean,
            needComp: Boolean,
            needOffset: Boolean
        ): Triple<Long?, Long?, Long?>? {
            val buf = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
            var cursor = extraStart
            val extraEnd = extraStart + extraLen
            while (cursor + 4 <= extraEnd) {
                val headerId = buf.getShort(cursor).toInt() and 0xFFFF
                val dataSize = buf.getShort(cursor + 2).toInt() and 0xFFFF
                val fieldDataStart = cursor + 4
                val fieldDataEnd = (fieldDataStart + dataSize).coerceAtMost(extraEnd)
                if (headerId == ZIP64_EXTRA_HEADER_ID) {
                    var p = fieldDataStart
                    var uncomp: Long? = null
                    var comp: Long? = null
                    var offset: Long? = null
                    if (needUncomp && p + 8 <= fieldDataEnd) {
                        uncomp = buf.getLong(p); p += 8
                    }
                    if (needComp && p + 8 <= fieldDataEnd) {
                        comp = buf.getLong(p); p += 8
                    }
                    if (needOffset && p + 8 <= fieldDataEnd) {
                        offset = buf.getLong(p)
                    }
                    return Triple(uncomp, comp, offset)
                }
                cursor = fieldDataStart + dataSize
            }
            return null
        }

        internal fun findEocdOffsetInTail(data: ByteArray): Int {
            for (i in data.size - 22 downTo 0) {
                val sig = ByteBuffer.wrap(data, i, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (sig == EOCD_SIGNATURE) return i
            }
            return -1
        }
    }

    suspend fun inspectRemoteArchive(zipUrl: String): Result<RemoteInspectionResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (resolvedUrl, contentLength) = resolveAndFetchLength(zipUrl)
                require(contentLength > 24) { "Remote server did not return a valid archive size." }

                // Check if URL points directly to an uncompressed Android OTA payload.bin
                val headProbe = fetchRange(resolvedUrl, 0L, minOf(23L, contentLength - 1L))
                if (RemotePayloadParser.isCrAuHeader(headProbe)) {
                    val header = RemotePayloadParser.parseHeader(headProbe)
                    val manifestBytes = fetchRange(
                        resolvedUrl,
                        RemotePayloadParser.HEADER_BYTES.toLong(),
                        RemotePayloadParser.HEADER_BYTES.toLong() + header.manifestSize - 1L
                    )
                    val manifest = RemotePayloadParser.parseManifest(manifestBytes)
                    val info = RemoteArchiveInfo(
                        resolvedUrl = resolvedUrl,
                        archiveSizeBytes = contentLength,
                        isZip64 = contentLength > ZIP32_MAX_UINT,
                        zipEntryCount = 0,
                        hasPayloadBin = true,
                        payloadDataStartOffset = 0L,
                        payloadBlobsOffset = header.blobsOffsetInPayload,
                        payloadBlockSize = manifest.blockSize,
                        payloadMinorVersion = manifest.minorVersion,
                        securityPatchLevel = manifest.securityPatchLevel,
                        partitionCount = manifest.partitions.size
                    )
                    return@runCatching RemoteInspectionResult(
                        archiveInfo = info,
                        entries = emptyList(),
                        partitions = manifest.partitions
                    )
                }

                // Standard / ZIP64 central directory inspection via tail Range fetch
                val tailStart = maxOf(0L, contentLength - TAIL_FETCH_SIZE)
                val tailBytes = fetchRange(resolvedUrl, tailStart, contentLength - 1L)

                val eocdOffset = findEocdOffsetInTail(tailBytes)
                require(eocdOffset >= 0) { "ZIP End-of-Central-Directory record not found (not a valid ZIP or payload.bin)." }

                val eocdBuf = ByteBuffer.wrap(tailBytes, eocdOffset, tailBytes.size - eocdOffset)
                    .slice()
                    .order(ByteOrder.LITTLE_ENDIAN)

                val totalEntries32 = eocdBuf.getShort(10).toInt() and 0xFFFF
                var cdSize = eocdBuf.getInt(12).toLong() and 0xFFFFFFFFL
                var cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL
                var isZip64 = false

                val needsZip64 = cdSize == ZIP32_MAX_UINT ||
                    cdOffset == ZIP32_MAX_UINT ||
                    totalEntries32 == ZIP32_MAX_USHORT

                if (needsZip64 || eocdOffset >= 20) {
                    val locatorPos = eocdOffset - 20
                    if (locatorPos >= 0) {
                        val locBuf = ByteBuffer.wrap(tailBytes, locatorPos, 20).slice().order(ByteOrder.LITTLE_ENDIAN)
                        if (locBuf.getInt(0) == ZIP64_EOCD_LOCATOR_SIGNATURE) {
                            isZip64 = true
                            val zip64EocdOffset = locBuf.getLong(8)
                            require(zip64EocdOffset in 0L until contentLength - 55L) {
                                "Invalid ZIP64 EOCD offset: $zip64EocdOffset"
                            }
                            val zip64Record = if (zip64EocdOffset >= tailStart && (zip64EocdOffset - tailStart + 56L) <= tailBytes.size) {
                                val rel = (zip64EocdOffset - tailStart).toInt()
                                tailBytes.copyOfRange(rel, rel + 56)
                            } else {
                                fetchRange(resolvedUrl, zip64EocdOffset, zip64EocdOffset + 55L)
                            }
                            require(zip64Record.size == 56) { "Failed to read ZIP64 EOCD record." }
                            val z64Buf = ByteBuffer.wrap(zip64Record).order(ByteOrder.LITTLE_ENDIAN)
                            require(z64Buf.getInt(0) == ZIP64_EOCD_SIGNATURE) { "Invalid ZIP64 EOCD signature." }
                            cdSize = z64Buf.getLong(40)
                            cdOffset = z64Buf.getLong(48)
                        }
                    }
                }

                require(cdSize > 0L && cdOffset >= 0L && cdOffset + cdSize <= contentLength) {
                    "Invalid ZIP central directory bounds (cdOffset=$cdOffset, cdSize=$cdSize)."
                }

                val cdBytes = fetchRange(resolvedUrl, cdOffset, cdOffset + cdSize - 1L)
                require(cdBytes.size >= 4 && ByteBuffer.wrap(cdBytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int == CENTRAL_DIR_SIGNATURE) {
                    "Server did not return a valid ZIP Central Directory (HTTP Range may not be supported)."
                }
                val entries = parseCentralDirectoryBytes(cdBytes)

                // Check for Android A/B OTA payload.bin inside the ZIP archive
                val payloadEntry = entries.firstOrNull {
                    it.fileName.equals("payload.bin", ignoreCase = true) ||
                        it.fileName.endsWith("/payload.bin", ignoreCase = true)
                }

                var partitions = emptyList<RemotePayloadPartition>()
                var payloadDataStart = 0L
                var payloadBlobsOffset = 0L
                var payloadBlockSize = 4096
                var payloadMinorVersion = 0
                var securityPatch = ""
                var payloadError: String? = null

                if (payloadEntry != null && payloadEntry.compressionMethod != 0) {
                    payloadError = "payload.bin is compressed inside this ZIP, so its partitions cannot be read remotely. " +
                        "Extract payload.bin from the ZIP list instead."
                } else if (payloadEntry != null) {
                    try {
                        val lh = fetchRange(resolvedUrl, payloadEntry.localHeaderOffset, payloadEntry.localHeaderOffset + 29L)
                        val lhBuf = ByteBuffer.wrap(lh).order(ByteOrder.LITTLE_ENDIAN)
                        require(lh.size == 30 && lhBuf.getInt(0) == LOCAL_HEADER_SIGNATURE) { "Invalid ZIP local file header." }
                        val nameLen = lhBuf.getShort(26).toInt() and 0xFFFF
                        val extraLen = lhBuf.getShort(28).toInt() and 0xFFFF
                        val dataStart = payloadEntry.localHeaderOffset + 30L + nameLen + extraLen
                        val crAuBytes = fetchRange(resolvedUrl, dataStart, dataStart + RemotePayloadParser.HEADER_BYTES - 1L)
                        val header = RemotePayloadParser.parseHeader(crAuBytes)
                        val manifestBytes = fetchRange(
                            resolvedUrl,
                            dataStart + RemotePayloadParser.HEADER_BYTES,
                            dataStart + RemotePayloadParser.HEADER_BYTES + header.manifestSize - 1L
                        )
                        val manifest = RemotePayloadParser.parseManifest(manifestBytes)
                        payloadDataStart = dataStart
                        payloadBlobsOffset = header.blobsOffsetInPayload
                        payloadBlockSize = manifest.blockSize
                        payloadMinorVersion = manifest.minorVersion
                        securityPatch = manifest.securityPatchLevel
                        partitions = manifest.partitions
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The ZIP entries are still usable, so report this instead of failing the inspection.
                        payloadError = e.message ?: "payload.bin could not be read."
                    }
                }

                RemoteInspectionResult(
                    archiveInfo = RemoteArchiveInfo(
                        resolvedUrl = resolvedUrl,
                        archiveSizeBytes = contentLength,
                        isZip64 = isZip64 || contentLength > ZIP32_MAX_UINT,
                        zipEntryCount = entries.size,
                        hasPayloadBin = payloadEntry != null,
                        payloadDataStartOffset = payloadDataStart,
                        payloadBlobsOffset = payloadBlobsOffset,
                        payloadBlockSize = payloadBlockSize,
                        payloadMinorVersion = payloadMinorVersion,
                        securityPatchLevel = securityPatch,
                        partitionCount = partitions.size
                    ),
                    entries = entries,
                    partitions = partitions,
                    payloadError = payloadError
                )
            }
        }

    suspend fun listRemoteZipEntries(zipUrl: String): Result<List<RemoteZipEntry>> =
        inspectRemoteArchive(zipUrl).map { it.entries }

    suspend fun extractPayloadPartitionToStream(
        zipUrl: String,
        partition: RemotePayloadPartition,
        archiveInfo: RemoteArchiveInfo,
        output: OutputStream,
        onProgress: (Float) -> Unit = {}
    ): Result<PayloadExtractResult> = withContext(Dispatchers.IO) {
        runCatching {
            val activeUrl = archiveInfo.resolvedUrl.ifBlank { zipUrl }
            val blobsFileOffset = archiveInfo.payloadDataStartOffset + archiveInfo.payloadBlobsOffset
            RemotePayloadParser.extractPartition(
                partition = partition,
                blockSize = archiveInfo.payloadBlockSize,
                payloadBlobsFileOffset = blobsFileOffset,
                output = output,
                onProgress = onProgress
            ) { start, end, block ->
                streamRangeSuspend(activeUrl, start, end, block)
            }
        }
    }

    suspend fun extractEntryToStream(
        zipUrl: String,
        entry: RemoteZipEntry,
        output: OutputStream,
        onProgress: (Float) -> Unit = {}
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val localHeader = fetchRange(zipUrl, entry.localHeaderOffset, entry.localHeaderOffset + 29)
            require(localHeader.size == 30) { "Failed to fetch ZIP local file header." }
            val lhBuf = ByteBuffer.wrap(localHeader).order(ByteOrder.LITTLE_ENDIAN)
            require(lhBuf.getInt(0) == LOCAL_HEADER_SIGNATURE) { "Invalid ZIP local file header." }

            if (entry.compressedSize == 0L && entry.compressionMethod == 0) {
                output.flush()
                onProgress(1f)
                return@runCatching 0L
            }

            val nameLen = lhBuf.getShort(26).toInt() and 0xFFFF
            val extraLen = lhBuf.getShort(28).toInt() and 0xFFFF
            val dataStart = entry.localHeaderOffset + 30L + nameLen + extraLen
            val dataEnd = dataStart + entry.compressedSize - 1L

            streamRangeSuspend(zipUrl, dataStart, dataEnd) { rawStream ->
                val expected = entry.compressedSize.coerceAtLeast(1L)
                val countingStream = object : FilterInputStream(rawStream) {
                    var downloaded = 0L
                    override fun read(): Int {
                        val b = super.read()
                        if (b >= 0) {
                            downloaded++
                            onProgress((downloaded.toFloat() / expected.toFloat()).coerceIn(0f, 1f))
                        }
                        return b
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) {
                            downloaded += n
                            onProgress((downloaded.toFloat() / expected.toFloat()).coerceIn(0f, 1f))
                        }
                        return n
                    }
                }

                val crc = CRC32()
                val written = when (entry.compressionMethod) {
                    0 -> { // STORED
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = countingStream.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                            crc.update(buf, 0, read)
                            total += read
                        }
                        output.flush()
                        total
                    }
                    8 -> { // DEFLATED
                        val inflater = Inflater(true)
                        val inflaterStream = InflaterInputStream(countingStream, inflater, 16 * 1024)
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        try {
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = inflaterStream.read(buf)
                                if (read == -1) break
                                output.write(buf, 0, read)
                                crc.update(buf, 0, read)
                                total += read
                            }
                            output.flush()
                            total
                        } finally {
                            runCatching { inflaterStream.close() }
                            inflater.end()
                        }
                    }
                    else -> error("Unsupported ZIP compression method: ${entry.compressionMethod}")
                }
                check(written == entry.uncompressedSize) {
                    "Extracted size is wrong: $written of ${entry.uncompressedSize} bytes."
                }
                check(crc.value == expectedCrc32(zipUrl, lhBuf, dataEnd)) {
                    "CRC-32 check failed: the extracted file does not match the archive."
                }
                onProgress(1f)
                written
            }
        }
    }

    /** CRC-32 from the local header, or from the data descriptor behind the data when the header leaves it open. */
    private fun expectedCrc32(zipUrl: String, localHeader: ByteBuffer, dataEnd: Long): Long {
        val flags = localHeader.getShort(6).toInt()
        if (flags and DATA_DESCRIPTOR_FLAG == 0) return localHeader.getInt(14).toLong() and 0xFFFFFFFFL
        val descriptor = ByteBuffer.wrap(fetchRange(zipUrl, dataEnd + 1, dataEnd + 16)).order(ByteOrder.LITTLE_ENDIAN)
        val at = if (descriptor.getInt(0) == DATA_DESCRIPTOR_SIGNATURE) 4 else 0
        return descriptor.getInt(at).toLong() and 0xFFFFFFFFL
    }

    private fun resolveAndFetchLength(urlStr: String): Pair<String, Long> {
        var currentUrl = urlStr
        val headResult = runCatching {
            val (finalUrl, headConn) = openFollowingRedirects(currentUrl, method = "HEAD", rangeHeader = null)
            try {
                currentUrl = finalUrl
                val code = headConn.responseCode
                val enc = headConn.getHeaderField("Content-Encoding").orEmpty()
                if (code in 200..299 && !enc.equals("gzip", ignoreCase = true)) {
                    finalUrl to headConn.contentLengthLong
                } else {
                    finalUrl to -1L
                }
            } finally {
                headConn.disconnect()
            }
        }.getOrDefault(currentUrl to -1L)

        if (headResult.second > 0L) return headResult

        // Fallback: probe byte 0 via Range GET (works on CDNs that block HEAD or follow http->https)
        val (finalUrl, probeConn) = openFollowingRedirects(
            urlStr = headResult.first,
            method = "GET",
            rangeHeader = "bytes=0-0"
        )
        return try {
            val code = probeConn.responseCode
            require(code == HttpURLConnection.HTTP_PARTIAL || code == HttpURLConnection.HTTP_OK) {
                "Server returned HTTP $code for remote archive."
            }
            val contentRange = probeConn.getHeaderField("Content-Range")
            val totalFromRange = contentRange?.let {
                CONTENT_RANGE_TOTAL_REGEX.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull()
            }
            val len = totalFromRange ?: probeConn.contentLengthLong
            finalUrl to len
        } finally {
            probeConn.disconnect()
        }
    }

    private fun fetchRange(urlStr: String, start: Long, end: Long): ByteArray {
        if (end < start) return ByteArray(0)
        val expectedLen = end - start + 1L
        require(expectedLen <= MAX_METADATA_RANGE_BYTES) {
            "Requested metadata range ($expectedLen bytes) exceeds safety limit."
        }
        return streamRangeBlocking(urlStr, start, end) { stream ->
            val out = ByteArrayOutputStream(expectedLen.toInt().coerceAtMost(64 * 1024))
            val buf = ByteArray(16 * 1024)
            var totalRead = 0L
            while (true) {
                val toRead = minOf(buf.size.toLong(), expectedLen - totalRead + 1L).toInt()
                val read = stream.read(buf, 0, toRead)
                if (read == -1) break
                totalRead += read
                if (totalRead > expectedLen) {
                    error("Oversized HTTP range body: expected $expectedLen bytes for $start-$end.")
                }
                out.write(buf, 0, read)
            }
            if (totalRead != expectedLen) {
                error("Short HTTP range body: expected $expectedLen bytes, got $totalRead for $start-$end.")
            }
            out.toByteArray()
        }
    }

    private suspend fun <T> streamRangeSuspend(
        urlStr: String,
        start: Long,
        end: Long,
        block: suspend (InputStream) -> T
    ): T {
        val conn = openValidatedRangeConnection(urlStr, start, end)
        return try {
            BoundedInputStream(conn.inputStream, end - start + 1L).use { input -> block(input) }
        } finally {
            conn.disconnect()
        }
    }

    private fun <T> streamRangeBlocking(
        urlStr: String,
        start: Long,
        end: Long,
        block: (InputStream) -> T
    ): T {
        val conn = openValidatedRangeConnection(urlStr, start, end)
        return try {
            conn.inputStream.use(block)
        } finally {
            conn.disconnect()
        }
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val expectedBytes: Long
    ) : FilterInputStream(delegate) {
        private var readBytes = 0L

        override fun read(): Int {
            if (readBytes >= expectedBytes) {
                val extra = delegate.read()
                if (extra != -1) error("Oversized HTTP stream: exceeded $expectedBytes bytes.")
                return -1
            }
            val b = delegate.read()
            if (b != -1) readBytes++
            else if (readBytes < expectedBytes) error("Short HTTP stream: expected $expectedBytes bytes, got $readBytes.")
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (readBytes >= expectedBytes) {
                val extra = delegate.read()
                if (extra != -1) error("Oversized HTTP stream: exceeded $expectedBytes bytes.")
                return -1
            }
            val maxRead = minOf(len.toLong(), expectedBytes - readBytes).toInt()
            val n = delegate.read(b, off, maxRead)
            if (n > 0) readBytes += n
            else if (n == -1 && readBytes < expectedBytes) {
                error("Short HTTP stream: expected $expectedBytes bytes, got $readBytes.")
            }
            return n
        }
    }

    private fun openValidatedRangeConnection(urlStr: String, start: Long, end: Long): HttpURLConnection {
        require(start >= 0L && end >= start) { "Invalid range $start-$end" }
        val expectedLen = end - start + 1L
        val (_, conn) = openFollowingRedirects(urlStr, method = "GET", rangeHeader = "bytes=$start-$end")
        val code = conn.responseCode
        if (code == HttpURLConnection.HTTP_PARTIAL) {
            val contentRange = conn.getHeaderField("Content-Range")?.trim()
            val m = contentRange?.let { CONTENT_RANGE_INTERVAL_REGEX.matchEntire(it) }
            if (m == null) {
                conn.disconnect()
                error("Missing or malformed Content-Range '$contentRange' for bytes $start-$end.")
            }
            val rStart = m.groupValues[1].toLongOrNull()
            val rEnd = m.groupValues[2].toLongOrNull()
            val rTotal = if (m.groupValues[3] == "*") null else m.groupValues[3].toLongOrNull()
            val cl = conn.contentLengthLong
            if (rStart != start || rEnd != end || (rTotal != null && rTotal <= rEnd) || (cl >= 0L && cl != expectedLen)) {
                conn.disconnect()
                error("Invalid Content-Range '$contentRange' (Content-Length=$cl) for bytes $start-$end.")
            }
            return conn
        }
        if (code == HttpURLConnection.HTTP_OK && start == 0L) {
            val cl = conn.contentLengthLong
            if (cl in 0L..expectedLen && cl == expectedLen) {
                return conn
            }
            if (cl > expectedLen) {
                conn.disconnect()
                error("Oversized HTTP 200 response ($cl bytes) for bytes $start-$end.")
            }
            if (cl < 0L) {
                // Unknown Content-Length on HTTP 200 byte-0 request: reader enforces exact expectedLen ceiling.
                return conn
            }
            conn.disconnect()
            error("Short HTTP 200 response ($cl bytes) for bytes $start-$end.")
        }
        conn.disconnect()
        if (code == HttpURLConnection.HTTP_OK) {
            error("Server ignored Range request (HTTP 200).")
        } else {
            error("HTTP $code while fetching bytes $start-$end.")
        }
    }

    /**
     * Manually follows HTTP 301/302/303/307/308 redirects (including cross-protocol `http -> https`
     * used by Xiaomi CDNs) while preserving `Range` and `Accept-Encoding: identity`.
     */
    private fun openFollowingRedirects(
        urlStr: String,
        method: String,
        rangeHeader: String?
    ): Pair<String, HttpURLConnection> {
        var current = urlStr
        for (hop in 0 until MAX_REDIRECTS) {
            val parsedUrl = URL(current)
            val conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 45_000
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", "MiToolPlus/2.0 (Android)")
                if (rangeHeader != null) {
                    setRequestProperty("Range", rangeHeader)
                }
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    error("Redirect HTTP $code without Location header.")
                }
                current = secureRedirect(parsedUrl, URL(parsedUrl, location))
                continue
            }
            return current to conn
        }
        error("Too many HTTP redirects while reaching remote archive.")
    }
}
