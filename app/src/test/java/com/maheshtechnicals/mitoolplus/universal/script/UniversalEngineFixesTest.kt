package com.maheshtechnicals.mitoolplus.universal.script

import com.github.luben.zstd.Zstd
import com.maheshtechnicals.mitoolplus.universal.fastboot.CommandPolicy
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootMode
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootSimulatedDevice
import com.maheshtechnicals.mitoolplus.universal.service.ForegroundOwners
import com.maheshtechnicals.mitoolplus.universal.service.PreviousRunLabel
import com.maheshtechnicals.mitoolplus.universal.vm.rebootArrived
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

/** Universal engine audit, second pass (findings G-xx). */
class UniversalEngineFixesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun parse(script: String) = FlashScriptParser.parseScriptDetailed(script.trimIndent())
    private fun flashed(result: FlashScriptParser.ScriptParseResult) =
        result.tasks.filter { it.type == TaskType.FLASH }.map { it.partition }
    private fun images(vararg names: String) = names.map { PartitionImageSource(it, size = 4096L) }

    // ---- G-14: in ADB mode the "adb " prefix is optional ----
    @Test fun bareShellCommandsAreJudgedAsShellCommandsInAdbMode() {
        listOf("rm -rf /sdcard", "shell rm -rf /data/media", "adb shell:rm -rf /data", "shell:rm x",
            "dd if=/dev/zero of=/dev/block/by-name/boot", "sh -c \"rm -rf /sdcard\"", "/system/bin/rm -rf /sdcard", "reboot edl"
        ).forEach { assertTrue(it, CommandPolicy.isDestructive(it, adbMode = true)) }
        listOf("getprop ro.product.model", "dumpsys battery", "devices", "reboot", "shell ls /sdcard", "sideload rom.zip")
            .forEach { assertFalse(it, CommandPolicy.isDestructive(it, adbMode = true)) }
        assertFalse(CommandPolicy.isDestructive("getvar all"))
    }

    // ---- G-09: GPT partitions ----
    @Test fun gptPartitionNamesAreValidAndCritical() {
        assertTrue(FlashExecutor.isValidPartitionName("partition:0"))
        assertFalse(FlashExecutor.isValidPartitionName("partition:x"))
        assertFalse(FlashExecutor.isValidPartitionName("a b"))
        assertTrue(CommandPolicy.isDestructive("fastboot flash partition:0 gpt_both0.bin"))
        assertTrue(CommandPolicy.isDestructive("flash:partition:5"))
    }

    @Test fun anInvalidPartitionNameIsFoundBeforeTheFirstWrite() = runBlocking {
        val device = FastbootSimulatedDevice()
        val tasks = listOf(
            FlashTask(1, TaskType.ERASE, "fastboot erase boot", partition = "boot"),
            FlashTask(2, TaskType.ERASE, "fastboot erase bad:name", partition = "bad:name")
        )
        assertFalse(run(device, tasks))
        assertTrue(device.commands.toString(), device.commands.none { it.startsWith("erase") })
    }

    // ---- G-02: Xiaomi anti-rollback block ----
    @Test fun xiaomiAntiRollbackBlockDoesNotSwallowTheScript() {
        for (empty in listOf("[%version%] EQU []", "[!version!] EQU []")) {
            val script = """
                @echo off
                fastboot %* getvar product 2>&1 | findstr /r /c:"^product: *venus" || echo Missmatching image and device && exit /B 1
                set CURRENT_ANTI_VER=1
                for /f "tokens=2 delims=: " %%i in ('fastboot %* getvar anti 2^>^&1 ^| findstr /r /c:"anti:"') do (set version=%%i)
                if $empty set version=0
                if %version% GTR %CURRENT_ANTI_VER% (
                    echo "current device antirollback version is greater than this package"
                    exit /B 1
                )
                fastboot %* erase boot_ab || @echo "Erase boot error" && exit /B 1
                fastboot %* flash partition:0 %~dp0images\gpt_both0.bin || @echo "Flash partition:0 error" && exit /B 1
                fastboot %* flash xbl_ab %~dp0images\xbl.elf || @echo "Flash xbl_ab error" && exit /B 1
                fastboot %* reboot
            """
            val result = parse(script)
            assertEquals(empty, emptyList<String>(), result.blockingIssues)
            assertEquals(listOf("partition:0", "xbl_ab"), flashed(result))
            assertEquals("venus", result.expectedProduct)
        }
    }

    @Test fun shellIfIsStillTreatedAsABlock() {
        val result = parse(
            """
            if [ $? -ne 0 ] ; then echo "error"; exit 1; fi
            if command -v fastboot
            then
              echo ok
            fi
            fastboot flash boot boot.img
            """
        )
        assertEquals(emptyList<String>(), result.blockingIssues)
        assertEquals(listOf("boot"), flashed(result))
    }

    // ---- G-03: functions and subroutines ----
    @Test fun callsToAFunctionThatFlashesBlockThePlan() {
        val multiLine = """
            flash_part() {
              fastboot flash "${'$'}1" "${'$'}2"
            }
            flash_part boot boot.img
            fastboot flash dtbo dtbo.img
        """
        val oneLine = """
            flash_part() { fastboot flash "${'$'}1" "${'$'}2"; }
            flash_part vbmeta vbmeta.img
            fastboot flash dtbo dtbo.img
        """
        for (script in listOf(multiLine, oneLine)) {
            val result = parse(script)
            assertEquals(listOf("dtbo"), flashed(result))
            assertTrue(result.blockingIssues.toString(), result.blockingIssues.any { it.contains("flash_part") })
        }
    }

    @Test fun anUncalledOrHarmlessFunctionDoesNotBlock() {
        val result = parse(
            """
            log() { echo "${'$'}1"; }
            unused() { fastboot erase userdata; }
            log hello
            fastboot flash boot boot.img
            """
        )
        assertEquals(emptyList<String>(), result.blockingIssues)
        assertEquals(listOf("boot"), flashed(result))
    }

    @Test fun batchSubroutineCallBlocks() {
        val result = parse(
            """
            fastboot flash boot boot.img
            call :wipe
            exit /b
            :wipe
            fastboot erase userdata
            exit /b
            """
        )
        assertTrue(result.blockingIssues.toString(), result.blockingIssues.any { it.contains("call :wipe") })
    }

    // ---- G-20: case and goto ----
    @Test fun caseArmsWithWritesBlock() {
        val result = parse(
            """
            read R
            case ${'$'}R in
              [yY]) fastboot erase metadata ;;
            esac
            fastboot flash boot boot.img
            """
        )
        assertTrue(result.blockingIssues.any { it.contains("case") })
        assertTrue(result.tasks.none { it.type == TaskType.ERASE })
    }

    @Test fun gotoThatSkipsAWipeBlocks() {
        val result = parse(
            """
            choice /m "Wipe data"
            if errorlevel 2 goto nowipe
            fastboot erase userdata
            :nowipe
            fastboot reboot
            """
        )
        assertTrue(result.blockingIssues.toString(), result.blockingIssues.any { it.contains("goto nowipe") })
    }

    @Test fun gotoAfterAFailedCommandDoesNotBlock() {
        val result = parse(
            """
            fastboot devices
            if errorlevel 1 goto nodevice
            fastboot flash boot boot.img
            if %errorlevel% neq 0 goto error
            fastboot flash dtbo dtbo.img || goto :eof
            fastboot reboot
            goto end
            :nodevice
            echo No device
            :error
            echo Flash failed
            pause
            :end
            """
        )
        assertEquals(emptyList<String>(), result.blockingIssues)
        assertEquals(listOf("boot", "dtbo"), flashed(result))
    }

    // ---- G-21 ----
    @Test fun commentsAndEchoNeverNameTheExpectedProduct() {
        val result = parse(
            """
            echo Checking your product: please wait
            REM Product: Redmi Note 12
            fastboot flash boot boot.img
            """
        )
        assertNull(result.expectedProduct)
    }

    // ---- G-04 ----
    @Test fun slotCannotBeRetargetedWhenAStepNamesNoSlot() {
        assertNull(FlashScriptParser.retargetSlot(parse("fastboot flash boot boot.img").tasks, "b"))
        val both = parse("fastboot flash boot_a boot.img\nfastboot flash boot_b boot.img\nfastboot set_active a").tasks
        val moved = requireNotNull(FlashScriptParser.retargetSlot(both, "b"))
        assertEquals(listOf("boot_a", "boot_b"), moved.filter { it.type == TaskType.FLASH }.map { it.partition })
        assertEquals("b", moved.single { it.type == TaskType.SET_ACTIVE }.slot)
    }

    // ---- G-05 / G-06 / G-25 / G-26 ----
    @Test fun keepDataLeavesDataAndPartitionTableImagesOut() {
        val source = images("boot.img", "userdata.img", "metadata.img", "gpt_both0.bin", "cust.img")
        val keep = RomZipExtractor.generateSequenceFromImages(source).filter { it.type == TaskType.FLASH }.map { it.partition }
        assertEquals(listOf("boot_a", "cust"), keep)
        val wipe = RomZipExtractor.generateSequenceFromImages(source, wipeData = true)
            .filter { it.type == TaskType.FLASH }.map { it.partition }
        assertTrue(wipe.containsAll(listOf("userdata", "metadata")))
        val attached = listOf(PartitionImageSource("my.img", size = 4096L, stemOverride = "userdata"))
        assertEquals(listOf("userdata"),
            RomZipExtractor.generateSequenceFromImages(attached, switchSlot = false).map { it.partition })
    }

    @Test fun theSlotIsOnlySwitchedWhenChosenOrSuperIsWritten() {
        val bootOnly = RomZipExtractor.generateSequenceFromImages(images("boot.img"), targetSlot = "b", switchSlot = false)
        assertTrue(bootOnly.none { it.type == TaskType.SET_ACTIVE })
        val logical = RomZipExtractor.generateSequenceFromImages(images("system.img"), targetSlot = "b", switchSlot = false)
        assertEquals("b", logical.single { it.type == TaskType.SET_ACTIVE }.slot)
    }

    @Test fun superIsNotWipedWithoutAnythingToWriteIntoIt() {
        val tasks = RomZipExtractor.generateSequenceFromImages(images("boot.img", "super_empty.img"), wipeSuper = true)
        assertTrue(tasks.none { FlashScriptParser.isWipeSuperTask(it) || it.type == TaskType.REBOOT_FASTBOOT })
    }

    // ---- G-01 / G-08 / G-17 / G-33 / G-38 ----
    @Test fun aReplacedImageIsNamedInTheShownCommand() {
        val step = parse("fastboot flash boot boot.img").tasks.single().withImage("patched.img", null, 1L)
        assertEquals("fastboot flash boot patched.img", step.rawCommandLine)
        val wipe = parse("fastboot wipe-super super_empty.img").tasks.single().withImage("other.img", null, 1L)
        assertEquals("fastboot wipe-super other.img", wipe.rawCommandLine)
    }

    @Test fun firmwareFilesAreRomFiles() {
        listOf("xbl.elf", "tz.mbn", "xbl_s.melf", "crclist.txt", "sparsecrclist.txt", "boot.img").forEach {
            assertTrue(it, RomZipExtractor.isRomFile(it))
        }
        assertFalse(RomZipExtractor.isRomFile("readme.txt"))
    }

    @Test fun rawStepsAreSentTheWayTheProtocolSpellsThem() {
        assertEquals("erase:userdata", FlashExecutor.rawWireCommand("fastboot format userdata"))
        assertEquals("flashing unlock_critical", FlashExecutor.rawWireCommand("fastboot flashing unlock_critical"))
        assertEquals("oem Set:Value ABC", FlashExecutor.rawWireCommand("fastboot oem Set:Value ABC"))
        assertEquals("snapshot-update:cancel", FlashExecutor.rawWireCommand("fastboot snapshot-update cancel"))
        assertEquals("reboot-edl", FlashExecutor.rawWireCommand("fastboot reboot edl"))
    }

    @Test fun usbAndSparseBlockErrorsAreNotReportedAsLocked() {
        fun kind(message: String) = FlashExecutor.diagnoseFailure(message, true).kind
        assertEquals(FlashFailureDiagnostic.Kind.DISCONNECTED,
            kind("Failed writing initial sparse block of chunk 1 (USB write failed)"))
        assertEquals(FlashFailureDiagnostic.Kind.LOCKED, kind("Flashing is not allowed in locked state"))
        assertEquals(FlashFailureDiagnostic.Kind.NO_SPACE, kind("Not enough space to resize partition"))
        assertEquals(FlashFailureDiagnostic.Kind.ERROR, kind("Resize must match the next reviewed image"))
    }

    @Test fun fileNamesSetATargetOnlyWhenTheySayOne() {
        val known = listOf("boot", "init_boot", "vendor_boot", "recovery", "vbmeta")
        assertEquals("boot", FlashScriptParser.guessPartition("boot_b.img", known))
        assertEquals("init_boot", FlashScriptParser.guessPartition("magisk_patched_init_boot-28100.img", known))
        assertEquals("recovery", FlashScriptParser.guessPartition("twrp-3.7-recovery.img", known))
        assertNull(FlashScriptParser.guessPartition("magisk_patched-28100_Ab1.img", known))
    }

    // ---- G-12 ----
    @Test fun sameNamedDifferentFilesAreReportedWithBothPaths() {
        fun file(path: String, content: String) =
            ScannedRomFile(path, path.substringAfterLast('/'), content.length.toLong(), content)
        val relevant: (String) -> Boolean = { it.endsWith(".img") }
        val conflict = findConflictingFiles(
            listOf(file("images/boot.img", "new"), file("backup/boot.img", "old")), relevant
        ) { a, b -> a == b }
        assertEquals("images/boot.img" to "backup/boot.img", conflict?.let { it.first.path to it.second.path })
        assertNull(findConflictingFiles(
            listOf(file("images/boot.img", "same"), file("copy/boot.img", "same"), file("a/x.txt", "1"), file("b/x.txt", "22")),
            relevant
        ) { a, b -> a == b })
        assertTrue(sameStreamContent("abc".byteInputStream(), "abc".byteInputStream()) {})
        assertFalse(sameStreamContent("abc".byteInputStream(), "abd".byteInputStream()) {})
    }

    // ---- G-15 / T21 ----
    @Test fun theServiceStaysWhileAnotherOwnerNeedsIt() {
        val owners = ForegroundOwners()
        owners.acquire("universal", "Unpacking ROM")
        owners.acquire("app", "Mi Flash")
        assertEquals("Unpacking ROM", owners.release("app", usbBusy = false))
        assertNull(owners.release("universal", usbBusy = false))
        assertFalse(owners.isActive("universal"))
        owners.acquire("app", "Mi Flash")
        owners.acquire("universal", "Unpacking ROM")
        assertEquals("Mi Flash", owners.release("universal", usbBusy = true))
        // Left over by a cancelled job: nothing holds the USB lease, so it does not keep the service alive.
        assertNull(owners.release("universal", usbBusy = false))
    }

    @Test fun theInterruptedLabelIsReadOncePerProcess() {
        var stored: String? = "Universal ROM Flash"
        val previous = PreviousRunLabel()
        val read = { stored.also { stored = null } }
        previous.capture(read)
        stored = "the current operation"
        assertEquals("Universal ROM Flash", previous.take(read))
        assertNull(previous.take(read))
    }

    // ---- T16 / G-34 ----
    @Test fun aRebootOnlyCountsWhenTheAskedModeCameBack() {
        assertTrue(rebootArrived(FastbootMode.ADB_RECOVERY, FastbootMode.ADB_SIDELOAD))
        assertFalse(rebootArrived(FastbootMode.ADB_SIDELOAD, FastbootMode.ADB_RECOVERY))
        assertFalse(rebootArrived(FastbootMode.FASTBOOTD, FastbootMode.BOOTLOADER))
        assertFalse(rebootArrived(null, FastbootMode.DISCONNECTED))
    }

    // ---- G-16: REPLACE_ZSTD (operation type 14) ----
    @Test fun zstdOperationsOfAFullOtaAreUnpacked() = runBlocking {
        val block = ByteArray(4096) { (it % 17).toByte() }
        val payload = folder.newFile("payload.bin")
        writePayload(payload, type = 14, data = Zstd.compress(block), image = block)
        val out = folder.newFolder("out")
        PayloadDumper.extractPayload(payload, out)
        assertArrayEquals(block, File(out, "boot.img").readBytes())
    }

    private fun writePayload(target: File, type: Int, data: ByteArray, image: ByteArray) {
        fun varint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while (v and 0x7FL.inv() != 0L) {
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
            out.write(v.toInt())
        }
        fun number(out: ByteArrayOutputStream, field: Int, value: Long) {
            varint(out, (field shl 3).toLong())
            varint(out, value)
        }
        fun bytes(out: ByteArrayOutputStream, field: Int, value: ByteArray) {
            varint(out, ((field shl 3) or 2).toLong())
            varint(out, value.size.toLong())
            out.write(value)
        }
        fun message(build: (ByteArrayOutputStream) -> Unit) = ByteArrayOutputStream().also(build).toByteArray()

        val manifest = message { m ->
            number(m, 3, 4096)
            bytes(m, 13, message { part ->
                bytes(part, 1, "boot".toByteArray())
                bytes(part, 7, message {
                    number(it, 1, image.size.toLong())
                    bytes(it, 2, MessageDigest.getInstance("SHA-256").digest(image))
                })
                bytes(part, 8, message { op ->
                    number(op, 1, type.toLong())
                    number(op, 2, 0)
                    number(op, 3, data.size.toLong())
                    bytes(op, 6, message {
                        number(it, 1, 0)
                        number(it, 2, 1)
                    })
                })
            })
        }
        DataOutputStream(target.outputStream()).use {
            it.writeInt(PayloadDumper.PAYLOAD_MAGIC)
            it.writeLong(2L)
            it.writeLong(manifest.size.toLong())
            it.writeInt(0)
            it.write(manifest)
            it.write(data)
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.run(device: FastbootSimulatedDevice, tasks: List<FlashTask>): Boolean {
        val executor = FlashExecutor(null, { device }, { device.currentMode }, { null }, { mode, _ -> device.reconnect(mode) })
        val done = CompletableDeferred<Boolean>()
        executor.executeTasks(tasks, this, tasks.filter { it.isDestructive }.map { it.confirmationKey() }.toSet()) { done.complete(it) }
        return withTimeout(3000) { done.await() }
    }
}
