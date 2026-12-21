package com.maheshtechnicals.mitoolplus.universal.script

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Audit C1/C2/C11: images copied straight out of a ZIP are verified, staged and never silently missing. */
class DirectEntryIntegrityTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun zip(vararg entries: Triple<String, ByteArray, Boolean>): File {
        val f = tmp.newFile("rom.zip")
        ZipOutputStream(FileOutputStream(f)).use { z ->
            for ((name, data, stored) in entries) {
                val e = ZipEntry(name)
                if (stored) {
                    e.method = ZipEntry.STORED; e.size = data.size.toLong(); e.compressedSize = data.size.toLong()
                    e.crc = CRC32().apply { update(data) }.value
                }
                z.putNextEntry(e); z.write(data); z.closeEntry()
            }
        }
        return f
    }

    private fun select(zipFile: File, vararg names: String): List<ZipPartitionEntry> {
        val inspection = runBlocking { RomZipExtractor.inspectZipFilePartitions(zipFile) }
        assertTrue(inspection.errorMessage, inspection.success)
        return inspection.partitions.filter { it.name in names }
    }

    private fun extract(zipFile: File, entries: List<ZipPartitionEntry>, out: File) =
        runCatching { runBlocking { RomZipExtractor.extractSelectedPartitionsToDir(zipFile, entries, out) } }

    @Test fun aValidStoredAndDeflatedImageExtractsExactly() {
        val boot = ByteArray(16384) { (it * 7).toByte() }
        val dtbo = ByteArray(8192) { 0x33 }
        val z = zip(Triple("images/boot.img", boot, true), Triple("images/dtbo.img", dtbo, false))
        val out = tmp.newFolder()
        val r = extract(z, select(z, "boot", "dtbo"), out)
        assertTrue(r.exceptionOrNull().toString(), r.isSuccess)
        assertArrayEquals(boot, File(out, "boot.img").readBytes())
        assertArrayEquals(dtbo, File(out, "dtbo.img").readBytes())
        assertTrue("no staging leftovers", out.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test fun aFlippedByteInAStoredEntryFailsTheCrcCheckAndLeavesNothing() {
        val boot = ByteArray(16384) { (it * 7).toByte() }
        val z = zip(Triple("images/boot.img", boot, true))
        val bytes = z.readBytes()
        // the stored data sits right after the 30-byte local header + name; flip one byte inside it
        val at = 30 + "images/boot.img".length + 100
        bytes[at] = (bytes[at].toInt() xor 0x55).toByte()
        z.writeBytes(bytes)
        val out = tmp.newFolder()
        val r = extract(z, select(z, "boot"), out)
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("CRC"))
        assertEquals("no image and no .part file", emptyList<String>(), out.listFiles()!!.map { it.name })
    }

    @Test fun aFailedExtractKeepsTheEarlierGoodImage() {
        val boot = ByteArray(16384) { (it * 7).toByte() }
        val z = zip(Triple("images/boot.img", boot, true))
        val bytes = z.readBytes()
        bytes[30 + "images/boot.img".length + 5] = (bytes[30 + "images/boot.img".length + 5].toInt() xor 1).toByte()
        z.writeBytes(bytes)
        val out = tmp.newFolder()
        val previous = ByteArray(4096) { 9 }
        File(out, "boot.img").writeBytes(previous)
        assertTrue(extract(z, select(z, "boot"), out).isFailure)
        assertArrayEquals(previous, File(out, "boot.img").readBytes())
    }

    @Test fun staleHiddenPartFilesAreSweptAtTheNextRun() {
        val boot = ByteArray(8192) { 1 }
        val z = zip(Triple("images/boot.img", boot, true))
        val out = tmp.newFolder()
        File(out, ".boot.img.part").writeBytes(ByteArray(10))
        assertTrue(extract(z, select(z, "boot"), out).isSuccess)
        assertFalse(File(out, ".boot.img.part").exists())
    }

    @Test fun aSelectionThatIsNotInTheArchiveIsAnErrorNotASilentSkip() {
        val boot = ByteArray(8192) { 1 }
        val z = zip(Triple("images/boot.img", boot, true))
        val ghost = ZipPartitionEntry(
            id = "ghost", name = "dtbo", outputFileName = "dtbo.img", sizeBytes = 4096L,
            origin = ZipPartitionOrigin.DIRECT_ZIP_ENTRY, category = "Core", zipEntryPath = "images/dtbo.img"
        )
        val r = extract(z, select(z, "boot") + ghost, tmp.newFolder())
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("not found"))
    }
}
