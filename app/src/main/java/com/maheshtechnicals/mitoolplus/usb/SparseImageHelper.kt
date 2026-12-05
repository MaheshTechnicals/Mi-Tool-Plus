package com.maheshtechnicals.mitoolplus.usb

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Parses and resparses Android Sparse Images (`0xED26FF3A`) so massive partitions
 * such as `super.img` (4-7 GB) can be flashed over USB Fastboot respecting
 * the device's `getvar:max-download-size` limit with bounded memory usage.
 */
object SparseImageHelper {

    const val SPARSE_HEADER_MAGIC = 0xED26FF3A.toInt()
    const val CHUNK_TYPE_RAW = 0xCAC1
    const val CHUNK_TYPE_FILL = 0xCAC2
    const val CHUNK_TYPE_DONT_CARE = 0xCAC3
    const val CHUNK_TYPE_CRC32 = 0xCAC4

    private const val SPARSE_HEADER_SIZE = 28
    private const val CHUNK_HEADER_SIZE = 12

    data class SparseHeader(
        val magic: Int,
        val majorVersion: Int,
        val minorVersion: Int,
        val fileHeaderSize: Int,
        val chunkHeaderSize: Int,
        val blockSize: Long,
        val totalBlocks: Long,
        val totalChunks: Int,
        val imageChecksum: Int
    ) {
        val isValid: Boolean
            get() = magic == SPARSE_HEADER_MAGIC &&
                fileHeaderSize >= SPARSE_HEADER_SIZE &&
                chunkHeaderSize >= CHUNK_HEADER_SIZE &&
                blockSize >= 4096L &&
                blockSize % 4L == 0L
    }

    data class SparseChunkHeader(
        val chunkType: Int,
        val reserved: Int,
        val chunkSizeBlocks: Long,
        val totalSizeBytes: Long
    ) {
        val payloadBytes: Long get() = (totalSizeBytes - CHUNK_HEADER_SIZE).coerceAtLeast(0L)
    }

    data class SparseSlice(
        val file: File,
        val sizeBytes: Long,
        val sliceIndex: Int
    )

    fun isSparseFile(file: File): Boolean {
        if (!file.exists() || file.length() < SPARSE_HEADER_SIZE) return false
        return FileInputStream(file).use { stream ->
            val buf = ByteArray(SPARSE_HEADER_SIZE)
            val n = readFully(stream, buf)
            n == SPARSE_HEADER_SIZE && parseSparseHeader(buf).isValid
        }
    }

    fun parseSparseHeader(bytes: ByteArray): SparseHeader {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return SparseHeader(
            magic = bb.int,
            majorVersion = bb.short.toInt() and 0xFFFF,
            minorVersion = bb.short.toInt() and 0xFFFF,
            fileHeaderSize = bb.short.toInt() and 0xFFFF,
            chunkHeaderSize = bb.short.toInt() and 0xFFFF,
            blockSize = bb.int.toLong() and 0xFFFFFFFFL,
            totalBlocks = bb.int.toLong() and 0xFFFFFFFFL,
            totalChunks = bb.int,
            imageChecksum = bb.int
        )
    }

    fun parseChunkHeader(bytes: ByteArray): SparseChunkHeader {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return SparseChunkHeader(
            chunkType = bb.short.toInt() and 0xFFFF,
            reserved = bb.short.toInt() and 0xFFFF,
            chunkSizeBlocks = bb.int.toLong() and 0xFFFFFFFFL,
            totalSizeBytes = bb.int.toLong() and 0xFFFFFFFFL
        )
    }

    /**
     * Streams a large Android sparse image file into sequential resparse slice files in [workDir],
     * guaranteeing each slice stays strictly <= [maxSliceBytes]. Invokes [onSliceReady] for each
     * slice and immediately deletes each temporary slice file once the callback returns.
     */
    suspend fun streamResparesedSlices(
        sourceFile: File,
        maxSliceBytes: Long,
        workDir: File,
        onSliceReady: suspend (SparseSlice) -> Unit
    ) {
        workDir.mkdirs()
        val limit = maxSliceBytes.coerceAtLeast(16 * 1024 * 1024L) - 64 * 1024L

        BufferedInputStream(FileInputStream(sourceFile), 64 * 1024).use { input ->
            val hdrBuf = ByteArray(SPARSE_HEADER_SIZE)
            require(readFully(input, hdrBuf) == SPARSE_HEADER_SIZE) { "Truncated sparse image header" }
            val hdr = parseSparseHeader(hdrBuf)
            require(hdr.isValid) { "Not a valid Android sparse image" }
            if (hdr.fileHeaderSize > SPARSE_HEADER_SIZE) {
                skipExact(input, (hdr.fileHeaderSize - SPARSE_HEADER_SIZE).toLong())
            }

            var sliceIndex = 0
            var currentFile = File(workDir, "resparse_${sliceIndex}.simg")
            var out = FileOutputStream(currentFile)
            out.write(ByteArray(SPARSE_HEADER_SIZE))

            var sliceChunks = 0
            var sliceBytesWritten = SPARSE_HEADER_SIZE.toLong()
            var emittedBlocksBeforeSlice = 0L

            val chunkHdrBuf = ByteArray(CHUNK_HEADER_SIZE)
            val copyBuf = ByteArray(64 * 1024)

            for (c in 0 until hdr.totalChunks) {
                val readN = readFully(input, chunkHdrBuf)
                if (readN < CHUNK_HEADER_SIZE) break
                val chunk = parseChunkHeader(chunkHdrBuf)
                if (hdr.chunkHeaderSize > CHUNK_HEADER_SIZE) {
                    skipExact(input, (hdr.chunkHeaderSize - CHUNK_HEADER_SIZE).toLong())
                }

                val chunkPayloadLen = chunk.payloadBytes
                val chunkWireSize = CHUNK_HEADER_SIZE.toLong() + chunkPayloadLen

                if (sliceChunks > 0 && sliceBytesWritten + chunkWireSize > limit) {
                    out.flush()
                    out.close()
                    writeSparseHeaderInPlace(
                        file = currentFile,
                        blockSize = hdr.blockSize,
                        totalBlocks = hdr.totalBlocks,
                        totalChunks = sliceChunks
                    )
                    try {
                        onSliceReady(SparseSlice(currentFile, currentFile.length(), sliceIndex))
                    } finally {
                        currentFile.delete()
                    }
                    sliceIndex++
                    currentFile = File(workDir, "resparse_${sliceIndex}.simg")
                    out = FileOutputStream(currentFile)
                    out.write(ByteArray(SPARSE_HEADER_SIZE))
                    sliceChunks = 0
                    sliceBytesWritten = SPARSE_HEADER_SIZE.toLong()
                    if (emittedBlocksBeforeSlice > 0L) {
                        val skipChunk = buildDontCareChunk(emittedBlocksBeforeSlice)
                        out.write(skipChunk)
                        sliceChunks++
                        sliceBytesWritten += skipChunk.size
                    }
                }

                // Write chunk header + stream payload directly (zero giant buffer allocation)
                out.write(encodeChunkHeader(chunk.chunkType, chunk.reserved, chunk.chunkSizeBlocks, chunkWireSize))
                var remaining = chunkPayloadLen
                while (remaining > 0) {
                    val toRead = minOf(copyBuf.size.toLong(), remaining).toInt()
                    val n = input.read(copyBuf, 0, toRead)
                    if (n <= 0) break
                    out.write(copyBuf, 0, n)
                    remaining -= n
                }

                sliceChunks++
                sliceBytesWritten += chunkWireSize
                emittedBlocksBeforeSlice += chunk.chunkSizeBlocks
            }

            out.flush()
            out.close()
            if (sliceChunks > 0) {
                writeSparseHeaderInPlace(
                    file = currentFile,
                    blockSize = hdr.blockSize,
                    totalBlocks = hdr.totalBlocks,
                    totalChunks = sliceChunks
                )
                try {
                    onSliceReady(SparseSlice(currentFile, currentFile.length(), sliceIndex))
                } finally {
                    currentFile.delete()
                }
            } else {
                currentFile.delete()
            }
        }
    }

    /** Builds a synthetic valid Android sparse image in memory (useful for tests & small raw chunks). */
    fun buildSparseHeaderBytes(
        blockSize: Long,
        totalBlocks: Long,
        totalChunks: Int
    ): ByteArray {
        val bb = ByteBuffer.allocate(SPARSE_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(SPARSE_HEADER_MAGIC)
        bb.putShort(1) // major
        bb.putShort(0) // minor
        bb.putShort(SPARSE_HEADER_SIZE.toShort())
        bb.putShort(CHUNK_HEADER_SIZE.toShort())
        bb.putInt(blockSize.toInt())
        bb.putInt(totalBlocks.toInt())
        bb.putInt(totalChunks)
        bb.putInt(0)
        return bb.array()
    }

    fun encodeChunkHeader(
        chunkType: Int,
        reserved: Int,
        chunkSizeBlocks: Long,
        totalSizeBytes: Long
    ): ByteArray {
        val bb = ByteBuffer.allocate(CHUNK_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(chunkType.toShort())
        bb.putShort(reserved.toShort())
        bb.putInt(chunkSizeBlocks.toInt())
        bb.putInt(totalSizeBytes.toInt())
        return bb.array()
    }

    private fun buildDontCareChunk(blocks: Long): ByteArray =
        encodeChunkHeader(CHUNK_TYPE_DONT_CARE, 0, blocks, CHUNK_HEADER_SIZE.toLong())

    private fun writeSparseHeaderInPlace(
        file: File,
        blockSize: Long,
        totalBlocks: Long,
        totalChunks: Int
    ) {
        java.io.RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.write(buildSparseHeaderBytes(blockSize, totalBlocks, totalChunks))
        }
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

    private fun skipExact(stream: InputStream, count: Long) {
        val buf = ByteArray(8192)
        var rem = count
        while (rem > 0) {
            val n = stream.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (n < 0) break
            rem -= n
        }
    }
}
