package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.FastbootAction
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.data.model.RomPackageType
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private fun FastbootAction.blockedReason(): String? =
    (this as? FastbootAction.SkippedNotice)?.reason?.takeIf { it.startsWith("Blocked") }

private fun List<FastbootAction>.blocked(): List<String> = mapNotNull { it.blockedReason() }

private fun List<FastbootAction>.flashes(): List<String> = filterIsInstance<FastbootAction.Flash>().map { it.partition }

class MiFlashPlanTest {
    private val images = mapOf("images/boot.img" to 4096L, "images/xbl_s.melf" to 4096L)

    private fun plan(mode: FlashMode, name: String, script: String, entries: Map<String, Long> = images) =
        TgzRomParser.resolveFlashActions(mapOf(name to script), entries, mode)

    @Test fun b01_melfAndCrcListsAreImages() {
        assertTrue(TgzRomParser.isFlashableImageName("images/xbl_s.melf"))
        assertTrue(TgzRomParser.isFlashableImageName("images/crclist.txt"))
        assertTrue(TgzRomParser.isFlashableImageName("images/sparsecrclist.txt"))
        assertFalse(TgzRomParser.isFlashableImageName("images/readme.txt"))
        val actions = plan(FlashMode.CLEAN_ALL, "flash_all.sh", "fastboot flash xbl_ab images/xbl_s.melf")
        assertEquals(listOf("xbl_a", "xbl_b"), actions.flashes())
    }

    @Test fun b01_aMissingImageBlocksThePlan() {
        val script = "fastboot erase boot\nfastboot flash boot images/boot.img\nfastboot flash abl images/abl.elf"
        val actions = plan(FlashMode.CLEAN_ALL, "flash_all.sh", script)
        assertTrue(actions.blocked().single().contains("abl.elf"))
        assertTrue(runCatching { com.maheshtechnicals.mitoolplus.viewmodel.validateMiFlashActions(actions) }.isFailure)
    }

    @Test fun b01_anAbsentCrcListIsOnlyANote() {
        val script = "fastboot flash boot images/boot.img\nfastboot flash crclist images/crclist.txt"
        assertTrue(plan(FlashMode.CLEAN_ALL, "flash_all.sh", script).blocked().isEmpty())
    }

    @Test fun b02_aBlockedKeepDataScriptNeverFallsBackToFileNames() {
        val script = "if [ \$(getprop x) ]; then\nfastboot flash boot images/boot.img\nfi"
        val actions = plan(FlashMode.SAVE_USER_DATA, "flash_all_except_storage.sh", script)
        assertTrue(actions.flashes().isEmpty())
        assertTrue(actions.blocked().isNotEmpty())
    }

    @Test fun b02_aPackageWithScriptsButNoKeepDataScriptIsRefused() {
        val actions = plan(FlashMode.SAVE_USER_DATA, "flash_all.sh", "fastboot flash boot images/boot.img")
        assertTrue(actions.flashes().isEmpty())
        assertTrue(actions.blocked().single().contains("flash_all_except_storage.sh"))
    }

    @Test fun b02_imageOnlyPlanSkipsCalibrationAndSuperEmpty() {
        val entries = listOf("boot", "persist", "super_empty", "userdata").associate { "images/$it.img" to 10L }
        assertEquals(listOf("boot"), TgzRomParser.resolveFlashActions(emptyMap(), entries, FlashMode.SAVE_USER_DATA).flashes())
    }

    @Test fun b16_erasingCacheKeepsUserData_erasingUserdataSaysWhy() {
        val keep = plan(FlashMode.SAVE_USER_DATA, "flash_all_except_storage.sh", "fastboot flash boot images/boot.img\nfastboot erase cache")
        assertTrue(keep.blocked().isEmpty())
        assertEquals(listOf("boot"), keep.flashes())
        val wipe = plan(FlashMode.SAVE_USER_DATA, "flash_all_except_storage.sh", "fastboot flash boot images/boot.img\nfastboot erase userdata")
        assertTrue(wipe.blocked().single().contains("erase userdata"))
    }

    @Test fun b01_formatUserdataIsDoneAsAnErase_otherFormatsBlock() {
        val data = plan(FlashMode.CLEAN_ALL, "flash_all.sh", "fastboot flash boot images/boot.img\nfastboot format userdata")
        assertTrue(data.contains(FastbootAction.Erase("userdata")))
        assertTrue(data.blocked().isEmpty())
        val other = plan(FlashMode.CLEAN_ALL, "flash_all.sh", "fastboot flash boot images/boot.img\nfastboot format persist")
        assertTrue(other.blocked().single().contains("persist"))
    }

    @Test fun b06_relockWithDisabledVerificationIsRefused() {
        val script = "fastboot --disable-verification flash boot images/boot.img\nfastboot oem lock"
        assertTrue(plan(FlashMode.CLEAN_ALL_AND_LOCK, "flash_all_lock.sh", script).blocked().isNotEmpty())
    }

    @Test fun b04_flashingCommandsAreNotLabelledOem() {
        assertEquals("flashing lock", FastbootAction.OemCommand("flashing lock").displayLabel())
        assertEquals("oem lock", FastbootAction.OemCommand("lock").displayLabel())
        assertTrue(
            FastbootAction.Flash("vbmeta", "v.img", disableVerity = true).displayLabel().endsWith("--disable-verity")
        )
    }

    @Test fun b17_alternativeCodenamesAreRead() {
        fun product(line: String) = TgzRomParser.extractSafetyMetadata(mapOf("flash_all.sh" to line)).first
        assertEquals("fuxi", product("fastboot \$* getvar product 2>&1 | grep \"^product: *fuxi\" || exit 1"))
        assertEquals("ishtar|fuxi", product("fastboot getvar product 2>&1 | grep -E \"^product: *(ishtar|fuxi)\" || exit 1"))
        assertEquals("lmi|lmipro", product("fastboot getvar product 2>&1 | grep \"^product: *\\(lmi\\|lmipro\\)\" || exit 1"))
        assertEquals(
            "venus|star",
            product("fastboot %* getvar product 2>&1 | findstr /r /c:\"^product: *venus\" /c:\"^product: *star\" || exit /B 1")
        )
        assertEquals("fuxi", product("if [ \"\$(fastboot getvar product 2>&1 | grep product: | awk '{print \$2}')\" != \"fuxi\" ]; then"))
    }

    @Test fun b17_anUnreadableModelCheckBlocks() {
        val script = "fastboot getvar product 2>&1 | grep \"^product: *[a-z]uxi\" || exit 1\nfastboot flash boot images/boot.img"
        assertTrue(plan(FlashMode.CLEAN_ALL, "flash_all.sh", script).blocked().single().contains("model"))
    }

    @Test fun b12_planProblemFollowsTheMode() {
        val rom = UnifiedRomInspection(RomPackageType.ZIP_FASTBOOT, "r.zip", imageEntries = mapOf("boot.img" to 10L))
        fun problem(mode: FlashMode) =
            MiFlashRomManager.planProblem(rom, MiFlashRomManager.resolveActions(rom, mode, ""), mode, "")
        assertTrue(problem(FlashMode.CLEAN_ALL)!!.contains("Save User Data"))
        assertNull(problem(FlashMode.SAVE_USER_DATA))
    }

    @Test fun b14_onlyObviousNamesGetADefaultPartition() {
        val expected = mapOf(
            "boot.img" to "boot", "boot_a.img" to "boot", "boot-V14.0.5.0.img" to "boot", "vendor_boot_b.img" to "vendor_boot",
            "init_boot.img" to "init_boot", "vbmeta_vendor.img" to "vbmeta_vendor", "vbmeta_system.img" to "vbmeta_system",
            "xbl_config.elf" to "xbl_config", "bootloader.img" to "", "super_empty.img" to "",
            "magisk_patched-28100_AbC.img" to ""
        )
        expected.forEach { (file, partition) ->
            assertEquals(file, partition, MiFlashRomManager.inferPartitionFromFilename(file))
        }
    }
}

class MiFlashPreflightTest {
    @Test fun e05_aDeclaredRollbackVersionNeedsThePhonesValue() {
        assertTrue(FlashPreflight.blockReason("", "3", "fuxi", "", relocks = false)!!.contains("anti-rollback"))
        assertNull(FlashPreflight.blockReason("", "3", "fuxi", "3", relocks = false))
        assertTrue(FlashPreflight.blockReason("", "", "fuxi", "", relocks = false, fastbootd = true)!!.contains("FastbootD"))
    }

    @Test fun e05_noCounterIsZero_noAnswerIsUnknown() {
        assertEquals("4", FlashPreflight.deviceArbFrom(answered = true, value = " 4 ", relocks = false))
        assertEquals("0", FlashPreflight.deviceArbFrom(answered = true, value = "", relocks = false))
        assertEquals("", FlashPreflight.deviceArbFrom(answered = true, value = "", relocks = true))
        assertEquals("", FlashPreflight.deviceArbFrom(answered = false, value = "", relocks = false))
    }

    @Test fun b17_anyListedCodenameMatches() {
        assertNull(FlashPreflight.blockReason("ishtar|fuxi", "", "FUXI", "", relocks = false))
        assertTrue(FlashPreflight.blockReason("ishtar|fuxi", "", "nuwa", "", relocks = false)!!.contains("mismatch"))
    }

    @Test fun b18_aSwappedPhoneIsNotTheSameTarget() {
        assertTrue(FlashPreflight.isSameTarget("a1b2c3d4", "fuxi", "a1b2c3d4", "fuxi"))
        assertFalse(FlashPreflight.isSameTarget("a1b2c3d4", "fuxi", "ffee0011", "fuxi"))
        assertTrue(FlashPreflight.isSameTarget("Device", "fuxi", "Device", "fuxi"))
        assertFalse(FlashPreflight.isSameTarget("Device", "fuxi", "Device", "nuwa"))
    }
}

class MiFlashPackageTest {
    private fun zip(vararg names: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            names.forEach {
                z.putNextEntry(ZipEntry(it))
                z.write(if (it.endsWith(".sh")) "fastboot flash boot boot.img".toByteArray() else ByteArray(64))
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private val otaEntries = arrayOf(
        "META-INF/com/google/android/update-binary", "system.new.dat.br", "boot.img", "firmware-update/xbl.elf"
    )

    private fun type(bytes: ByteArray) = MiFlashRomManager.inspectZip(ByteArrayInputStream(bytes), "rom.zip")

    @Test fun b11_recoveryZipWithFirmwareImagesIsNotAFastbootRom() {
        assertEquals(RomPackageType.RECOVERY_OTA_ZIP, type(zip(*otaEntries)).packageType)
        assertEquals(RomPackageType.ZIP_FASTBOOT, type(zip(*otaEntries, "flash_all.sh")).packageType)
    }

    @Test fun b24_onlyRealOtaZipsCanBeSideloaded() {
        val wrapper = zip("rom.tgz")
        assertFalse(type(wrapper).isRecoveryOta)
        assertTrue(type(wrapper).recoveryOtaHint.contains("rom.tgz"))
        assertFalse(RecoveryRomInspector.inspect(ByteArrayInputStream(wrapper)).isValidZip)
        assertTrue(RecoveryRomInspector.inspect(ByteArrayInputStream(zip(*otaEntries))).isValidZip)
    }

    private fun header(name: String, size: Int, type: Char = '0'): ByteArray {
        val block = ByteArray(512)
        name.toByteArray().copyInto(block, 0)
        String.format("%011o", size).toByteArray().copyInto(block, 124)
        block[156] = type.code.toByte()
        return block
    }

    private fun entry(name: String, content: ByteArray, type: Char = '0') =
        header(name, content.size, type) + content + ByteArray((512 - content.size % 512) % 512)

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    @Test fun b10_aTarCutInsideAnImageIsRejected() {
        val cut = header("images/super.img", 8192) + ByteArray(1000)
        assertTrue(runCatching { TgzRomParser.inspectTgz(ByteArrayInputStream(cut)) }.isFailure)
        val dir = Files.createTempDirectory("miflash").toFile()
        try {
            val extraction = runCatching {
                TgzRomParser.extractSelectedToDirectory(ByteArrayInputStream(cut), setOf("images/super.img"), dir)
            }
            assertTrue(extraction.isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun b21_aBadGzipChecksumIsNoticed() {
        val good = gzip(entry("images/boot.img", ByteArray(100) { 7 }) + ByteArray(1024))
        assertEquals(1, TgzRomParser.inspectTgz(ByteArrayInputStream(good)).imageEntries.size)
        val bad = good.copyOf().also { it[it.size - 8] = (it[it.size - 8] + 1).toByte() }
        assertTrue(runCatching { TgzRomParser.inspectTgz(ByteArrayInputStream(bad)) }.isFailure)
    }

    @Test fun b21_paxPathIsUsedAndSparseEntriesAreRejected() {
        val path = "images/" + "n".repeat(120) + ".img"
        val body = " path=$path\n"
        var length = body.length + 1
        while ("$length$body".length != length) length = "$length$body".length
        val tar = entry("PaxHeader", "$length$body".toByteArray(), 'x') + entry("short.img", ByteArray(10)) + ByteArray(1024)
        assertEquals(setOf(path), TgzRomParser.inspectTgz(ByteArrayInputStream(tar)).imageEntries.keys)

        val sparse = entry("images/super.img", ByteArray(10), 'S') + ByteArray(1024)
        assertTrue(runCatching { TgzRomParser.inspectTgz(ByteArrayInputStream(sparse)) }.isFailure)
    }
}

class MiFlashExtractorTest {
    private fun serve(bytes: ByteArray): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rom.zip") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", bytes.size.toString())
                ex.sendResponseHeaders(200, -1)
            } else if (range != null) {
                val (from, to) = range.removePrefix("bytes=").split("-").map { it.toInt() }
                val slice = bytes.copyOfRange(from, minOf(to, bytes.size - 1) + 1)
                ex.responseHeaders.add("Content-Range", "bytes $from-${from + slice.size - 1}/${bytes.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } else {
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.start()
        return server
    }

    private fun zip(name: String, content: ByteArray, stored: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            val e = ZipEntry(name)
            if (stored) {
                e.method = ZipEntry.STORED
                e.size = content.size.toLong()
                e.compressedSize = content.size.toLong()
                e.crc = CRC32().apply { update(content) }.value
            }
            z.putNextEntry(e)
            z.write(content)
            z.closeEntry()
        }
        return out.toByteArray()
    }

    private fun extract(bytes: ByteArray): Result<ByteArray> = runBlocking {
        val server = serve(bytes)
        try {
            val url = "http://127.0.0.1:${server.address.port}/rom.zip"
            val extractor = RemoteZipExtractor()
            val entry = extractor.inspectRemoteArchive(url).getOrThrow().entries.single()
            val out = ByteArrayOutputStream()
            extractor.extractEntryToStream(url, entry, out).map { out.toByteArray() }
        } finally {
            server.stop(0)
        }
    }

    private val content = "ANDROID!BOOT-IMAGE-CONTENT".toByteArray()

    @Test fun b27_crcFromHeaderAndFromDataDescriptorIsAccepted() {
        assertArrayEquals(content, extract(zip("boot.img", content, stored = true)).getOrThrow())
        assertArrayEquals(content, extract(zip("boot.img", content, stored = false)).getOrThrow())
    }

    @Test fun b27_corruptedDataFailsTheCrcCheck() {
        val bytes = zip("boot.img", content, stored = true)
        val dataStart = 30 + "boot.img".length
        bytes[dataStart] = (bytes[dataStart] + 1).toByte()
        assertTrue(extract(bytes).exceptionOrNull()!!.message!!.contains("CRC"))
    }

    @Test fun b29_aCompressedPayloadSaysWhyThereAreNoPartitions() = runBlocking {
        val server = serve(zip("payload.bin", ByteArray(4096), stored = false))
        try {
            val result = RemoteZipExtractor()
                .inspectRemoteArchive("http://127.0.0.1:${server.address.port}/rom.zip").getOrThrow()
            assertTrue(result.partitions.isEmpty())
            assertTrue(result.payloadError!!.contains("compressed"))
            assertEquals(1, result.entries.size)
        } finally {
            server.stop(0)
        }
    }

    @Test fun b26_duplicateEntryNamesAreListedOnce() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            listOf("a.img", "b.img").forEach {
                z.putNextEntry(ZipEntry(it))
                z.write(1)
                z.closeEntry()
            }
        }
        // ZipOutputStream refuses duplicates, so rename the second entry afterwards.
        val text = String(out.toByteArray(), Charsets.ISO_8859_1).replace("b.img", "a.img")
        val bytes = text.toByteArray(Charsets.ISO_8859_1)
        val eocd = RemoteZipExtractor.findEocdOffsetInTail(bytes)
        val buf = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val size = buf.getInt(eocd + 12)
        val offset = buf.getInt(eocd + 16)
        assertEquals(1, RemoteZipExtractor.parseCentralDirectoryBytes(bytes.copyOfRange(offset, offset + size)).size)
    }

    @Test fun b28_httpLinksAreUpgradedExceptTheAllowedHost() {
        assertEquals("https://bigota.d.miui.com/a/r.zip", RemoteZipExtractor.toHttps("http://bigota.d.miui.com/a/r.zip"))
        assertEquals("https://host/r.zip?x=1", RemoteZipExtractor.toHttps("HTTP://host:80/r.zip?x=1"))
        assertEquals("http://update.miui.com/r.zip", RemoteZipExtractor.toHttps("http://update.miui.com/r.zip"))
        assertEquals("https://h/r.zip", RemoteZipExtractor.toHttps("https://h/r.zip"))
    }
}
