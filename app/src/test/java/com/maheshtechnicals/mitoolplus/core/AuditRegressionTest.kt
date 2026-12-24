package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.FastbootAction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for the v2.2.0 audit (download / catalog / updater findings). */
class AuditRegressionTest {
    private fun asset(n: String) = RootAsset(n, 1L, "https://x/$n", 0L, "")

    // D08 — x86 must never pick the x86_64 build
    @Test fun d08_x86DoesNotMatchX8664_evenWhenListedFirst() {
        val a = listOf(asset("app-x86_64.apk"), asset("app-x86.apk"))
        assertEquals("app-x86.apk", RootCatalog.bestAsset(a, listOf("x86"))!!.name)
        assertEquals("app-x86_64.apk", RootCatalog.bestAsset(a, listOf("x86_64", "x86"))!!.name)
    }
    @Test fun d08_unsupportedOnlyAndAmbiguousReturnNull() {
        assertNull(RootCatalog.bestAsset(listOf(asset("app-x86.apk")), listOf("arm64-v8a")))
        assertNull(RootCatalog.bestAsset(listOf(asset("a.apk"), asset("b.apk")), listOf("arm64-v8a")))
    }
    @Test fun d08_universalAndSingleUntaggedAreAccepted() {
        assertEquals("app-universal.apk", RootCatalog.bestAsset(listOf(asset("app-x86.apk"), asset("app-universal.apk")), listOf("arm64-v8a"))!!.name)
        assertEquals("only.apk", RootCatalog.bestAsset(listOf(asset("only.apk")), listOf("arm64-v8a"))!!.name)
    }
    @Test fun d08_spoofedVariantNeverAutoChosen() {
        assertNull(RootCatalog.bestAsset(listOf(asset("ksu-spoofed-arm64-v8a.apk")), listOf("arm64-v8a")))
    }

    // D03 — Content-Range must describe exactly the requested interval
    @Test fun d03_contentRangeValidation() {
        assertTrue(RomDownloader.contentRangeMatches("bytes 0-99/1000", 0, 99, 1000))
        assertFalse(RomDownloader.contentRangeMatches("bytes 100-199/1000", 0, 99, 1000)) // wrong offset, same length
        assertFalse(RomDownloader.contentRangeMatches("bytes 0-99/999", 0, 99, 1000))
        assertFalse(RomDownloader.contentRangeMatches(null, 0, 99, 1000))
        assertFalse(RomDownloader.contentRangeMatches("garbage", 0, 99, 1000))
    }

    // D06 — external names become one safe path component
    @Test fun d06_safeNames() {
        assertEquals("x.zip", RomDownloader.safeName("../../etc/x.zip", "f"))
        assertEquals("f", RomDownloader.safeName("..", "f"))
        assertEquals("f", RomDownloader.safeName("", "f"))
        assertEquals("a_b.zip", RomDownloader.safeName("a:b.zip", "f"))
    }

    // D09 — module names / timestamps
    @Test fun d09_plusStaysPlusAndBadEscapeNeverThrows() {
        assertEquals("a+b.zip", urlFileName("https://h/p/a+b.zip", "f"))
        assertEquals("a b.zip", urlFileName("https://h/p/a%20b.zip", "f"))
        assertNotNull(urlFileName("https://h/p/%ZZ.zip", "f"))
        assertEquals("f", urlFileName("https://h/p/..", "f"))
    }
    @Test fun d09_timestampBounds() {
        assertEquals(0L, ModuleCatalog.safeTime(1e18))
        assertEquals(0L, ModuleCatalog.safeTime(Double.NaN))
        assertEquals(1_700_000_000L, ModuleCatalog.safeTime(1_700_000_000.0))
    }
    @Test fun d09_malformedRecordIsSkippedOthersLoad() {
        val json = """{"modules":[
          {"id":"bad","name":"Bad","versions":"oops"},
          {"id":"nohttp","name":"N","versions":[{"zipUrl":"ftp://x/a.zip","timestamp":1700000000}]},
          {"id":"huge","name":"H","versions":[{"version":"1","versionCode":1,"zipUrl":"https://h/a.zip","timestamp":1e30}]},
          {"id":"ok","name":"Ok","versions":[{"version":"1","versionCode":1,"zipUrl":"https://h/a%2Bb.zip","timestamp":1700000000}]}
        ]}"""
        val mods = ModuleCatalog.parse(json)
        assertEquals(listOf("huge", "ok"), mods.map { it.id }.sorted())
        assertEquals("", mods.first { it.id == "huge" }.let { it.item(it.versions[0]).date })
        assertEquals("a+b.zip", mods.first { it.id == "ok" }.let { it.item(it.versions[0]).fileName })
    }

    // D02 — only verified (or checksum-less) finished files are usable
    private fun task(verified: Boolean?, sha: String = "", status: DlStatus = DlStatus.DONE) = DownloadTask(
        "i", DlItem(id = "i", kind = DlKind.ROOT_MANAGER, title = "t", subtitle = "", version = "", channel = "", sha256 = sha, link = "https://h/x", fileName = "x.apk"),
        java.io.File("x"), status, verified = verified)
    @Test fun d02_usabilityRule() {
        val sha = "a".repeat(64)
        assertTrue(task(true, sha).usable)
        assertFalse(task(false, sha).usable)
        assertFalse(task(null, sha).usable)          // restored, checksum available but not checked
        assertTrue(task(null, "").usable)            // nothing published: usable but never "verified"
        assertFalse(task(false, "").usable)
        assertFalse(task(true, sha, DlStatus.PAUSED).usable)
    }

    // E02 — a fresh output must reach its declared length (all-zero images, zero tails)
    @Test fun e02_outputIsExtendedToDeclaredLength() {
        val f = java.io.File.createTempFile("e02", ".img")
        try {
            java.nio.channels.FileChannel.open(f.toPath(), java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.READ).use { ch ->
                com.maheshtechnicals.mitoolplus.universal.script.ensureLogicalLength(ch, 8192)
                ch.write(java.nio.ByteBuffer.wrap(byteArrayOf(7, 7)), 0)
            }
            assertEquals(8192L, f.length())
            val b = f.readBytes()
            assertEquals(7, b[0].toInt()); assertTrue(b.drop(2).all { it.toInt() == 0 })
        } finally { f.delete() }
    }

    // F01 — modes never fall back to an incompatible script
    @Test fun f01_preserveModeRejectsCleanOnlyScript() {
        assertNull(TgzRomParser.selectBestScript(mapOf("flash_all.sh" to "clean-only"), com.maheshtechnicals.mitoolplus.data.model.FlashMode.SAVE_USER_DATA))
    }
    @Test fun f01_matchingPreserveScriptStillWins() {
        val scripts = linkedMapOf("flash_all.sh" to "clean-only", "flash_all_except_storage.sh" to "preserve")
        assertEquals("preserve", TgzRomParser.selectBestScript(scripts, com.maheshtechnicals.mitoolplus.data.model.FlashMode.SAVE_USER_DATA))
    }
    @Test fun f01_lockModeNeedsALockScript() {
        assertNull(TgzRomParser.selectBestScript(mapOf("flash_all.sh" to "x"), com.maheshtechnicals.mitoolplus.data.model.FlashMode.CLEAN_ALL_AND_LOCK))
    }
    @Test fun f01_imageOnlyPackageIsNotACleanOrLockPlan() {
        val imgs = mapOf("images/boot.img" to 10L, "images/userdata.img" to 10L)
        assertTrue(TgzRomParser.resolveFlashActions(emptyMap(), imgs, com.maheshtechnicals.mitoolplus.data.model.FlashMode.CLEAN_ALL).isEmpty())
        assertTrue(TgzRomParser.resolveFlashActions(emptyMap(), imgs, com.maheshtechnicals.mitoolplus.data.model.FlashMode.CLEAN_ALL_AND_LOCK).isEmpty())
        val keep = TgzRomParser.resolveFlashActions(emptyMap(), imgs, com.maheshtechnicals.mitoolplus.data.model.FlashMode.SAVE_USER_DATA)
        assertEquals(listOf("boot"), keep.filterIsInstance<com.maheshtechnicals.mitoolplus.data.model.FastbootAction.Flash>().map { it.partition })
    }
    @Test fun f01_preserveModeBlocksUserdataAndMetadataWrites() {
        assertTrue(TgzRomParser.violatesPreserveMode(FastbootAction.Erase("userdata")))
        assertTrue(TgzRomParser.violatesPreserveMode(FastbootAction.Erase("metadata")))
        assertTrue(TgzRomParser.violatesPreserveMode(FastbootAction.Flash("userdata", "userdata.img")))
        assertFalse(TgzRomParser.violatesPreserveMode(FastbootAction.Flash("boot", "boot.img")))
    }
}

class FlashPreflightTest {
    private fun check(rc: String = "lmi", ra: String = "5", dc: String = "lmi", da: String = "3", lock: Boolean = false) =
        FlashPreflight.blockReason(rc, ra, dc, da, lock)

    @Test fun f06_compatibleCaseIsAllowed() { assertNull(check()); assertNull(check(lock = true)) }
    @Test fun f06_unknownDeviceCodenameBlocks() { assertTrue(check(dc = "—")!!.contains("codename")); assertTrue(check(dc = "")!!.isNotEmpty()) }
    @Test fun f06_wrongProductBlocks() { assertTrue(check(dc = "sweet")!!.contains("mismatch")) }
    @Test fun f06_deviceRollbackAboveRomBlocks() { assertTrue(check(da = "9")!!.contains("Anti-Rollback")) }
    @Test fun f06_relockNeedsKnownRollbackPair() {
        assertTrue(check(da = "", lock = true)!!.contains("Relock"))
        assertTrue(check(ra = "", lock = true)!!.contains("Relock"))
        // A ROM that declares ARB needs the phone's (audit E05); one that declares none does not.
        assertTrue(check(da = "", lock = false)!!.contains("anti-rollback"))
        assertNull(check(ra = "", da = "", lock = false))
    }
}

class TargetNameTest {
    @Test fun f15_blankOrMalformedTargetsAreRejected() {
        assertFalse(MiFlashRomManager.isValidPartitionName(""))
        assertFalse(MiFlashRomManager.isValidPartitionName("boot; erase userdata"))
        assertFalse(MiFlashRomManager.isValidPartitionName("../x"))
        assertTrue(MiFlashRomManager.isValidPartitionName("vendor_boot"))
    }
}
