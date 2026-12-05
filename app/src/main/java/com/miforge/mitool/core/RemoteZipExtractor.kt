package com.miforge.mitool.core

import com.miforge.mitool.data.model.RemoteZipEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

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
    }

    suspend fun listRemoteZipEntries(zipUrl: String): Result<List<RemoteZipEntry>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val contentLength = fetchContentLength(zipUrl)
                require(contentLength > 22) { "Remote server did not return a valid ZIP size." }

                val tailStart = maxOf(0L, contentLength - TAIL_FETCH_SIZE)
                val tailBytes = fetchRange(zipUrl, tailStart, contentLength - 1)

                val eocdOffset = findEocdOffset(tailBytes)
                require(eocdOffset >= 0) { "ZIP End-of-Central-Directory record not found." }

                val eocdBuf = ByteBuffer.wrap(tailBytes, eocdOffset, tailBytes.size - eocdOffset)
                    .slice()
                    .order(ByteOrder.LITTLE_ENDIAN)

                val cdSize = eocdBuf.getInt(12).toLong() and 0xFFFFFFFFL
                val cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL
                require(cdSize > 0 && cdOffset + cdSize <= contentLength) {
                    "Invalid ZIP central directory bounds."
                }

                val cdBytes = fetchRange(zipUrl, cdOffset, cdOffset + cdSize - 1)
                parseCentralDirectory(cdBytes)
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
            val lhBuf = ByteBuffer.wrap(localHeader).order(ByteOrder.LITTLE_ENDIAN)
            require(lhBuf.getInt(0) == LOCAL_HEADER_SIGNATURE) { "Invalid ZIP local file header." }

            val nameLen = lhBuf.getShort(26).toInt() and 0xFFFF
            val extraLen = lhBuf.getShort(28).toInt() and 0xFFFF
            val dataStart = entry.localHeaderOffset + 30L + nameLen + extraLen
            val dataEnd = dataStart + entry.compressedSize - 1

            val compressedData = fetchRange(zipUrl, dataStart, dataEnd, onProgress)

            when (entry.compressionMethod) {
                0 -> { // STORED
                    output.write(compressedData)
                    output.flush()
                    compressedData.size.toLong()
                }
                8 -> { // DEFLATED
                    val inflater = Inflater(true)
                    inflater.setInput(compressedData)
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    try {
                        while (!inflater.finished()) {
                            val count = inflater.inflate(buffer)
                            if (count == 0 && inflater.needsInput()) break
                            output.write(buffer, 0, count)
                            total += count
                        }
                        output.flush()
                    } finally {
                        inflater.end()
                    }
                    total
                }
                else -> error("Unsupported ZIP compression method: ${entry.compressionMethod}")
            }
        }
    }

    private fun fetchContentLength(urlStr: String): Long {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
        }
        return try {
            conn.connect()
            conn.contentLengthLong
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchRange(
        urlStr: String,
        start: Long,
        end: Long,
        onProgress: (Float) -> Unit = {}
    ): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=$start-$end")
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        return try {
            val expected = (end - start + 1).coerceAtLeast(1L)
            val stream = conn.inputStream
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var downloaded = 0L
            while (true) {
                val read = stream.read(buf)
                if (read == -1) break
                out.write(buf, 0, read)
                downloaded += read
                onProgress((downloaded.toFloat() / expected.toFloat()).coerceIn(0f, 1f))
            }
            out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    private fun findEocdOffset(data: ByteArray): Int {
        for (i in data.size - 22 downTo 0) {
            val sig = ByteBuffer.wrap(data, i, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (sig == EOCD_SIGNATURE) return i
        }
        return -1
    }

    private fun parseCentralDirectory(cd: ByteArray): List<RemoteZipEntry> {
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
}
