/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.fastboot

import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object SparseChunkHelper {

    const val SPARSE_MAGIC = 0xed26ff3a.toInt()
    const val CHUNK_TYPE_RAW = 0xCAC1.toShort()
    const val CHUNK_TYPE_FILL = 0xCAC2.toShort()
    const val CHUNK_TYPE_DONT_CARE = 0xCAC3.toShort()
    const val CHUNK_TYPE_CRC32 = 0xCAC4.toShort()

    const val DEFAULT_MAX_CHUNK_BYTES = 512 * 1024 * 1024L
    const val BLOCK_SIZE = 4096L

    data class PlannedChunk(
        val chunkType: Short,
        val chunkBlocks: Long,
        val totalSz: Long,
        val dataStreamOffset: Long,
        val dataLength: Long
    )

    data class SparseSlicePlan(
        val sliceIndex: Int,
        val startBlock: Long,
        val sliceBlocks: Long,
        val blkSz: Long,
        val chunks: List<PlannedChunk>,
        val wireBytes: Long
    )

    fun isSparse(headerBytes: ByteArray): Boolean {
        if (headerBytes.size < 4) return false
        val buffer = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        return buffer.int == SPARSE_MAGIC
    }

    private data class SparseHeader(
        val fileHeaderSize: Int,
        val chunkHeaderSize: Int,
        val blockSize: Long,
        val totalBlocks: Long,
        val chunkCount: Long
    )

    private fun parseSparseHeader(bytes: ByteArray): SparseHeader {
        require(bytes.size >= 28 && isSparse(bytes)) { "Invalid Android sparse header: truncated or missing magic" }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.int
        val majorVersion = buffer.short.toInt() and 0xFFFF
        buffer.short // minor version
        val fileSize = buffer.short.toInt() and 0xFFFF
        val chunkSize = buffer.short.toInt() and 0xFFFF
        val blockSize = buffer.int.toLong() and 0xFFFFFFFFL
        val totalBlocks = buffer.int.toLong() and 0xFFFFFFFFL
        val chunks = buffer.int.toLong() and 0xFFFFFFFFL
        require(majorVersion == 1 && fileSize >= 28 && chunkSize == 12 && blockSize % 4 == 0L) {
            "Invalid Android sparse header: unsupported version or header sizes"
        }
        require(blockSize > 0 && totalBlocks > 0) { "Invalid Android sparse header: expanded image size is zero" }
        require(chunks > 0 && totalBlocks <= Long.MAX_VALUE / blockSize) {
            "Invalid Android sparse header: invalid chunk count or expanded size overflow"
        }
        return SparseHeader(fileSize, chunkSize, blockSize, totalBlocks, chunks)
    }

    private fun readImageHeader(stream: InputStream): ByteArray {
        val header = ByteArray(28)
        var read = 0
        while (read < header.size) {
            val count = stream.read(header, read, header.size - read)
            if (count <= 0) break
            read += count
        }
        return if (read == header.size) header else header.copyOf(read)
    }

    fun computeTargetPartitionSize(stream: InputStream, fileLength: Long): Long {
        val header = readImageHeader(stream)
        if (!isSparse(header)) {
            require(fileLength > 0L && header.isNotEmpty()) { "Image size is zero or unavailable" }
            return fileLength
        }
        val sparse = parseSparseHeader(header)
        require(sparse.fileHeaderSize + sparse.chunkHeaderSize * sparse.chunkCount <= fileLength) {
            "Invalid Android sparse header: declared headers exceed the image file length"
        }
        return sparse.totalBlocks * sparse.blockSize
    }

    fun effectiveChunkLimit(queriedLimit: Long): Long? = when {
        queriedLimit in (64 * 1024 * 1024L)..(1024 * 1024 * 1024L) -> queriedLimit - (1024 * 1024L)
        queriedLimit > 1024 * 1024 * 1024L -> 1024 * 1024 * 1024L
        queriedLimit > 256 * 1024L -> queriedLimit - 64 * 1024L
        queriedLimit > 0L -> null
        else -> 255 * 1024 * 1024L
    }

    fun rawTransferWireSpan(fileLength: Long, maxChunkLimit: Long, isSparse: Boolean): Long {
        if (isSparse || maxChunkLimit <= 0L || fileLength <= maxChunkLimit) return fileLength
        val sliceSize = ((maxChunkLimit - 64) / BLOCK_SIZE) * BLOCK_SIZE
        if (sliceSize <= 0L) return fileLength
        val rem = fileLength % BLOCK_SIZE
        return if (rem == 0L) fileLength else fileLength + (BLOCK_SIZE - rem)
    }

    fun createSliceSparseHeader(
        totalBlks: Long,
        totalChunks: Int,
        blkSz: Long = BLOCK_SIZE,
        startBlock: Long = 0L
    ): ByteArray {
        val hasDontCare = startBlock > 0L
        val headerSize = 28 + (if (hasDontCare) 12 else 0)
        val buffer = ByteBuffer.allocate(headerSize).order(ByteOrder.LITTLE_ENDIAN)

        buffer.putInt(SPARSE_MAGIC)
        buffer.putShort(1.toShort())
        buffer.putShort(0.toShort())
        buffer.putShort(28.toShort())
        buffer.putShort(12.toShort())
        buffer.putInt(blkSz.toInt())
        buffer.putInt(totalBlks.toInt())
        buffer.putInt(totalChunks)
        buffer.putInt(0)

        if (hasDontCare) {
            buffer.putShort(CHUNK_TYPE_DONT_CARE)
            buffer.putShort(0.toShort())
            buffer.putInt(startBlock.toInt())
            buffer.putInt(12)
        }

        return buffer.array()
    }

    fun createChunkHeader(
        chunkType: Short,
        chunkBlocks: Long,
        totalSz: Long
    ): ByteArray {
        val buffer = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(chunkType)
        buffer.putShort(0.toShort())
        buffer.putInt(chunkBlocks.toInt())
        buffer.putInt(totalSz.toInt())
        return buffer.array()
    }

    fun createRawSliceHeader(
        startBlock: Long,
        chunkBlocks: Long,
        sliceDataBytes: Long
    ): ByteArray {
        val hasDontCare = startBlock > 0L
        val headerSize = 28 + (if (hasDontCare) 12 else 0) + 12
        val buffer = ByteBuffer.allocate(headerSize).order(ByteOrder.LITTLE_ENDIAN)

        buffer.putInt(SPARSE_MAGIC)
        buffer.putShort(1.toShort())
        buffer.putShort(0.toShort())
        buffer.putShort(28.toShort())
        buffer.putShort(12.toShort())
        buffer.putInt(BLOCK_SIZE.toInt())
        buffer.putInt((startBlock + chunkBlocks).toInt())
        buffer.putInt(if (hasDontCare) 2 else 1)
        buffer.putInt(0)

        if (hasDontCare) {
            buffer.putShort(CHUNK_TYPE_DONT_CARE)
            buffer.putShort(0.toShort())
            buffer.putInt(startBlock.toInt())
            buffer.putInt(12)
        }

        val alignedWireBytes = chunkBlocks * BLOCK_SIZE
        buffer.putShort(CHUNK_TYPE_RAW)
        buffer.putShort(0.toShort())
        buffer.putInt(chunkBlocks.toInt())
        buffer.putInt((12L + alignedWireBytes).toInt())

        return buffer.array()
    }

    fun buildSparseResparsePlan(
        openStream: () -> InputStream?,
        maxSliceBytes: Long
    ): List<SparseSlicePlan>? {
        val stream = openStream() ?: return null
        try {
            val bis = if (stream is BufferedInputStream) stream else BufferedInputStream(stream, 64 * 1024)
            val header = runCatching { parseSparseHeader(readImageHeader(bis)) }.getOrNull() ?: return null
            val (fileHdrSz, chunkHdrSz, blkSz, totalBlks, totalChunks) = header

            var currentStreamPos = 28L
            val extraHdr = fileHdrSz - 28
            if (extraHdr > 0) {
                var skippedExtra = 0L
                while (skippedExtra < extraHdr) {
                    val s = bis.skip(extraHdr.toLong() - skippedExtra)
                    if (s <= 0) {
                        val d = bis.read()
                        if (d < 0) break
                        skippedExtra += 1
                    } else {
                        skippedExtra += s
                    }
                }
                currentStreamPos += extraHdr
            }

            val chunkHdrBuf = ByteArray(chunkHdrSz)
            val allChunks = mutableListOf<PlannedChunk>()
            for (i in 0L until totalChunks) {
                var readChdr = 0
                while (readChdr < chunkHdrSz) {
                    val r = bis.read(chunkHdrBuf, readChdr, chunkHdrSz - readChdr)
                    if (r <= 0) break
                    readChdr += r
                }
                if (readChdr < chunkHdrSz) return null

                val cbb = ByteBuffer.wrap(chunkHdrBuf).order(ByteOrder.LITTLE_ENDIAN)
                val cType = cbb.short
                cbb.short
                val cBlocks = cbb.int.toLong() and 0xFFFFFFFFL
                val cTotalSz = cbb.int.toLong() and 0xFFFFFFFFL

                if (cTotalSz < chunkHdrSz || chunkHdrSz != 12) return null   // libsparse always writes 12-byte chunk headers (audit A18)

                val dataLen = cTotalSz - chunkHdrSz
                // Each chunk type has an exact payload size; anything else is a corrupt container (audit U03).
                val okShape = when (cType) {
                    CHUNK_TYPE_RAW -> cBlocks <= Long.MAX_VALUE / blkSz && dataLen == cBlocks * blkSz
                    CHUNK_TYPE_FILL -> dataLen == 4L
                    CHUNK_TYPE_DONT_CARE -> dataLen == 0L
                    CHUNK_TYPE_CRC32 -> dataLen == 4L && cBlocks == 0L
                    else -> false
                }
                if (!okShape) return null
                val dataOffset = currentStreamPos + chunkHdrSz

                if (cType != CHUNK_TYPE_CRC32) {
                    allChunks.add(PlannedChunk(cType, cBlocks, cTotalSz, dataOffset, dataLen))
                }

                var skipped = 0L
                while (skipped < dataLen) {
                    val s = bis.skip(dataLen - skipped)
                    if (s <= 0) {
                        val discard = ByteArray(minOf(64 * 1024L, dataLen - skipped).toInt())
                        val d = bis.read(discard)
                        if (d <= 0) break
                        skipped += d
                    } else {
                        skipped += s
                    }
                }
                if (skipped < dataLen) return null // truncated file
                currentStreamPos += cTotalSz
            }

            if (allChunks.sumOf { it.chunkBlocks } != totalBlks) return null // block count disagrees with the header
            if (blkSz > maxSliceBytes - 64L) return null // one block does not fit in a download: no progress possible

            val slices = mutableListOf<SparseSlicePlan>()
            var currentSliceChunks = mutableListOf<PlannedChunk>()
            var startBlockOfCurrentSlice = 0L
            var currentSliceWire = 28L
            var totalBlocksCovered = 0L

            for (chunk in allChunks) {
                val wireIfAdded = currentSliceWire + chunk.totalSz
                if (wireIfAdded > maxSliceBytes && currentSliceChunks.isNotEmpty()) {
                    val sliceBlocks = currentSliceChunks.sumOf { it.chunkBlocks }
                    slices.add(
                        SparseSlicePlan(
                            sliceIndex = slices.size,
                            startBlock = startBlockOfCurrentSlice,
                            sliceBlocks = sliceBlocks,
                            blkSz = blkSz,
                            chunks = ArrayList(currentSliceChunks),
                            wireBytes = currentSliceWire
                        )
                    )
                    startBlockOfCurrentSlice = totalBlocksCovered
                    currentSliceChunks = mutableListOf()
                    currentSliceWire = 28L + (if (startBlockOfCurrentSlice > 0L) 12L else 0L)
                }

                if (chunk.chunkType == CHUNK_TYPE_RAW && chunk.totalSz > maxSliceBytes) {
                    val maxChunkData = ((maxSliceBytes - 64) / blkSz) * blkSz
                    var chunkOffset = 0L
                    var remainingBlocks = chunk.chunkBlocks
                    while (remainingBlocks > 0) {
                        val blocksThisPart = minOf(remainingBlocks, maxChunkData / blkSz)
                        val dataBytesThisPart = blocksThisPart * blkSz
                        val partWire = 12L + dataBytesThisPart

                        if (currentSliceWire + partWire > maxSliceBytes && currentSliceChunks.isNotEmpty()) {
                            val sliceBlocks = currentSliceChunks.sumOf { it.chunkBlocks }
                            slices.add(
                                SparseSlicePlan(
                                    sliceIndex = slices.size,
                                    startBlock = startBlockOfCurrentSlice,
                                    sliceBlocks = sliceBlocks,
                                    blkSz = blkSz,
                                    chunks = ArrayList(currentSliceChunks),
                                    wireBytes = currentSliceWire
                                )
                            )
                            startBlockOfCurrentSlice = totalBlocksCovered
                            currentSliceChunks = mutableListOf()
                            currentSliceWire = 28L + (if (startBlockOfCurrentSlice > 0L) 12L else 0L)
                        }

                        currentSliceChunks.add(
                            PlannedChunk(
                                chunkType = CHUNK_TYPE_RAW,
                                chunkBlocks = blocksThisPart,
                                totalSz = partWire,
                                dataStreamOffset = chunk.dataStreamOffset + chunkOffset,
                                dataLength = dataBytesThisPart
                            )
                        )
                        currentSliceWire += partWire
                        totalBlocksCovered += blocksThisPart
                        chunkOffset += dataBytesThisPart
                        remainingBlocks -= blocksThisPart
                    }
                } else {
                    currentSliceChunks.add(chunk)
                    currentSliceWire += chunk.totalSz
                    totalBlocksCovered += chunk.chunkBlocks
                }
            }

            if (currentSliceChunks.isNotEmpty()) {
                val sliceBlocks = currentSliceChunks.sumOf { it.chunkBlocks }
                slices.add(
                    SparseSlicePlan(
                        sliceIndex = slices.size,
                        startBlock = startBlockOfCurrentSlice,
                        sliceBlocks = sliceBlocks,
                        blkSz = blkSz,
                        chunks = ArrayList(currentSliceChunks),
                        wireBytes = currentSliceWire
                    )
                )
            }

            return slices
        } catch (_: Exception) {
            return null
        } finally {
            try { stream.close() } catch (_: Exception) {}
        }
    }
}
