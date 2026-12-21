package com.maheshtechnicals.mitoolplus.universal.script

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Collections

/** Issue #4: the unpack progress carries one row per partition with queued / unpacking / done state. */
class UnpackProgressTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun encodeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
    }

    private fun writeFieldBytes(out: ByteArrayOutputStream, fieldNum: Int, bytes: ByteArray) {
        encodeVarint(out, ((fieldNum shl 3) or 2).toLong())
        encodeVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeFieldVarint(out: ByteArrayOutputStream, fieldNum: Int, value: Long) {
        encodeVarint(out, ((fieldNum shl 3) or 0).toLong())
        encodeVarint(out, value)
    }

    private fun buildSyntheticPayload(specs: List<Pair<String, ByteArray>>): ByteArray {
        val blockSize = 4096L
        val dataStream = ByteArrayOutputStream()
        val manifestOut = ByteArrayOutputStream()
        writeFieldVarint(manifestOut, 3, blockSize)

        var currentDataOffset = 0L
        for ((name, rawBytes) in specs) {
            dataStream.write(rawBytes)
            val blocks = (rawBytes.size.toLong() + blockSize - 1L) / blockSize

            val extOut = ByteArrayOutputStream().also {
                writeFieldVarint(it, 1, 0L)
                writeFieldVarint(it, 2, blocks)
            }.toByteArray()

            val opOut = ByteArrayOutputStream().also {
                writeFieldVarint(it, 1, 0L) // REPLACE
                writeFieldVarint(it, 2, currentDataOffset)
                writeFieldVarint(it, 3, rawBytes.size.toLong())
                writeFieldBytes(it, 6, extOut)
            }.toByteArray()

            val infoOut = ByteArrayOutputStream().also {
                writeFieldVarint(it, 1, rawBytes.size.toLong())
                // AOSP full OTAs always carry the partition hash; the extractor now requires it.
                writeFieldBytes(it, 2, java.security.MessageDigest.getInstance("SHA-256").digest(rawBytes))
            }.toByteArray()

            val partOut = ByteArrayOutputStream().also {
                writeFieldBytes(it, 1, name.toByteArray(Charsets.UTF_8))
                writeFieldBytes(it, 7, infoOut)
                writeFieldBytes(it, 8, opOut)
            }.toByteArray()

            writeFieldBytes(manifestOut, 13, partOut)
            currentDataOffset += rawBytes.size
        }

        val manifestBytes = manifestOut.toByteArray()
        val dataBytes = dataStream.toByteArray()
        val hdr = ByteBuffer.allocate(24).apply {
            putInt(0x43724155) // CrAU
            putLong(2L)
            putLong(manifestBytes.size.toLong())
            putInt(0)
        }.array()

        return ByteArrayOutputStream().apply {
            write(hdr)
            write(manifestBytes)
            write(dataBytes)
        }.toByteArray()
    }


    @Test fun everySnapshotListsAllPartitionsAndTheyEndDone() = runBlocking {
        val specs = listOf(
            "system" to ByteArray(40_000) { 1 },
            "vendor" to ByteArray(30_000) { 2 },
            "boot" to ByteArray(8_192) { 3 },
            "vbmeta" to ByteArray(4_096) { 4 }
        )
        val payload = tmp.newFile("payload.bin").also { it.writeBytes(buildSyntheticPayload(specs)) }
        val out = tmp.newFolder("out")
        val snaps = Collections.synchronizedList(mutableListOf<PayloadDumper.PayloadProgressSnapshot>())

        PayloadDumper.extractPayload(payload, out, lowRamDevice = true, onSnapshot = { snaps.add(it) })

        assertTrue("snapshots must be emitted", snaps.isNotEmpty())
        val names = setOf("system", "vendor", "boot", "vbmeta")
        snaps.forEach { snap ->
            assertEquals(names, snap.partitions.map { it.name }.toSet())
            assertEquals(snap.completedFiles, snap.partitions.count { it.state == UnpackState.DONE })
        }
        // critical firmware is listed (and unpacked) first
        assertEquals(listOf("boot", "vbmeta"), snaps.first().partitions.take(2).map { it.name })
        // a partition that is DONE never goes back
        val doneSoFar = mutableSetOf<String>()
        snaps.forEach { snap ->
            val done = snap.partitions.filter { it.state == UnpackState.DONE }.map { it.name }.toSet()
            assertTrue("DONE rows must stay DONE", done.containsAll(doneSoFar))
            doneSoFar += done
        }
        val last = snaps.last().partitions
        assertTrue(last.all { it.state == UnpackState.DONE && it.percent == 100 && it.bytesWritten == it.sizeBytes })
        assertEquals(40_000L, last.first { it.name == "system" }.sizeBytes)
        names.forEach { assertTrue(File(out, "$it.img").length() > 0L) }
    }
}
