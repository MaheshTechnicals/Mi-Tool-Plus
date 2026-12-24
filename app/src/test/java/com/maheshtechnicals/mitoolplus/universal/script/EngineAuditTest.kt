package com.maheshtechnicals.mitoolplus.universal.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Universal Flasher audit, plan engine: B1 (slots), B2 (look-alike files), B4 (set_active order). */
class EngineAuditTest {

    private fun parse(script: String) = FlashScriptParser.parseScriptDetailed(script.trimIndent())

    @Test fun explicitSlotBecomesTheRealTargetAndIsShownInThePlan() {
        val r = parse("fastboot flash --slot=b vbmeta vbmeta.img")
        assertEquals(listOf("vbmeta_b"), r.tasks.map { it.partition })
        assertEquals("fastboot flash vbmeta_b vbmeta.img", r.tasks[0].rawCommandLine)
        assertTrue(r.blockingIssues.isEmpty())
    }

    @Test fun slotAllWritesBothSlotsNotJustTheActiveOne() {
        val r = parse("fastboot flash --slot=all boot boot.img")
        assertEquals(listOf("boot_a", "boot_b"), r.tasks.map { it.partition })
        assertEquals(listOf(1, 2), r.tasks.map { it.id })
    }

    @Test fun partitionsThatHaveNoSlotKeepTheirName() {
        val r = parse("fastboot flash --slot=all super super.img")
        assertEquals(listOf("super"), r.tasks.map { it.partition })
    }

    @Test fun slotsThatNeedThePhoneAreBlockedNotGuessed() {
        for (slot in listOf("other", "current", "c")) {
            val r = parse("fastboot flash --slot=$slot boot boot.img")
            assertTrue("--slot=$slot", r.tasks.none { it.type == TaskType.FLASH })
            assertTrue("--slot=$slot", r.blockingIssues.any { it.contains("--slot=$slot") })
        }
    }

    @Test fun aSlotThatContradictsTheNameIsBlocked() {
        val r = parse("fastboot flash --slot=a boot_b boot_b.img")
        assertTrue(r.tasks.isEmpty())
        assertTrue(r.blockingIssues.single().contains("conflicts"))
    }

    @Test fun plainFlashWithoutSlotIsUntouched() {
        val r = parse("fastboot flash boot boot.img")
        assertEquals("boot", r.tasks.single().partition)
    }

    @Test fun vendorNeverTakesVendorBootAndSystemNeverTakesSystemExt() {
        assertFalse(extractedFileMatches("vendor.img", "vendor", "vendor_boot.img", null))
        assertFalse(extractedFileMatches("vendor.img", "vendor_a", "vendor_dlkm.img", "a"))
        assertFalse(extractedFileMatches("system.img", "system", "system_ext.img", null))
        assertFalse(extractedFileMatches("system.img", "system", "system_other.img", null))
        assertFalse(extractedFileMatches("boot.img", "boot", "boot_extra.img", null))
        assertTrue(extractedFileMatches("vendor.img", "vendor", "vendor.img", null))
        assertTrue(extractedFileMatches("", "vendor_b", "vendor_b.img", "b"))
        assertTrue(extractedFileMatches("system.img", "system_a", "SYSTEM.IMG", "a"))
    }

    @Test fun generatedPlanSwitchesTheSlotOnlyAfterEveryWrite() {
        val images = listOf("boot", "dtbo", "vbmeta", "system", "vendor").map {
            PartitionImageSource("$it.img", android.net.Uri.EMPTY, 4096L)
        }
        val tasks = RomZipExtractor.generateSequenceFromImages(images, targetSlot = "b")
        val setActive = tasks.filter { it.type == TaskType.SET_ACTIVE }
        assertEquals(1, setActive.size)
        val lastWrite = tasks.indexOfLast { it.type == TaskType.FLASH }
        assertTrue("set_active must come after the last flash", tasks.indexOf(setActive.single()) > lastWrite)
    }

    // ---- B6 / B7: nothing may vanish from the plan silently ----
    @Test fun chainedFastbootCommandsOnOneLineAreBlocked() {
        val r = parse("fastboot flash boot boot.img && fastboot flash dtbo dtbo.img")
        assertTrue(r.blockingIssues.any { it.contains("several fastboot commands") })
    }

    @Test fun unknownWritingVerbsAreBlockedNotDropped() {
        for (line in listOf("fastboot flash:raw boot boot.img", "fastboot flashall", "fastboot update image.zip")) {
            val r = parse(line)
            assertTrue(line, r.tasks.none { it.type == TaskType.FLASH })
            assertTrue(line, r.blockingIssues.any { it.contains("NOT in the plan") })
        }
    }

    @Test fun dynamicLoopListsAreBlocked() {
        val r = parse("""
            for p in boot ${'$'}EXTRA vbmeta; do
              fastboot flash ${'$'}p ${'$'}p.img
            done
        """)
        assertTrue(r.blockingIssues.any { it.contains("cannot be fully expanded") })
        val glob = parse("for f in *.img; do fastboot flash x x.img; done")
        assertTrue(glob.blockingIssues.any { it.contains("cannot be fully expanded") })
    }

    @Test fun harmlessLinesDoNotRaiseIssues() {
        val r = parse("""
            echo "fastboot flash failed, retry"
            # fastboot flash boot old.img
            fastboot devices
            fastboot getvar product
            fastboot reboot
        """)
        assertTrue(r.blockingIssues.toString(), r.blockingIssues.isEmpty())
    }

    // ---- B5 / B9 ----
    @Test fun phoneWideImagesKeepTheirPlainNameInAGeneratedPlan() {
        val images = listOf("boot", "userdata", "persist").map { PartitionImageSource("$it.img", android.net.Uri.EMPTY, 4096L) }
        // wipeData: with Keep Data a userdata image is left out of the plan altogether (G-06).
        val parts = RomZipExtractor.generateSequenceFromImages(images, targetSlot = "a", wipeData = true)
            .filter { it.type == TaskType.FLASH }.map { it.partition }
        assertTrue(parts.toString(), "userdata" in parts && "persist" in parts)
        assertTrue(parts.toString(), "userdata_a" !in parts && "persist_a" !in parts)
        assertTrue("boot_a" in parts)
    }

    @Test fun xiaomiBothSlotNamesNormaliseToTheBaseStem() {
        assertEquals("xbl", FlashScriptParser.normalizePartitionStem("xbl_ab.img"))
        assertEquals("boot", FlashScriptParser.normalizePartitionStem("boot_a.img"))
        assertEquals("boot", FlashScriptParser.normalizePartitionStem("boot.img"))
    }

    @Test fun scriptSetActiveFollowsTheChosenSlot() {
        val tasks = FlashScriptParser.parseScriptDetailed("fastboot flash boot_a boot.img\nfastboot --set-active=a").tasks
        val b = requireNotNull(FlashScriptParser.retargetSlot(tasks, "b"))
        // The activated slot is the one that gets flashed (G-04), never a slot the plan did not write.
        assertEquals("boot_b", b.single { it.type == TaskType.FLASH }.partition)
        assertEquals("fastboot flash boot_b boot.img", b.single { it.type == TaskType.FLASH }.rawCommandLine)
        assertEquals("b", b.single { it.type == TaskType.SET_ACTIVE }.slot)
        assertEquals("fastboot --set-active=b", b.single { it.type == TaskType.SET_ACTIVE }.rawCommandLine)
        assertEquals(null, FlashScriptParser.retargetSlot(tasks, "both"))   // not a single slot
    }

    @Test fun confirmationCoversVerityFlagsAndSlot() {
        val plain = FlashScriptParser.parseScriptDetailed("fastboot flash vbmeta vbmeta.img").tasks.single()
        val noVerity = FlashScriptParser.parseScriptDetailed("fastboot flash --disable-verity --disable-verification vbmeta vbmeta.img").tasks.single()
        assertTrue(plain.confirmationKey() != noVerity.confirmationKey())
        assertTrue(noVerity.displayName.contains("dm-verity off"))
    }

    @Test fun unresolvedSlotVariablesAreBlocked() {
        val r = parse("fastboot flash --slot=%S% boot boot.img")
        assertTrue(r.tasks.none { it.type == TaskType.FLASH })
        assertTrue(r.blockingIssues.any { it.contains("Unresolved variable in slot") })
    }
}
