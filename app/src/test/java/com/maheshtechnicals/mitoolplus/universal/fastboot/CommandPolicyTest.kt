package com.maheshtechnicals.mitoolplus.universal.fastboot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Audit F14: every spelling of a destructive command is classified the same way. */
class CommandPolicyTest {
    @Test
    fun recognizesDestructivePlanCommandsAndOrdinaryBootFlash() {
        listOf("fastboot delete-logical-partition my_product_a", "create-logical-partition:product_a:64",
            "resize-logical-partition:my_stock_a:64", "fastboot snapshot-update cancel",
            "reboot-edl", "fastboot reboot edl", "fastboot --slot=a flash super super.img").forEach {
            assertTrue(it, CommandPolicy.isDestructive(it))
        }
        assertFalse(CommandPolicy.isDestructive("fastboot flash boot boot.img"))
    }

    @Test fun destructiveSpellings() {
        listOf(
            "erase userdata", "erase:userdata", "fastboot erase metadata", "format userdata", "format:data", "-w", "--wipe", "wipe",
            "wipe-super", "update-super:super:wipe", "oem lock", "oem unlock", "flashing lock", "flashing lock_critical",
            "flashing unlock", "delete-logical-partition:system_b", "resize-logical-partition system_a 0",
            "create-logical-partition:product_a:0", "snapshot-update cancel", "flash xbl", "flash super", "flash userdata_a",
            "reboot edl", "fastboot  ERASE   userdata"
        ).forEach { assertTrue("should need confirmation: $it", CommandPolicy.isDestructive(it)) }
    }
    @Test fun safeCommands() {
        listOf("getvar all", "getvar:current-slot", "devices", "reboot", "reboot bootloader", "set_active a", "flash boot", "flash vendor_boot_b", "help", "")
            .forEach { assertFalse("should be allowed directly: $it", CommandPolicy.isDestructive(it)) }
    }
    @Test fun userDataTargets() {
        assertTrue(CommandPolicy.touchesUserData("-w"))
        assertTrue(CommandPolicy.touchesUserData("erase userdata"))
        assertFalse(CommandPolicy.touchesUserData("erase cache2"))
    }

    // ---- Universal Flasher audit (E2, E7, B9) ----
    @Test fun radioIdentityAndVerifiedBootPartitionsNeedConfirmation() {
        listOf("efs", "modemst1", "modemst2", "fsg", "nvram", "nvdata", "devinfo", "frp", "misc", "seccfg", "vbmeta", "vbmeta_system", "persist")
            .forEach { assertTrue("flash $it", CommandPolicy.isDestructive("fastboot flash $it x.img")) }
        assertFalse(CommandPolicy.isDestructive("fastboot flash boot boot.img"))
        assertFalse(CommandPolicy.isDestructive("fastboot flash dtbo dtbo.img"))
        assertTrue(CommandPolicy.CRITICAL_PARTITIONS.containsAll(listOf("efs", "vbmeta", "modemst1")))
    }

    @Test fun xiaomiBothSlotNamesAreJudgedLikeTheBaseName() {
        assertTrue(CommandPolicy.isDestructive("fastboot flash xbl_ab xbl.img"))
        assertTrue(CommandPolicy.isDestructive("fastboot flash abl_ab abl.img".replace("abl_ab", "abl_ab")))
        assertEquals("xbl", CommandPolicy.stripSlot("xbl_ab"))
        assertEquals("boot", CommandPolicy.stripSlot("boot_b"))
    }

    @Test fun flashRawAndFlagsStillFindTheRealTarget() {
        assertTrue(CommandPolicy.isDestructive("fastboot flash:raw bootloader x.img"))
        assertTrue(CommandPolicy.isDestructive("fastboot flash --slot=all efs efs.img"))
        assertTrue(CommandPolicy.touchesUserData("fastboot flash:raw userdata data.img"))
    }

    @Test fun edlThroughOemIsDestructive() {
        assertTrue(CommandPolicy.isDestructive("fastboot oem edl"))
        assertTrue(CommandPolicy.isDestructive("oem reboot-edl"))
    }

    @Test fun adbShellCommandsThatDeleteOrOverwriteNeedConfirmation() {
        listOf(
            "adb shell rm -rf /sdcard/*", "adb shell dd if=/dev/zero of=/dev/block/by-name/boot", "adb shell su -c reboot",
            "adb shell pm clear com.android.settings", "adb shell recovery --wipe_data", "adb reboot edl", "adb root",
            "adb shell mkfs.f2fs /dev/block/sda1", "adb shell echo x > /dev/block/mmcblk0p1", "adb -s ABC123 shell rm /data/x",
            "adb disable-verity", "adb remount"
        ).forEach { assertTrue("should need confirmation: $it", CommandPolicy.isDestructive(it)) }
        listOf("adb devices", "adb shell getprop ro.product.device", "adb shell ls /sdcard", "adb reboot recovery", "adb reboot", "adb sideload rom.zip")
            .forEach { assertFalse("should run directly: $it", CommandPolicy.isDestructive(it)) }
    }
}
