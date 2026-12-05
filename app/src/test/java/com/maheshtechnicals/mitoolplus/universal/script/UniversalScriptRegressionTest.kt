package com.maheshtechnicals.mitoolplus.universal.script

import com.maheshtechnicals.mitoolplus.core.TgzRomParser
import com.maheshtechnicals.mitoolplus.data.model.FastbootAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UniversalScriptRegressionTest {

    @Test
    fun tgzRomParser_preservesFlagsAndSlotAndLogicalCommands() {
        val script = """
            #!/bin/bash
            fastboot $* snapshot-update cancel
            fastboot $* delete-logical-partition system_b
            fastboot $* create-logical-partition system_b 1024000
            fastboot $* resize-logical-partition system_b 2048000
            fastboot $* --disable-verity --disable-verification --slot=b flash vbmeta images/vbmeta.img
            fastboot $* -w
            fastboot $* --set-active=b
            fastboot $* wipe-super images/super_empty.img
            fastboot $* flash crclist images/crclist.txt
            fastboot $* oem lock
        """.trimIndent()

        val images = mapOf(
            "images/vbmeta.img" to 8192L,
            "images/super_empty.img" to 4096L
        )
        val actions = TgzRomParser.parseScriptActions(script, images, isAbDevice = true)

        assertTrue(actions.contains(FastbootAction.SnapshotCancel))
        assertTrue(actions.contains(FastbootAction.DeleteLogical("system_b")))
        assertTrue(actions.contains(FastbootAction.CreateLogical("system_b", 1024000L)))
        assertTrue(actions.contains(FastbootAction.ResizeLogical("system_b", 2048000L)))
        assertTrue(
            actions.contains(
                FastbootAction.Flash(
                    partition = "vbmeta_b",
                    imageFileName = "images/vbmeta.img",
                    sizeBytes = 8192L,
                    disableVerity = true,
                    disableVerification = true
                )
            )
        )
        assertTrue(actions.contains(FastbootAction.Erase("userdata")))
        assertTrue(actions.contains(FastbootAction.Erase("metadata")))
        assertTrue(actions.contains(FastbootAction.SetActiveSlot("b")))
        assertTrue(actions.contains(FastbootAction.WipeSuper("images/super_empty.img", 4096L)))
        assertTrue(actions.any { it is FastbootAction.SkippedNotice && it.reason.contains("crclist") })
        assertTrue(actions.contains(FastbootAction.OemCommand("lock")))
    }

    @Test
    fun tgzRomParser_xiaomiSaveUserDataOmitsUserdataErase() {
        val script = """
            fastboot $* flash boot_ab `dirname $0`/images/boot.img
            fastboot $* erase cache
            fastboot $* set_active a
        """.trimIndent()
        val images = mapOf("rom/images/boot.img" to 64L * 1024L * 1024L)
        val actions = TgzRomParser.parseScriptActions(script, images, isAbDevice = true)
        assertEquals(4, actions.size)
        assertEquals("boot_a", (actions[0] as FastbootAction.Flash).partition)
        assertEquals("boot_b", (actions[1] as FastbootAction.Flash).partition)
        assertEquals(FastbootAction.Erase("cache"), actions[2])
        assertEquals(FastbootAction.SetActiveSlot("a"), actions[3])
    }
}
