package com.maheshtechnicals.mitoolplus.universal.script

import com.maheshtechnicals.mitoolplus.core.TgzRomParser
import com.maheshtechnicals.mitoolplus.data.model.FastbootAction
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.universal.fastboot.DeviceInfo
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootResponse
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootSimulatedDevice
import com.maheshtechnicals.mitoolplus.universal.fastboot.ResponseType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PendingFixesTest {

    // -w used to swallow the command on its line, or be swallowed by it (B22).
    @Test fun wipeOptionKeepsTheCommandOnItsLine() {
        val flash = FlashScriptParser.parseScriptDetailed("fastboot -w flash boot boot.img")
        assertEquals(listOf(TaskType.FLASH, TaskType.WIPE), flash.tasks.map { it.type })
        assertEquals("boot", flash.tasks[0].partition)
        val trailing = FlashScriptParser.parseScriptDetailed("fastboot flash boot boot.img -w")
        assertEquals(listOf(TaskType.FLASH, TaskType.WIPE), trailing.tasks.map { it.type })
        val reboot = FlashScriptParser.parseScriptDetailed("fastboot -w reboot")
        assertEquals(listOf(TaskType.WIPE, TaskType.REBOOT), reboot.tasks.map { it.type })
    }

    @Test fun wipeInACommentOrEchoAddsNothing() {
        val r = FlashScriptParser.parseScriptDetailed(
            "rem fastboot -w flash boot boot.img\necho run fastboot -w reboot\nfastboot flash boot boot.img || echo -w"
        )
        assertEquals(listOf(TaskType.FLASH), r.tasks.map { it.type })
    }

    @Test fun wipeWithUpdateIsBlocked() {
        assertTrue(FlashScriptParser.parseScriptDetailed("fastboot -w update image.zip").blockingIssues.isNotEmpty())
    }

    // A value assigned in a branch nobody could evaluate is unknown afterwards (B15).
    @Test fun variableAssignedInUnknownBranchBlocks() {
        val r = FlashScriptParser.parseScriptDetailed(
            "P=boot_a\nif [ \$(getprop x) ]; then\nP=boot_b\nfi\nfastboot flash \$P boot.img"
        )
        assertTrue(r.blockingIssues.isNotEmpty())
    }

    @Test fun laterBranchAfterAnUnknownOneIsNotChosen() {
        val r = FlashScriptParser.parseScriptDetailed(
            "if [ \$(getprop x) ]; then\necho hi\nelif true; then\nfastboot flash boot boot.img\nfi"
        )
        assertTrue(r.tasks.none { it.type == TaskType.FLASH })
        assertTrue(r.blockingIssues.isNotEmpty())
    }

    // Mi Flash: the chosen mode and the script's lock command must agree (B13).
    private val images = mapOf("images/boot.img" to 4096L)
    private val locking = "fastboot flash boot images/boot.img\nfastboot oem lock"
    private val open = "fastboot flash boot images/boot.img"

    private fun blocked(mode: FlashMode, name: String, script: String) =
        TgzRomParser.resolveFlashActions(mapOf(name to script), images, mode)
            .let { a -> a.size == 1 && (a[0] as? FastbootAction.SkippedNotice)?.reason?.startsWith("Blocked") == true }

    @Test fun cleanFlashNeverRelocks() = assertTrue(blocked(FlashMode.CLEAN_ALL, "flash_all.sh", locking))

    @Test fun lockModeNeedsALockCommand() {
        assertTrue(blocked(FlashMode.CLEAN_ALL_AND_LOCK, "flash_all_lock.sh", open))
        assertFalse(blocked(FlashMode.CLEAN_ALL_AND_LOCK, "flash_all_lock.sh", locking))
    }

    @Test fun unsupportedCommandsAreReportedNotDropped() {
        val actions = TgzRomParser.parseScriptActions("$open\nfastboot format userdata", images)
        assertTrue(actions.any { it is FastbootAction.SkippedNotice && it.reason.contains("format") })
    }

    // Phone checks before the first write (B3, B5, B18).
    private fun flash(partition: String, id: Int = 1) = FlashTask(id, TaskType.FLASH, "fastboot flash $partition boot.img",
        partition = partition, fileName = "boot.img", fileSize = 4096L)

    @Test fun aOnlyPhoneIsRefusedBeforeAnyWrite() = runBlocking {
        val device = device(
            "getvar:has-slot:boot" to FastbootResponse(ResponseType.OKAY, "no"),
            "getvar:current-slot" to FastbootResponse(ResponseType.FAIL, "")
        )
        val info = DeviceInfo(currentSlot = "")
        val ok = run(device, listOf(flash("boot_a")), info)
        assertFalse(device.commands.toString(), ok)
        assertTrue(device.commands.toString(), device.commands.none { it.startsWith("flash") || it.startsWith("download") })
    }

    @Test fun resizeIsSkippedForAPartitionThePhoneCallsPhysical() = runBlocking {
        val image = flash("system_b", 2).copy(fileName = "system_b.img", rawCommandLine = "fastboot flash system_b system_b.img")
        val (resize, write) = requireNotNull(reviewedImageResize(image, 4096L))
        val device = device(
            resize.rawCommandLine.removePrefix("fastboot ").replace(' ', ':') to FastbootResponse(ResponseType.FAIL, "No such partition"),
            "getvar:is-logical:system_b" to FastbootResponse(ResponseType.OKAY, "no")
        )
        assertTrue(run(device, listOf(resize.copy(id = 1), write), null))
        assertTrue("flash:system_b" in device.commands)
    }

    private fun device(vararg responses: Pair<String, FastbootResponse>) =
        FastbootSimulatedDevice(commandResponses = mapOf(*responses)).apply { simulateRebootToFastbootd() }

    private suspend fun CoroutineScope.run(device: FastbootSimulatedDevice, tasks: List<FlashTask>, info: DeviceInfo?): Boolean {
        val bytes = ByteArray(4096)
        val executor = FlashExecutor(null, { device }, { device.currentMode }, { info },
            { mode, _ -> device.reconnect(mode) },
            exactImageSource = { FlashExecutor.ResolvedSource(bytes.size.toLong()) { bytes.inputStream() } })
        val result = CompletableDeferred<Boolean>()
        executor.executeTasks(tasks, this, tasks.filter { it.isDestructive }.map { it.confirmationKey() }.toSet()) { result.complete(it) }
        return withTimeout(3000) { result.await() }
    }
}
