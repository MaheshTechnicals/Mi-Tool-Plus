package com.miforge.mitool

import com.miforge.mitool.core.FormatUtils
import com.miforge.mitool.core.RecoveryRomInspector
import com.miforge.mitool.core.RemoteZipExtractor
import com.miforge.mitool.core.TgzRomParser
import com.miforge.mitool.core.XiaomiCookieParser
import com.miforge.mitool.data.model.DataCenterRegion
import com.miforge.mitool.data.model.FlashMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MiToolUnitTest {

    @Test
    fun formatUtils_formatsBytesAndDurations() {
        assertEquals("512 B", FormatUtils.formatBytes(512))
        assertEquals("2.0 KB", FormatUtils.formatBytes(2048))
        assertEquals("5.0 MB", FormatUtils.formatBytes(5L * 1024 * 1024))
        assertEquals("1.50 GB", FormatUtils.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("01h 02m 03s", FormatUtils.formatDuration(((3600 + 120 + 3) * 1000L)))
        assertTrue(FormatUtils.currentBeijingTime().matches(Regex("\\d{2}:\\d{2}:\\d{2}")))
        assertTrue(FormatUtils.countdownToBeijingMidnight().contains("h"))
        assertTrue(FormatUtils.millisUntilBeijingMidnight(-150) > 0L)
    }

    @Test
    fun regionsAndFlashModes_areConfigured() {
        assertEquals(6, DataCenterRegion.entries.size)
        assertEquals("flash_all.sh", FlashMode.CLEAN_ALL.scriptName)
    }

    @Test
    fun tgzRomParser_inspectsResolvesAndStreamsImages() {
        val bootData = "ANDROID!BOOT".toByteArray()
        val vbmetaData = "AVB0".toByteArray()
        val flashAllScript = "#!/bin/bash\nfastboot flash boot images/boot.img\nfastboot flash vbmeta images/vbmeta.img\n".toByteArray()
        val saveDataScript = "#!/bin/bash\nfastboot flash boot images/boot.img\n".toByteArray()

        val tgzBytes = buildTgz(
            mapOf(
                "rom/flash_all.sh" to flashAllScript,
                "rom/flash_all_except_storage.sh" to saveDataScript,
                "rom/images/boot.img" to bootData,
                "rom/images/vbmeta.img" to vbmetaData
            )
        )

        val inspection = TgzRomParser.inspectTgz(ByteArrayInputStream(tgzBytes))
        assertTrue(inspection.scripts.containsKey("flash_all.sh"))
        assertTrue(inspection.scripts.containsKey("flash_all_except_storage.sh"))
        assertEquals(2, inspection.imageEntries.size)

        val cleanSteps = TgzRomParser.resolveFlashSteps(inspection, FlashMode.CLEAN_ALL)
        assertEquals(2, cleanSteps.size)
        assertEquals("boot", cleanSteps[0].partition)
        assertEquals("vbmeta", cleanSteps[1].partition)

        val saveSteps = TgzRomParser.resolveFlashSteps(inspection, FlashMode.SAVE_USER_DATA)
        assertEquals(1, saveSteps.size)
        assertEquals("boot", saveSteps[0].partition)

        val loaded = mutableMapOf<String, ByteArray>()
        TgzRomParser.streamSelectedImages(
            ByteArrayInputStream(tgzBytes),
            setOf("rom/images/boot.img")
        ) { name, bytes -> loaded[name] = bytes }
        assertEquals(bootData.toList(), loaded["rom/images/boot.img"]?.toList())
    }

    @Test
    fun recoveryRomInspector_validatesZipPackages() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("payload.bin"))
            zos.write(ByteArray(32))
            zos.closeEntry()
        }

        val valid = RecoveryRomInspector.inspect(ByteArrayInputStream(baos.toByteArray()))
        assertTrue(valid.isValidZip)
        assertTrue(valid.hasPayloadBin)
        assertEquals(1, valid.entryCount)

        val invalid = RecoveryRomInspector.inspect(ByteArrayInputStream("not-a-zip".toByteArray()))
        assertFalse(invalid.isValidZip)
        assertEquals(0, invalid.entryCount)
    }

    @Test
    fun remoteZipExtractor_parsesEocdAndCentralDirectory() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("images/boot.img"))
            zos.write("BOOT_PAYLOAD".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("images/vbmeta.img"))
            zos.write("VBMETA_PAYLOAD".toByteArray())
            zos.closeEntry()
        }
        val zipBytes = baos.toByteArray()
        val eocdPos = RemoteZipExtractor.findEocdOffsetInTail(zipBytes)
        assertTrue(eocdPos >= 0)

        val eocdBuf = ByteBuffer.wrap(zipBytes, eocdPos, zipBytes.size - eocdPos)
            .slice()
            .order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = eocdBuf.getInt(12)
        val cdOffset = eocdBuf.getInt(16)
        val cdBytes = zipBytes.copyOfRange(cdOffset, cdOffset + cdSize)

        val entries = RemoteZipExtractor.parseCentralDirectoryBytes(cdBytes)
        assertEquals(2, entries.size)
        assertEquals("images/boot.img", entries[0].fileName)
        assertEquals("images/vbmeta.img", entries[1].fileName)
    }

    @Test
    fun xiaomiCookieParser_extractsTokenAndUserIdStrictly() {
        val validCookie = "userId=198273645; new_bbs_serviceToken=AbCdEf1234567890XYZ_token; path=/"
        val auth = XiaomiCookieParser.extractAuthFromCookies(validCookie)
        assertEquals("198273645", auth?.userId)
        assertEquals("AbCdEf1234567890XYZ_token", auth?.serviceToken)

        assertEquals(null, XiaomiCookieParser.extractServiceTokenFromCookies("new_bbs_serviceToken=deleted;"))
        assertEquals(null, XiaomiCookieParser.extractServiceTokenFromCookies("new_bbs_serviceToken=short;"))
        assertTrue(XiaomiCookieParser.isAllowedXiaomiHost("account.xiaomi.com"))
        assertTrue(XiaomiCookieParser.isAllowedXiaomiHost("sgp-api.buy.mi.com"))
        assertFalse(XiaomiCookieParser.isAllowedXiaomiHost("evil.example.com"))
    }

    private fun buildTgz(files: Map<String, ByteArray>): ByteArray {
        val tarOut = ByteArrayOutputStream()
        files.forEach { (name, content) ->
            val header = ByteArray(512)
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, minOf(nameBytes.size, 100))
            val mode = "0000644\u0000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(mode, 0, header, 100, mode.size)
            val sizeStr = String.format("%011o\u0000", content.size).toByteArray(Charsets.US_ASCII)
            System.arraycopy(sizeStr, 0, header, 124, sizeStr.size)
            header[156] = '0'.code.toByte()
            val ustar = "ustar\u000000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(ustar, 0, header, 257, ustar.size)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            val checksum = header.sumOf { it.toInt() and 0xFF }
            val chkStr = String.format("%06o\u0000 ", checksum).toByteArray(Charsets.US_ASCII)
            System.arraycopy(chkStr, 0, header, 148, chkStr.size)

            tarOut.write(header)
            tarOut.write(content)
            val rem = content.size % 512
            if (rem != 0) tarOut.write(ByteArray(512 - rem))
        }
        tarOut.write(ByteArray(1024)) // end-of-archive blocks

        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(tarOut.toByteArray()) }
        return gzOut.toByteArray()
    }
}
