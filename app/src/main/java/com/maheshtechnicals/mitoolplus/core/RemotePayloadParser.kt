package com.maheshtechnicals.mitoolplus.core

import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import com.maheshtechnicals.mitoolplus.data.model.PayloadExtent
import com.maheshtechnicals.mitoolplus.data.model.PayloadInstallOp
import com.maheshtechnicals.mitoolplus.data.model.RemotePayloadPartition
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale

data class ParsedPayloadHeader(
    val formatVersion: Long,
    val manifestSize: Long,
    val metadataSignatureSize: Long,
    val blobsOffsetInPayload: Long
)

data class ParsedPayloadManifest(
    val blockSize: Int,
    val minorVersion: Int,
    val securityPatchLevel: String,
    val partitions: List<RemotePayloadPartition>
)

data class PayloadExtractResult(
    val bytesWritten: Long,
    val sha256Hex: String,
    val sha256Verified: Boolean
)

/**
 * Parses and streams Android A/B OTA `payload.bin` (CrAU v2) manifests and partition images
 * over HTTP Range requests with zero full-archive download and SHA-256 verification.
 */
object RemotePayloadParser {

    const val MAGIC = "CrAU"
    const val HEADER_BYTES = 24

    // AOSP update_metadata.proto InstallOperation.Type values
    const val OP_REPLACE = 0
    const val OP_REPLACE_BZ = 1
    const val OP_MOVE = 2
    const val OP_BSDIFF = 3
    const val OP_SOURCE_COPY = 4
    const val OP_SOURCE_BSDIFF = 5
    const val OP_ZERO = 6
    const val OP_DISCARD = 7
    const val OP_REPLACE_XZ = 8
    const val OP_PUFFDIFF = 9
    const val OP_BROTLI_BSDIFF = 10
    const val OP_ZUCCHINI = 11
    const val OP_LZ4DIFF_BSDIFF = 12
    const val OP_LZ4DIFF_PUFFDIFF = 13
    const val OP_REPLACE_ZSTD = 14

    fun isCrAuHeader(header: ByteArray): Boolean {
        return header.size >= 4 &&
            header[0] == 'C'.code.toByte() &&
            header[1] == 'r'.code.toByte() &&
            header[2] == 'A'.code.toByte() &&
            header[3] == 'U'.code.toByte()
    }

    fun parseHeader(header: ByteArray): ParsedPayloadHeader {
        require(header.size >= HEADER_BYTES) { "Payload header shorter than $HEADER_BYTES bytes." }
        require(isCrAuHeader(header)) { "Not a valid Android OTA payload.bin (missing CrAU magic)." }
        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val version = buf.getLong(4)
        require(version == 2L) { "Unsupported OTA payload format version: $version (expected v2)." }
        val manifestSize = buf.getLong(12)
        val metadataSigSize = buf.getInt(20).toLong() and 0xFFFFFFFFL
        require(manifestSize in 1L..32_000_000L) { "Invalid payload manifest size: $manifestSize" }
        return ParsedPayloadHeader(
            formatVersion = version,
            manifestSize = manifestSize,
            metadataSignatureSize = metadataSigSize,
            blobsOffsetInPayload = HEADER_BYTES.toLong() + manifestSize + metadataSigSize
        )
    }

    fun parseManifest(manifestBytes: ByteArray): ParsedPayloadManifest {
        var blockSize = 4096
        var minorVersion = 0
        var securityPatch = ""
        val partitions = mutableListOf<RemotePayloadPartition>()

        val reader = ProtoReader(manifestBytes)
        while (reader.hasRemaining()) {
            val tag = reader.readTag() ?: break
            val field = tag ushr 3
            val wire = tag and 0x07
            when (field) {
                3 -> blockSize = reader.readVarint().toInt().coerceAtLeast(512)
                12 -> minorVersion = reader.readVarint().toInt()
                13 -> {
                    val partBytes = reader.readBytes()
                    partitions.add(parsePartitionUpdate(partBytes, minorVersion, blockSize))
                }
                18 -> securityPatch = String(reader.readBytes(), Charsets.UTF_8)
                else -> reader.skipField(wire)
            }
        }

        // Put high-value user/boot images first while preserving remaining alphabetical order
        val priority = listOf("init_boot", "boot", "vendor_boot", "recovery", "dtbo", "vbmeta", "vbmeta_system")
        // A repeated name would break the list keys and is meaningless anyway: keep the first.
        val sorted = partitions.distinctBy { it.partitionName }.sortedWith(
            compareBy<RemotePayloadPartition> {
                val idx = priority.indexOf(it.partitionName)
                if (idx >= 0) idx else priority.size
            }.thenBy { it.partitionName }
        )

        return ParsedPayloadManifest(
            blockSize = blockSize,
            minorVersion = minorVersion,
            securityPatchLevel = securityPatch,
            partitions = sorted
        )
    }

    private fun parsePartitionUpdate(
        bytes: ByteArray,
        minorVersion: Int,
        blockSize: Int
    ): RemotePayloadPartition {
        var name = ""
        var newSize = 0L
        var newHashHex = ""
        val ops = mutableListOf<PayloadInstallOp>()

        val reader = ProtoReader(bytes)
        while (reader.hasRemaining()) {
            val tag = reader.readTag() ?: break
            val field = tag ushr 3
            val wire = tag and 0x07
            when (field) {
                1 -> name = String(reader.readBytes(), Charsets.UTF_8)
                7 -> {
                    val info = parsePartitionInfo(reader.readBytes())
                    newSize = info.first
                    newHashHex = info.second
                }
                8 -> ops.add(parseInstallOp(reader.readBytes()))
                else -> reader.skipField(wire)
            }
        }

        val estimatedSize = if (newSize > 0L) {
            newSize
        } else {
            ops.flatMap { it.dstExtents }
                .maxOfOrNull { (it.startBlock + it.numBlocks) * blockSize.toLong() } ?: 0L
        }
        val compressedTotal = ops.sumOf { it.dataLength }
        val opTypes = ops.map { it.type }.toSet()
        val hasDeltaOp = minorVersion != 0 || opTypes.any { it !in SUPPORTED_FULL_OPS }

        val codecLabel = when {
            hasDeltaOp -> "DELTA (Base req)"
            opTypes.contains(OP_REPLACE_ZSTD) -> "ZSTD"
            opTypes.contains(OP_REPLACE_XZ) -> "XZ"
            opTypes.contains(OP_REPLACE_BZ) -> "BZIP2"
            opTypes.contains(OP_REPLACE) -> "RAW"
            else -> "ZERO"
        }

        return RemotePayloadPartition(
            partitionName = name,
            sizeBytes = estimatedSize,
            compressedSizeBytes = compressedTotal,
            sha256Hex = newHashHex,
            operationSummary = "$codecLabel · ${ops.size} ${if (ops.size == 1) "op" else "ops"}",
            isDeltaOnly = hasDeltaOp,
            operations = ops
        )
    }

    private fun parsePartitionInfo(bytes: ByteArray): Pair<Long, String> {
        var size = 0L
        var hashHex = ""
        val reader = ProtoReader(bytes)
        while (reader.hasRemaining()) {
            val tag = reader.readTag() ?: break
            val field = tag ushr 3
            val wire = tag and 0x07
            when (field) {
                1 -> size = reader.readVarint()
                2 -> hashHex = reader.readBytes().toHexLower()
                else -> reader.skipField(wire)
            }
        }
        return size to hashHex
    }

    private fun parseInstallOp(bytes: ByteArray): PayloadInstallOp {
        var type = 0
        var dataOffset = 0L
        var dataLength = 0L
        val extents = mutableListOf<PayloadExtent>()
        var dataShaHex = ""

        val reader = ProtoReader(bytes)
        while (reader.hasRemaining()) {
            val tag = reader.readTag() ?: break
            val field = tag ushr 3
            val wire = tag and 0x07
            when (field) {
                1 -> type = reader.readVarint().toInt()
                2 -> dataOffset = reader.readVarint()
                3 -> dataLength = reader.readVarint()
                6 -> extents.add(parseExtent(reader.readBytes()))
                8 -> dataShaHex = reader.readBytes().toHexLower()
                else -> reader.skipField(wire)
            }
        }
        return PayloadInstallOp(
            type = type,
            dataOffset = dataOffset,
            dataLength = dataLength,
            dstExtents = extents,
            dataSha256Hex = dataShaHex
        )
    }

    private fun parseExtent(bytes: ByteArray): PayloadExtent {
        var startBlock = 0L
        var numBlocks = 0L
        val reader = ProtoReader(bytes)
        while (reader.hasRemaining()) {
            val tag = reader.readTag() ?: break
            val field = tag ushr 3
            val wire = tag and 0x07
            when (field) {
                1 -> startBlock = reader.readVarint()
                2 -> numBlocks = reader.readVarint()
                else -> reader.skipField(wire)
            }
        }
        return PayloadExtent(startBlock = startBlock, numBlocks = numBlocks)
    }

    /**
     * Streams all [PayloadInstallOp] blobs for [partition] over HTTP Range requests (coalescing
     * contiguous blob runs into single HTTP Range streams for maximum speed) and writes the
     * reconstructed image to [output], capped at [partition.sizeBytes] and SHA-256 verified.
     */
    suspend fun extractPartition(
        partition: RemotePayloadPartition,
        blockSize: Int,
        payloadBlobsFileOffset: Long,
        output: OutputStream,
        onProgress: (Float) -> Unit,
        rangeStreamer: suspend (start: Long, endInclusive: Long, block: suspend (InputStream) -> Unit) -> Unit
    ): PayloadExtractResult {
        require(!partition.isDeltaOnly) {
            "Partition '${partition.partitionName}' uses incremental delta operations and requires the base image (use a Full Recovery ROM)."
        }

        val targetTotalSize = partition.sizeBytes
        val partitionDigest = MessageDigest.getInstance("SHA-256")
        var currentPos = 0L
        val zeroChunk = ByteArray(16 * 1024)

        fun writeVerified(buf: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            val allowed = if (targetTotalSize > 0L) {
                minOf(len.toLong(), (targetTotalSize - currentPos).coerceAtLeast(0L)).toInt()
            } else {
                len
            }
            if (allowed <= 0) return
            output.write(buf, off, allowed)
            partitionDigest.update(buf, off, allowed)
            currentPos += allowed
            if (targetTotalSize > 0L) {
                onProgress((currentPos.toFloat() / targetTotalSize.toFloat()).coerceIn(0f, 1f))
            }
        }

        fun writeZeroGap(byteCount: Long) {
            var remaining = if (targetTotalSize > 0L) {
                minOf(byteCount, (targetTotalSize - currentPos).coerceAtLeast(0L))
            } else {
                byteCount
            }
            while (remaining > 0L) {
                val n = minOf(remaining, zeroChunk.size.toLong()).toInt()
                writeVerified(zeroChunk, 0, n)
                remaining -= n
            }
        }

        // Order ops by destination start block so output writes strictly forward
        val orderedOps = partition.operations.sortedBy { it.dstExtents.firstOrNull()?.startBlock ?: Long.MAX_VALUE }

        // Group ops into runs where data-bearing ops have contiguous payload offsets (<= 24 MB per span or contiguous)
        var idx = 0
        while (idx < orderedOps.size) {
            currentCoroutineContext().ensureActive()
            val op = orderedOps[idx]

            if (op.type == OP_ZERO || op.type == OP_DISCARD || op.dataLength == 0L) {
                for (ext in op.dstExtents) {
                    val startByte = ext.startBlock * blockSize.toLong()
                    if (startByte > currentPos) writeZeroGap(startByte - currentPos)
                    writeZeroGap(ext.numBlocks * blockSize.toLong())
                }
                idx++
                continue
            }

            // Collect contiguous data operations (up to 64 MB per span) into one HTTP Range stream
            val batch = mutableListOf(op)
            var nextExpectedOffset = op.dataOffset + op.dataLength
            val batchStartOffset = op.dataOffset
            var j = idx + 1
            while (j < orderedOps.size) {
                val cand = orderedOps[j]
                if (cand.type == OP_ZERO || cand.type == OP_DISCARD || cand.dataLength == 0L) break
                if (cand.dataOffset != nextExpectedOffset) break
                if ((nextExpectedOffset + cand.dataLength) - batchStartOffset > 64L * 1024L * 1024L) break
                batch.add(cand)
                nextExpectedOffset += cand.dataLength
                j++
            }

            val rangeStart = payloadBlobsFileOffset + op.dataOffset
            val rangeEnd = payloadBlobsFileOffset + nextExpectedOffset - 1L

            rangeStreamer(rangeStart, rangeEnd) { httpStream ->
                for (bOp in batch) {
                    currentCoroutineContext().ensureActive()
                    processSingleOpFromStream(
                        op = bOp,
                        rawStream = httpStream,
                        blockSize = blockSize,
                        currentPosProvider = { currentPos },
                        onZeroGap = ::writeZeroGap,
                        onWrite = ::writeVerified
                    )
                }
            }
            idx = j
        }

        if (targetTotalSize > 0L && currentPos < targetTotalSize) {
            writeZeroGap(targetTotalSize - currentPos)
        }
        output.flush()
        onProgress(1f)

        val actualShaHex = partitionDigest.digest().toHexLower()
        val expectedSha = partition.sha256Hex.lowercase(Locale.US)
        val hasExpected = expectedSha.isNotBlank()
        if (hasExpected && actualShaHex != expectedSha) {
            error("SHA-256 verification failed for ${partition.partitionName}.img (expected ${expectedSha.take(12)}…, got ${actualShaHex.take(12)}…)")
        }

        return PayloadExtractResult(
            bytesWritten = currentPos,
            sha256Hex = actualShaHex,
            sha256Verified = hasExpected
        )
    }

    private suspend fun processSingleOpFromStream(
        op: PayloadInstallOp,
        rawStream: InputStream,
        blockSize: Int,
        currentPosProvider: () -> Long,
        onZeroGap: (Long) -> Unit,
        onWrite: (ByteArray, Int, Int) -> Unit
    ) {
        val opDigest = if (op.dataSha256Hex.isNotBlank()) MessageDigest.getInstance("SHA-256") else null
        val bounded = BoundedDigestInputStream(rawStream, op.dataLength, opDigest)

        val decompressedStream: InputStream = when (op.type) {
            OP_REPLACE -> bounded
            OP_REPLACE_BZ -> BZip2CompressorInputStream(bounded)
            OP_REPLACE_XZ -> XZInputStream(bounded)
            OP_REPLACE_ZSTD -> ZstdInputStreamNoFinalizer(bounded)
            else -> error("Unsupported payload operation type: ${op.type}")
        }

        val ioBuf = ByteArray(16 * 1024)
        val extents = op.dstExtents.ifEmpty {
            listOf(PayloadExtent(startBlock = currentPosProvider() / blockSize, numBlocks = Long.MAX_VALUE / blockSize))
        }

        try {
            if (extents.size == 1 && extents[0].numBlocks >= Long.MAX_VALUE / blockSize) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = decompressedStream.read(ioBuf)
                    if (n == -1) break
                    onWrite(ioBuf, 0, n)
                }
            } else {
                for (ext in extents) {
                    val startByte = ext.startBlock * blockSize.toLong()
                    val cur = currentPosProvider()
                    if (startByte > cur) {
                        onZeroGap(startByte - cur)
                    } else if (startByte < cur) {
                        error("Non-sequential out-of-order extent in payload (${ext.startBlock})")
                    }

                    var extRemaining = ext.numBlocks * blockSize.toLong()
                    while (extRemaining > 0L) {
                        currentCoroutineContext().ensureActive()
                        val toRead = minOf(extRemaining, ioBuf.size.toLong()).toInt()
                        val n = decompressedStream.read(ioBuf, 0, toRead)
                        if (n == -1) break
                        onWrite(ioBuf, 0, n)
                        extRemaining -= n
                    }
                }
            }
        } finally {
            // BoundedDigestInputStream.close() is a no-op so outer rawStream stays open,
            // while Zstd/XZ/BZ2 internal buffers & native streams are freed cleanly.
            bounded.drainRemaining()
            if (decompressedStream !== bounded) {
                runCatching { decompressedStream.close() }
            }
        }

        if (opDigest != null) {
            val actualOpSha = opDigest.digest().toHexLower()
            if (actualOpSha != op.dataSha256Hex.lowercase(Locale.US)) {
                error("Blob SHA-256 mismatch at payload offset ${op.dataOffset}")
            }
        }
    }

    private class BoundedDigestInputStream(
        source: InputStream,
        private var remaining: Long,
        private val digest: MessageDigest?
    ) : FilterInputStream(source) {

        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = super.read()
            if (b >= 0) {
                remaining--
                digest?.update(b.toByte())
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val maxRead = minOf(len.toLong(), remaining).toInt()
            val n = super.read(b, off, maxRead)
            if (n > 0) {
                remaining -= n
                digest?.update(b, off, n)
            }
            return n
        }

        override fun close() {
            // Keep underlying coalesced HTTP InputStream open for subsequent batch ops
        }

        fun drainRemaining() {
            if (remaining <= 0L) return
            val trash = ByteArray(4096)
            while (remaining > 0L) {
                val n = read(trash, 0, minOf(trash.size.toLong(), remaining).toInt())
                if (n <= 0) break
            }
        }
    }

    private class ProtoReader(private val data: ByteArray) {
        private var pos = 0

        fun hasRemaining(): Boolean = pos < data.size

        fun readTag(): Int? {
            if (pos >= data.size) return null
            return readVarint().toInt()
        }

        fun readVarint(): Long {
            var shift = 0
            var result = 0L
            while (pos < data.size && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            error("Truncated protobuf varint")
        }

        fun readBytes(): ByteArray {
            val len = readVarint().toInt()
            require(len >= 0 && pos + len <= data.size) { "Truncated protobuf bytes ($len)" }
            val out = data.copyOfRange(pos, pos + len)
            pos += len
            return out
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> pos = (pos + 8).coerceAtMost(data.size)
                2 -> {
                    val len = readVarint().toInt().coerceAtLeast(0)
                    pos = (pos + len).coerceAtMost(data.size)
                }
                5 -> pos = (pos + 4).coerceAtMost(data.size)
                else -> error("Unsupported protobuf wire type: $wireType")
            }
        }
    }

    private fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it) }

    private val SUPPORTED_FULL_OPS = setOf(
        OP_REPLACE,
        OP_REPLACE_BZ,
        OP_REPLACE_XZ,
        OP_REPLACE_ZSTD,
        OP_ZERO,
        OP_DISCARD
    )
}
