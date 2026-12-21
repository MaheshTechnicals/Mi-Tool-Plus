package com.maheshtechnicals.mitoolplus.universal.script

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Universal Flasher audit, extraction: C3 (verifiable only), C4 (bomb), C5 (bounds), C7 (stale staging), C9/C24 (all-or-nothing). */
class PayloadHardeningTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    private fun varint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) { out.write(v.toInt()); return }
            out.write(((v.toInt() and 0x7F) or 0x80)); v = v ushr 7
        }
    }
    private fun bytesField(out: ByteArrayOutputStream, n: Int, b: ByteArray) { varint(out, ((n shl 3) or 2).toLong()); varint(out, b.size.toLong()); out.write(b) }
    private fun intField(out: ByteArrayOutputStream, n: Int, v: Long) { varint(out, (n shl 3).toLong()); varint(out, v) }

    private class Op(val type: Int, val blob: ByteArray, val extents: List<Pair<Long, Long>>, val offsetOverride: Long? = null, val lengthOverride: Long? = null)
    private class Part(val name: String, val size: Long, val hash: ByteArray?, val ops: List<Op>)

    private fun plain(name: String, data: ByteArray, hash: ByteArray? = sha(data)): Part {
        val blocks = (data.size + 4095L) / 4096L
        return Part(name, data.size.toLong(), hash, listOf(Op(0, data, listOf(0L to blocks))))
    }

    private fun build(parts: List<Part>, manifestTail: ByteArray = ByteArray(0)): ByteArray {
        val data = ByteArrayOutputStream()
        val manifest = ByteArrayOutputStream()
        intField(manifest, 3, 4096)
        for (p in parts) {
            val partOut = ByteArrayOutputStream()
            bytesField(partOut, 1, p.name.toByteArray())
            val info = ByteArrayOutputStream().also { intField(it, 1, p.size); p.hash?.let { h -> bytesField(it, 2, h) } }
            bytesField(partOut, 7, info.toByteArray())
            for (op in p.ops) {
                val offset = data.size().toLong()
                data.write(op.blob)
                val ext = ByteArrayOutputStream()
                for ((start, count) in op.extents) {
                    bytesField(ext, 6, ByteArrayOutputStream().also { intField(it, 1, start); intField(it, 2, count) }.toByteArray())
                }
                val opOut = ByteArrayOutputStream().also {
                    intField(it, 1, op.type.toLong())
                    intField(it, 2, op.offsetOverride ?: offset)
                    intField(it, 3, op.lengthOverride ?: op.blob.size.toLong())
                    it.write(ext.toByteArray())
                }
                bytesField(partOut, 8, opOut.toByteArray())
            }
            bytesField(manifest, 13, partOut.toByteArray())
        }
        manifest.write(manifestTail)
        val m = manifest.toByteArray()
        val header = ByteBuffer.allocate(24).putInt(0x43724155).putLong(2L).putLong(m.size.toLong()).putInt(0).array()
        return header + m + data.toByteArray()
    }

    private fun extract(payload: ByteArray, out: File = tmp.newFolder()): Pair<File, Result<List<File>>> {
        val f = tmp.newFile().also { it.writeBytes(payload) }
        return out to runCatching { runBlocking { PayloadDumper.extractPayload(f, out, lowRamDevice = true) } }
    }

    private fun image(n: Int, seed: Int = 1) = ByteArray(n) { (it * 7 + seed).toByte() }

    @Test fun validPayloadStillExtractsAndVerifies() {
        val boot = image(8192); val vendor = image(12288, 3)
        val (out, r) = extract(build(listOf(plain("boot", boot), plain("vendor", vendor))))
        assertTrue(r.exceptionOrNull().toString(), r.isSuccess)
        assertArrayEquals(boot, File(out, "boot.img").readBytes())
        assertArrayEquals(vendor, File(out, "vendor.img").readBytes())
    }

    @Test fun aPartitionWithoutAHashIsRefusedNotPublishedUnverified() {
        val (out, r) = extract(build(listOf(plain("boot", image(8192), hash = null))))
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("SHA-256"))
        assertFalse(File(out, "boot.img").exists())
    }

    @Test fun aTruncatedManifestFieldFailsInsteadOfSilentlyDroppingChecks() {
        // a length-delimited field that claims 4 GiB inside a 5-byte tail
        val tail = byteArrayOf(0x0a, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x0f)
        val (_, r) = extract(build(listOf(plain("boot", image(4096))), manifestTail = tail))
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("Corrupt payload manifest"))
    }

    @Test fun operationDataOutsideThePayloadIsRejected() {
        val data = image(4096)
        val bad = Part("boot", 4096, sha(data), listOf(Op(0, data, listOf(0L to 1L), offsetOverride = 1L shl 40)))
        val (out, r) = extract(build(listOf(bad)))
        assertTrue(r.isFailure)
        assertFalse(File(out, "boot.img").exists())
    }

    @Test fun anAbsurdOperationLengthIsRejectedBeforeAnyBufferIsAllocated() {
        val data = image(4096)
        val bad = Part("boot", 4096, sha(data), listOf(Op(0, data, listOf(0L to 1L), lengthOverride = (1L shl 32) + 100)))
        val (_, r) = extract(build(listOf(bad)))
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("limit"))
    }

    @Test fun aDecompressionBombInAMultiExtentOperationStopsAtTheDeclaredSize() {
        val zeros = ByteArray(32 * 1024 * 1024)                       // 32 MiB of zeros ...
        val xz = ByteArrayOutputStream().also { b -> XZOutputStream(b, LZMA2Options(1)).use { it.write(zeros) } }.toByteArray()
        // ... for an operation that may only produce two blocks (8 KiB)
        val bomb = Part("boot", 8192, sha(ByteArray(8192)), listOf(Op(8, xz, listOf(0L to 1L, 1L to 1L))))
        val (out, r) = extract(build(listOf(bomb)))
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("exceeds"))
        assertFalse(File(out, "boot.img").exists())
    }

    @Test fun oneBadPartitionLeavesNoImagesBehind() {
        val good = image(8192)
        val corrupt = plain("vendor", image(8192, 5), hash = sha(image(8192, 9)))   // wrong hash
        val (out, r) = extract(build(listOf(plain("boot", good), corrupt)))
        assertTrue(r.isFailure)
        assertEquals(emptyList<String>(), out.listFiles()!!.map { it.name })
    }

    @Test fun aFailedRunNeverDeletesAnEarlierGoodImage() {
        val out = tmp.newFolder()
        val old = image(4096, 42)
        File(out, "boot.img").writeBytes(old)
        val (_, r) = extract(build(listOf(plain("boot", image(4096), hash = sha(image(4096, 2))))), out)
        assertTrue(r.isFailure)
        assertArrayEquals(old, File(out, "boot.img").readBytes())
    }

    @Test fun stagingFilesLeftByAKilledRunAreSweptAtTheNextStart() {
        val out = tmp.newFolder()
        File(out, ".staging_deadbeef_boot.tmp").writeBytes(ByteArray(1024))
        File(out, "keep.txt").writeText("x")
        val (_, r) = extract(build(listOf(plain("boot", image(4096)))), out)
        assertTrue(r.isSuccess)
        assertFalse(File(out, ".staging_deadbeef_boot.tmp").exists())
        assertTrue(File(out, "keep.txt").exists())
    }
}
