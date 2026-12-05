package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.RemoteZipEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Native Kotlin port of fcetool: inspects and extracts individual files (e.g. boot.img,
 * init_boot.img, vbmeta.img) from remote Xiaomi firmware ZIP archives using HTTP Range
 * requests without downloading the entire multi-GB archive.
 */
class RemoteZipExtractor {

    companion object {
        private const val EOCD_SIGNATURE = 0x06054b50
        private const val CENTRAL_DIR_SIGNATURE = 0x02014b50
        private const val LOCAL_HEADER_SIGNATURE = 0x04034b50
        private const val TAIL_FETCH_SIZE = 65_557L
        private val CONTENT_RANGE_TOTAL_REGEX = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)

        internal fun parseCentralDirectoryBytes(cd: ByteArray): List<RemoteZipEntry> {
            val entries = mutableListOf<RemoteZipEntry>()
            val buf = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 0
            while (pos + 46 <= cd.size) {
                if (buf.getInt(pos) != CENTRAL_DIR_SIGNATURE) break
                val method = buf.getShort(pos + 10).toInt() and 0xFFFF
                val compSize = buf.getInt(pos + 20).toLong() and 0xFFFFFFFFL
                val uncompSize = buf.getInt(pos + 24).toLong() and 0xFFFFFFFFL
                val nameLen = buf.getShort(pos + 28).toInt() and 0xFFFF
                val extraLen = buf.getShort(pos + 30).toInt() and 0xFFFF
                val commentLen = buf.getShort(pos + 32).toInt() and 0xFFFF
                val localOffset = buf.getInt(pos + 42).toLong() and 0xFFFFFFFFL

                if (pos + 46 + nameLen > cd.size) break
                val name = String(cd, pos + 46, nameLen, Charsets.UTF_8)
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
            return entries
        }

        internal fun findEocdOffsetInTail(data: ByteArray): Int {
            for (i in data.size - 22 downTo 0) {
                val sig = ByteBuffer.wrap(data, i, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (sig == EOCD_SIGNATURE) return i
            }
            return -1
        }
    }

    suspend fun listRemoteZipEntries(zipUrl: String): Result<List<RemoteZipEntry>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val contentLength = fetchContentLength(zipUrl)
                require(contentLength > 22) { "Remote server did not return a valid ZIP size." }

                val tailStart = maxOf(0L, contentLength - TAIL_FETCH_SIZE)
                val tailBytes = fetchRange(zipUrl, tailStart, contentLength - 1)

                val eocdOffset = findEocdOffsetInTail(tailBytes)
                require(eocdOffset >= 0) { "ZIP End-of-Central-Directory record not found." }

                val eocdBuf = ByteBuffer.wrap(tailBytes, eocdOffset, tailBytes.size - eocdOffset)
                    .slice()
                    .order(ByteOrder.LITTLE_ENDIAN)

                val cdSize = eocdBuf.getInt(12).toLong() and 0xFFFFFFFFL
                val cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL
                require(cdSize > 0 && cdOffset + cdSize <= contentLength) {
                    "Invalid ZIP central directory bounds (ZIP64 archives >4 GB require 64-bit EOCD)."
                }

                val cdBytes = fetchRange(zipUrl, cdOffset, cdOffset + cdSize - 1)
                require(cdBytes.size >= 4 && ByteBuffer.wrap(cdBytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int == CENTRAL_DIR_SIGNATURE) {
                    "Server did not return a valid ZIP Central Directory (HTTP Range may not be supported)."
                }
                parseCentralDirectoryBytes(cdBytes)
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
            val dataEnd = dataStart + entry.compressedSize - 1

            streamRange(zipUrl, dataStart, dataEnd) { rawStream ->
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

                when (entry.compressionMethod) {
                    0 -> { // STORED
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val read = countingStream.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                            total += read
                        }
                        output.flush()
                        onProgress(1f)
                        total
                    }
                    8 -> { // DEFLATED
                        val inflater = Inflater(true)
                        val inflaterStream = InflaterInputStream(countingStream, inflater, 16 * 1024)
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        try {
                            while (true) {
                                val read = inflaterStream.read(buf)
                                if (read == -1) break
                                output.write(buf, 0, read)
                                total += read
                            }
                            output.flush()
                            onProgress(1f)
                            total
                        } finally {
                            runCatching { inflaterStream.close() }
                            inflater.end()
                        }
                    }
                    else -> error("Unsupported ZIP compression method: ${entry.compressionMethod}")
                }
            }
        }
    }

    private fun fetchContentLength(urlStr: String): Long {
        val headConn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
        }
        val headLength = try {
            val code = headConn.responseCode
            if (code in 200..299) headConn.contentLengthLong else -1L
        } catch (_: Exception) {
            -1L
        } finally {
            headConn.disconnect()
        }
        if (headLength > 0L) return headLength

        // Fallback: probe 1 byte via Range GET (works on CDNs that disallow HEAD)
        val probeConn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=0-0")
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
        }
        return try {
            val code = probeConn.responseCode
            require(code == HttpURLConnection.HTTP_PARTIAL || code == HttpURLConnection.HTTP_OK) {
                "Server returned HTTP $code for remote archive."
            }
            val contentRange = probeConn.getHeaderField("Content-Range")
            val totalFromRange = contentRange?.let {
                CONTENT_RANGE_TOTAL_REGEX.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull()
            }
            totalFromRange ?: probeConn.contentLengthLong
        } finally {
            probeConn.disconnect()
        }
    }

    private fun fetchRange(urlStr: String, start: Long, end: Long): ByteArray {
        if (end < start) return ByteArray(0)
        return streamRange(urlStr, start, end) { stream ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = stream.read(buf)
                if (read == -1) break
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun <T> streamRange(
        urlStr: String,
        start: Long,
        end: Long,
        block: (InputStream) -> T
    ): T {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=$start-$end")
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        return try {
            val code = conn.responseCode
            require(code == HttpURLConnection.HTTP_PARTIAL || (code == HttpURLConnection.HTTP_OK && start == 0L)) {
                if (code == HttpURLConnection.HTTP_OK) {
                    "Server ignored Range request (HTTP 200)."
                } else {
                    "HTTP $code while fetching bytes $start-$end."
                }
            }
            conn.inputStream.use(block)
        } finally {
            conn.disconnect()
        }
    }
}
