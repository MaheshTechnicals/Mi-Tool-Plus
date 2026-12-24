/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal

import android.net.Uri
import com.maheshtechnicals.mitoolplus.universal.fastboot.*
import com.maheshtechnicals.mitoolplus.universal.script.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class FlashScriptParserTest {

    @Test
    fun xiaomiBatchExpandsMultilineLoopAndIgnoresRuntimeBranch() {
        val tasks = FlashScriptParser.parseScript(SampleScripts.xiaomiBatchLoop)
        assertEquals(listOf("boot", "dtbo"), tasks.map { it.partition })
        assertEquals(listOf("boot.img", "dtbo.img"), tasks.map { it.fileName })
    }

    @Test
    fun portBashExpandsMultilineLoopAndClassifiesLogicalSteps() {
        val tasks = FlashScriptParser.parseScript(SampleScripts.portBashLoop)
        assertEquals(listOf("my_product_a", "mi_ext_a", "my_product_b", ""), tasks.map { it.partition })
        assertEquals(TaskType.DELETE_LOGICAL, tasks[2].type)
        assertEquals("b", tasks.last().slot)
        assertTrue(tasks.all { it.phase == FlashingPhase.LOGICAL_DYNAMIC })
    }

    @Test
    fun testWindowsBatchParsing() {
        val batScript = """
            @echo off
            :: Nothing Phone Flash Script
            echo Flashing kernel...
            fastboot --set-active=a
            fastboot flash boot_a %~dp0\images\boot.img
            fastboot --disable-verity --disable-verification flash vbmeta_a vbmeta.img
            fastboot reboot fastboot
            echo Flashing system in fastbootd...
            fastboot flash system system.img
            fastboot erase userdata
            fastboot reboot
            pause
        """.trimIndent()

        val tasks = FlashScriptParser.parseScript(batScript)
        assertEquals(7, tasks.size)

        // 1. set active slot a
        assertEquals(TaskType.SET_ACTIVE, tasks[0].type)
        assertEquals("a", tasks[0].slot)

        // 2. flash boot_a with extracted file boot.img
        assertEquals(TaskType.FLASH, tasks[1].type)
        assertEquals("boot_a", tasks[1].partition)
        assertEquals("boot.img", tasks[1].fileName)
        assertEquals(FlashingPhase.FIRMWARE_BOOTLOADER, tasks[1].phase)

        // 3. flash vbmeta with verity flags disabled
        assertEquals(TaskType.FLASH, tasks[2].type)
        assertEquals("vbmeta_a", tasks[2].partition)
        assertEquals("vbmeta.img", tasks[2].fileName)
        assertTrue(tasks[2].disableVerity)
        assertTrue(tasks[2].disableVerification)
        assertEquals(FlashingPhase.FIRMWARE_BOOTLOADER, tasks[2].phase)

        // 4. reboot fastboot (switches to fastbootd!)
        assertEquals(TaskType.REBOOT_FASTBOOT, tasks[3].type)
        assertTrue(tasks[3].isRebootTask)
        assertEquals(FlashingPhase.FASTBOOTD_TRANSITION, tasks[3].phase)

        // 5. flash system (logical partition)
        assertEquals(TaskType.FLASH, tasks[4].type)
        assertEquals("system", tasks[4].partition)
        assertEquals("system.img", tasks[4].fileName)
        assertEquals(FlashingPhase.LOGICAL_DYNAMIC, tasks[4].phase)

        // 6. erase userdata
        assertEquals(TaskType.ERASE, tasks[5].type)
        assertEquals("userdata", tasks[5].partition)
        assertEquals(FlashingPhase.FINALIZATION, tasks[5].phase)

        // 7. reboot to system
        assertEquals(TaskType.REBOOT, tasks[6].type)
        assertEquals(FlashingPhase.FINALIZATION, tasks[6].phase)
    }

    @Test
    fun testBatWithArgumentsAndSlots() {
        val batScript = """
            @echo off
            fastboot %* flash --slot=all boot images\boot.img
            fastboot %* flash --slot=all dtbo images\dtbo.img
            fastboot %* flash --disable-verity --disable-verification vbmeta vbmeta.img
            fastboot %* reboot fastboot
            fastboot %* flash --slot=all system images\system.img
            fastboot %* reboot
        """.trimIndent()

        val tasks = FlashScriptParser.parseScript(batScript)
        // `--slot=all` is now explicit: one task per slot (audit B1), so 9 steps instead of 6.
        assertEquals(9, tasks.size)
        assertEquals("boot_a", tasks[0].partition)
        assertEquals("boot.img", tasks[0].fileName)
        assertEquals("a", tasks[0].slot)
        assertEquals(FlashingPhase.FIRMWARE_BOOTLOADER, tasks[0].phase)
        assertEquals("boot_b", tasks[1].partition)
        assertEquals("b", tasks[1].slot)

        assertEquals("vbmeta", tasks[4].partition)
        assertEquals(TaskType.REBOOT_FASTBOOT, tasks[5].type)
        assertEquals(FlashingPhase.FASTBOOTD_TRANSITION, tasks[5].phase)

        assertEquals("system_a", tasks[6].partition)
        assertEquals("system.img", tasks[6].fileName)
        assertEquals(FlashingPhase.LOGICAL_DYNAMIC, tasks[6].phase)
        assertEquals("system_b", tasks[7].partition)
    }

    @Test
    fun testTermuxFlashShParsing() {
        val shScript = """
            #!/bin/bash
            FASTBOOT_CMD="termux-fastboot"
            core_partitions="boot dtbo init_boot vendor_boot"
            vbmeta_partitions="vbmeta vbmeta_system"
            logical_partitions="product vendor system"

            FlashImageSilent() {
                "${'$'}FASTBOOT_CMD" flash "${'$'}1" "${'$'}2"
            }

            "${'$'}FASTBOOT_CMD" --set-active=a
            "${'$'}FASTBOOT_CMD" erase userdata

            for i in ${'$'}core_partitions; do FlashImageSilent "${'$'}{i}_a" "${'$'}{i}.img"; done
            FlashImageSilent "preloader_a" "preloader_raw.img"
            for i in ${'$'}vbmeta_partitions; do FlashImageSilent "${'$'}{i}_a" "${'$'}{i}.img"; done

            RebootFastbootD

            for i in ${'$'}logical_partitions; do FlashImageSilent "${'$'}{i}_a" "${'$'}{i}.img"; done

            "${'$'}FASTBOOT_CMD" reboot
        """.trimIndent()

        val tasks = FlashScriptParser.parseScript(shScript)
        assertTrue(tasks.isNotEmpty())

        val bootTask = tasks.find { it.partition == "boot_a" }
        assertNotNull(bootTask)
        assertEquals("boot.img", bootTask!!.fileName)
        assertEquals(FlashingPhase.FIRMWARE_BOOTLOADER, bootTask.phase)

        val preloaderTask = tasks.find { it.partition == "preloader" || it.partition == "preloader_a" }
        assertNotNull(preloaderTask)
        assertEquals("preloader_raw.img", preloaderTask!!.fileName)

        val rebootFastbootTask = tasks.find { it.type == TaskType.REBOOT_FASTBOOT }
        assertNotNull(rebootFastbootTask)
        assertEquals(FlashingPhase.FASTBOOTD_TRANSITION, rebootFastbootTask!!.phase)

        val systemTask = tasks.find { it.partition == "system_a" }
        assertNotNull(systemTask)
        assertEquals("system.img", systemTask!!.fileName)
        assertEquals(FlashingPhase.LOGICAL_DYNAMIC, systemTask.phase)
    }

    @Test
    fun testScriptAnalysisAndFileVerification() {
        val batScript = """
            fastboot flash boot boot.img
            fastboot flash vbmeta vbmeta.img
            fastboot reboot fastboot
            fastboot flash system system.img
            fastboot flash vendor vendor.img
            fastboot reboot
        """.trimIndent()

        val tasks = FlashScriptParser.parseScript(batScript)
        val mockFileMap = mapOf(
            "boot.img" to "file://mock/boot.img",
            "system.img" to "file://mock/system.img"
        )

        val analysis = FlashScriptParser.analyzeScript(tasks, mockFileMap)
        assertEquals(4, analysis.totalPartitionsCount)
        assertEquals(2, analysis.presentPartitionsCount) // boot.img and system.img present
        assertEquals(2, analysis.firmwareTasks.size) // boot, vbmeta
        assertNotNull(analysis.rebootTransitionTask)
        assertEquals(2, analysis.logicalTasks.size) // system, vendor
        assertEquals(1, analysis.finalTasks.size) // reboot
    }

    @Test
    fun testNothingPhonePresetScript() {
        val tasks = FlashScriptParser.parseScript(SampleScripts.NOTHING_PHONE_2_FASTBOOT_SCRIPT)
        assertTrue(tasks.isNotEmpty())
        assertEquals(24, tasks.size)

        val rebootFastbootTask = tasks.find { it.type == TaskType.REBOOT_FASTBOOT }
        assertNotNull("Reboot to fastbootd task must exist in Nothing Phone script", rebootFastbootTask)

        val rebootIdx = tasks.indexOf(rebootFastbootTask)
        val systemTask = tasks.find { it.partition == "system_a" }
        assertNotNull(systemTask)
        val systemIdx = tasks.indexOf(systemTask)
        assertTrue("Dynamic system partition must be flashed after fastbootd reboot", systemIdx > rebootIdx)
        assertEquals(FlashingPhase.LOGICAL_DYNAMIC, systemTask!!.phase)
        assertFalse(
            "Logical partitions in fastbootd must target active slot only",
            tasks.any { it.phase == FlashingPhase.LOGICAL_DYNAMIC && it.partition.endsWith("_b") }
        )
    }

    @Test
    fun testApusysPartitionMatching() {
        val script = """
            fastboot flash apusys_a apusys.img
            fastboot flash ccu_a ccu.img
        """.trimIndent()

        val tasks = FlashScriptParser.parseScript(script)
        assertEquals(2, tasks.size)

        // Case 1: apusys_1.img is not the image the step names, and the executor would not find it either (G-08)
        val mockFileMap1 = mapOf("apusys_1.img" to "uri://apusys_1.img")
        FlashScriptParser.analyzeScript(tasks, mockFileMap1)
        assertFalse("a look-alike name must not count as present", tasks[0].isFilePresent)

        // Case 2: apusys.bin in folder
        val mockFileMap2 = mapOf("apusys.bin" to "uri://apusys.bin")
        FlashScriptParser.analyzeScript(tasks, mockFileMap2)
        assertTrue("apusys partition must match apusys.bin", tasks[0].isFilePresent)
    }

    @Test
    fun testSimulatedFastbootDeviceProtocol() = runBlocking {
        val device = FastbootSimulatedDevice()
        assertTrue(device.isConnected)
        assertEquals(FastbootMode.BOOTLOADER, device.currentMode)

        val getvarResp = device.sendCommand("getvar:product")
        assertTrue(getvarResp.isSuccess)
        assertEquals("Universal Android Device", getvarResp.payload)

        val dummyData = "Android Fastboot Dummy Kernel Content".toByteArray()
        val flashResp = device.flashPartition(
            partition = "boot_a",
            stream = ByteArrayInputStream(dummyData),
            totalBytes = dummyData.size.toLong()
        )
        assertTrue(flashResp.isSuccess)

        val rebootFastbootResp = device.reboot("fastboot")
        assertTrue(rebootFastbootResp.isSuccess)
        assertEquals(FastbootMode.FASTBOOTD, device.currentMode)

        val flashSystemResp = device.flashPartition(
            partition = "system_a",
            stream = ByteArrayInputStream(dummyData),
            totalBytes = dummyData.size.toLong()
        )
        assertTrue(flashSystemResp.isSuccess)

        val eraseResp = device.erasePartition("userdata")
        assertTrue(eraseResp.isSuccess)

        device.close()
    }

    @Test
    fun testAdbPacketCreation() {
        val payload = "host::LeafFlasher\u0000".toByteArray()
        val connectMsg = AdbMessage.create(AdbConstants.A_CNXN, AdbConstants.A_VERSION, AdbConstants.MAX_PAYLOAD, payload)
        val packet = connectMsg.toBytes()
        assertNotNull(packet)
        assertEquals(24 + payload.size, packet.size)

        val rebootMsg = AdbMessage.create(AdbConstants.A_OPEN, 1, 0, "reboot:bootloader\u0000".toByteArray())
        val rebootPacket = rebootMsg.toBytes()
        assertNotNull(rebootPacket)
        assertEquals(24 + "reboot:bootloader\u0000".toByteArray().size, rebootPacket.size)
    }

    @Test
    fun testCmfPhone1TetrisFlashShScript() {
        val tasks = FlashScriptParser.parseScript(SampleScripts.CMF_PHONE_1_FLASH_SH)
        println("DEBUG: tasks.size = ${tasks.size}, partitions = ${tasks.map { it.partition }}")
        assertTrue("Expected >= 30 tasks but got ${tasks.size}", tasks.size >= 30)

        // Verify apusys_a is parsed
        val apusysTask = tasks.find { it.partition == "apusys_a" }
        assertNotNull(apusysTask)
        assertEquals("apusys.img", apusysTask?.fileName)

        // Verify preloader is parsed
        val preloaderTask = tasks.find { it.partition == "preloader" || it.partition == "preloader_a" }
        assertNotNull(preloaderTask)
        assertEquals("preloader_raw.img", preloaderTask?.fileName)

        // Verify fastbootd transition exists
        val rebootFastbootTask = tasks.find { it.type == TaskType.REBOOT_FASTBOOT }
        assertNotNull(rebootFastbootTask)

        // Verify system_a is parsed in logical partitions
        val systemTask = tasks.find { it.partition == "system_a" }
        assertNotNull(systemTask)
        assertEquals("system.img", systemTask?.fileName)
    }

    @Test
    fun testRealRomZipPayloadExtractionSpeed() = runBlocking {
        val envZipPath = System.getenv("LEAF_TEST_ROM_ZIP")
        if (envZipPath.isNullOrBlank()) {
            println("LEAF_TEST_ROM_ZIP not set, skipping optional real-archive benchmark test.")
            return@runBlocking
        }
        val zipFile = java.io.File(envZipPath)
        if (!zipFile.exists()) {
            println("Test ROM zip not found at ${zipFile.absolutePath}, skipping.")
            return@runBlocking
        }

        val testOutDir = java.io.File(System.getProperty("java.io.tmpdir"), "leaf_otaripper_test")
        testOutDir.deleteRecursively()
        testOutDir.mkdirs()

        val fis = java.io.FileInputStream(zipFile)
        val channel = fis.channel
        val t0 = System.currentTimeMillis()

        // 1. Direct ZIP Central Directory Lookup
        val entry = RomZipExtractor.findZipEntry(channel, "payload.bin")
        assertNotNull("payload.bin must be found in ROM zip", entry)
        assertEquals(0, entry!!.compressionMethod)
        println("Direct ZIP lookup took ${System.currentTimeMillis() - t0}ms. payload.bin offset = ${entry.dataOffset}, size = ${entry.uncompressedSize}")

        // 2. Extract using Otaripper-optimized PayloadDumper
        val tExtractStart = System.currentTimeMillis()
        val dumped = PayloadDumper.extractPayloadFromChannel(
            channel = channel,
            baseOffset = entry.dataOffset,
            totalSize = entry.uncompressedSize,
            outputDir = testOutDir,
            onProgress = { part, idx, total, pct ->
                println("  [OTARIPPER DUMP] $part ($idx/$total) $pct%")
            }
        )

        val totalTimeSec = (System.currentTimeMillis() - tExtractStart) / 1000.0
        println("Extraction completed in $totalTimeSec seconds! Total partitions: ${dumped.size}")
        assertTrue(dumped.isNotEmpty())

        val bootImg = java.io.File(testOutDir, "boot.img")
        assertTrue(bootImg.exists() && bootImg.length() > 0)

        val vcpImg = java.io.File(testOutDir, "vcp.img")
        assertTrue(vcpImg.exists() && vcpImg.length() > 0)

        // Verify boot.img magic is "ANDROID!"
        val bootMagic = ByteArray(8)
        java.io.FileInputStream(bootImg).use { it.read(bootMagic) }
        assertEquals("ANDROID!", String(bootMagic).trim())

        fis.close()
        testOutDir.deleteRecursively()
    }

    @Test
    fun testStrictUsbInterfaceFiltering() {
        // Bootloader & Fastbootd interface (Class 255, Subclass 66, Protocol 3)
        assertTrue(FastbootUsbManager.isStrictFastbootInterface(0x18D1, 0xD00D, 255, 66, 3))
        assertTrue(FastbootUsbManager.isStrictFastbootInterface(0x0E8D, 0x201C, 255, 66, 3))

        // ADB (Class 255, Subclass 66, Protocol 1) must be rejected
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x18D1, 0x4EE7, 255, 66, 1))
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x0E8D, 0x201C, 255, 66, 1))

        // MediaTek BROM & Preloader PIDs must always be rejected
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x0E8D, 0x0003, 255, 66, 3))
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x0E8D, 0x2000, 255, 66, 3))
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x0E8D, 0x2001, 2, 2, 1))
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x0E8D, 0x2000, 10, 0, 0))

        // Generic Class 255 or MTP/CDC must be rejected
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x2717, 0xFF08, 255, 0, 0))
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x2717, 0xFF08, 6, 1, 1))
    }

    @Test
    fun testFastbootModeFlashGuards() {
        assertTrue(FastbootMode.BOOTLOADER.isBootloaderOrFastbootd)
        assertTrue(FastbootMode.FASTBOOTD.isBootloaderOrFastbootd)
        assertFalse(FastbootMode.ADB.isBootloaderOrFastbootd)
        assertFalse(FastbootMode.RECONNECTING.isBootloaderOrFastbootd)
        assertFalse(FastbootMode.DISCONNECTED.isBootloaderOrFastbootd)

        val unverifiedDevice = DeviceInfo(isVerifiedFastboot = false, isUserspace = false, isAdbMode = false)
        assertEquals(FastbootMode.DISCONNECTED, unverifiedDevice.mode)

        val adbReportedDevice = DeviceInfo(isVerifiedFastboot = true, isUserspace = false, isAdbMode = true)
        assertEquals(FastbootMode.DISCONNECTED, adbReportedDevice.mode)

        val bootloaderDevice = DeviceInfo(isVerifiedFastboot = true, isUserspace = false, isAdbMode = false)
        assertEquals(FastbootMode.BOOTLOADER, bootloaderDevice.mode)

        val fastbootdDevice = DeviceInfo(isVerifiedFastboot = true, isUserspace = true, isAdbMode = false)
        assertEquals(FastbootMode.FASTBOOTD, fastbootdDevice.mode)
    }

    @Test
    fun testFastbootdLogicalPartitionsFlashActiveSlotOnly() {
        val mockFiles = listOf(
            "boot.img", "lk.img", "vbmeta.img",
            "odm_dlkm.img", "odm.img", "vendor_dlkm.img", "product.img", "vendor.img", "system.img"
        ).map { name ->
            PartitionImageSource(name = name, uri = null, size = 1024L * 1024L)
        }

        // Even when targetSlot == "both" for Bootloader partitions, fastbootd dynamic partitions
        // inside super must target ONLY active slot (_a) and never duplicate _b.
        val tasksBoth = RomZipExtractor.generateSequenceFromImages(
            images = mockFiles,
            targetSlot = "both",
            wipeSuper = true
        )

        val bootTargets = tasksBoth.filter { it.partition.startsWith("boot_") }.map { it.partition }
        assertEquals(listOf("boot_a", "boot_b"), bootTargets)

        val lkTargets = tasksBoth.filter { it.partition.startsWith("lk_") }.map { it.partition }
        assertEquals(listOf("lk_a", "lk_b"), lkTargets)

        val logicalTargets = tasksBoth
            .filter { it.phase == FlashingPhase.LOGICAL_DYNAMIC && it.type == TaskType.FLASH && it.partition != "super" }
            .map { it.partition }
        assertEquals(
            listOf("odm_dlkm_a", "odm_a", "vendor_dlkm_a", "product_a", "vendor_a", "system_a"),
            logicalTargets
        )
        assertFalse(logicalTargets.any { it.endsWith("_b") })

        // When targetSlot == "b", fastbootd logical partitions target slot _b only
        val tasksSlotB = RomZipExtractor.generateSequenceFromImages(
            images = mockFiles,
            targetSlot = "b",
            wipeSuper = true
        )
        val logicalTargetsB = tasksSlotB
            .filter { it.phase == FlashingPhase.LOGICAL_DYNAMIC && it.type == TaskType.FLASH && it.partition != "super" }
            .map { it.partition }
        assertTrue(logicalTargetsB.all { it.endsWith("_b") })
        assertFalse(logicalTargetsB.any { it.endsWith("_a") })
    }

    @Test
    fun testNormalizePartitionStem() {
        assertEquals("boot", FlashScriptParser.normalizePartitionStem("boot.img"))
        assertEquals("vendor_boot", FlashScriptParser.normalizePartitionStem("vendor_boot_a.img"))
        assertEquals("vbmeta_system", FlashScriptParser.normalizePartitionStem("vbmeta_system_b.img"))
        assertEquals("super_empty", FlashScriptParser.normalizePartitionStem("super_empty.img"))
        assertEquals("super_empty", FlashScriptParser.normalizePartitionStem("device_super_empty.img"))
        assertEquals("lk", FlashScriptParser.normalizePartitionStem("stock_lk.bin"))
        assertEquals("lk", FlashScriptParser.normalizePartitionStem("patched_lk.img"))
        assertEquals("preloader", FlashScriptParser.normalizePartitionStem("preloader_raw.img"))
    }

    @Test
    fun testCountUniquePartitionsAcrossSlotOptions() {
        val thirtyFiveNames = listOf(
            "boot.img", "dtbo.img", "init_boot.img", "vendor_boot.img", "apusys.img", "ccu.img",
            "connsys_bt.img", "connsys_gnss.img", "connsys_wifi.img", "dpm.img", "gpueb.img",
            "gz.img", "lk.img", "logo.img", "mcf_ota.img", "mcupm.img", "modem.img", "pi_img.img",
            "scp.img", "spmfw.img", "sspm.img", "tee.img", "vcp.img", "preloader_raw.img",
            "vbmeta.img", "vbmeta_system.img", "vbmeta_vendor.img",
            "odm_dlkm.img", "odm.img", "vendor_dlkm.img", "product.img", "vendor.img",
            "system_dlkm.img", "system_ext.img", "system.img"
        )
        assertEquals(35, thirtyFiveNames.size)

        val imagesWithoutSuperEmpty = thirtyFiveNames.map {
            PartitionImageSource(name = it, uri = null, size = 4096L)
        }
        for (slot in listOf("a", "b", "both")) {
            val tasks = RomZipExtractor.generateSequenceFromImages(
                images = imagesWithoutSuperEmpty,
                targetSlot = slot,
                wipeSuper = false
            )
            assertEquals("Expected 35 unique partitions for slot=$slot", 35, FlashScriptParser.countUniquePartitions(tasks))
            assertFalse("wipe-super must not be emitted without super_empty.img", tasks.any { FlashScriptParser.isWipeSuperTask(it) })
        }

        // Including super_empty.img (wipe-super) must still report 35 real partitions
        val imagesWithSuperEmpty = imagesWithoutSuperEmpty + PartitionImageSource("super_empty.img", null, 5392L)
        val tasksBothWithSuperEmpty = RomZipExtractor.generateSequenceFromImages(
            images = imagesWithSuperEmpty,
            targetSlot = "both",
            wipeSuper = true
        )
        assertTrue(tasksBothWithSuperEmpty.any { FlashScriptParser.isWipeSuperTask(it) })
        assertEquals(35, FlashScriptParser.countUniquePartitions(tasksBothWithSuperEmpty))
    }

    @Test
    fun testPatchVbmetaHeaderBytes() {
        val avbHeader = ByteArray(256)
        avbHeader[0] = 'A'.code.toByte()
        avbHeader[1] = 'V'.code.toByte()
        avbHeader[2] = 'B'.code.toByte()
        avbHeader[3] = '0'.code.toByte()
        avbHeader[123] = 0x00

        val verityOnly = FlashScriptParser.patchVbmetaHeaderBytes(avbHeader, disableVerity = true, disableVerification = false)
        assertEquals(0x01.toByte(), verityOnly[123])
        assertEquals(0x00.toByte(), avbHeader[123]) // Original unchanged

        val bothFlags = FlashScriptParser.patchVbmetaHeaderBytes(avbHeader, disableVerity = true, disableVerification = true)
        assertEquals(0x03.toByte(), bothFlags[123])

        // Non-AVB payload (e.g. boot.img ANDROID!) must never be altered
        val bootHeader = ByteArray(256)
        "ANDROID!".toByteArray().copyInto(bootHeader)
        bootHeader[123] = 0x2A
        val untouched = FlashScriptParser.patchVbmetaHeaderBytes(bootHeader, disableVerity = true, disableVerification = true)
        assertEquals(0x2A.toByte(), untouched[123])
    }

    @Test
    fun testPostFlashRebootSystemSequence() {
        val mockFiles = listOf("boot.img", "system.img").map { name ->
            PartitionImageSource(name = name, uri = null, size = 1024L * 1024L)
        }
        val tasksRebootSystem = RomZipExtractor.generateSequenceFromImages(
            images = mockFiles,
            targetSlot = "a",
            rebootAfterFlash = true,
            rebootTarget = "system"
        )
        val lastTask = tasksRebootSystem.last()
        assertEquals(TaskType.REBOOT, lastTask.type)
        assertEquals("fastboot reboot", lastTask.rawCommandLine)
        assertEquals(FlashingPhase.FINALIZATION, lastTask.phase)

        val tasksRebootBootloader = RomZipExtractor.generateSequenceFromImages(
            images = mockFiles,
            targetSlot = "a",
            rebootAfterFlash = true,
            rebootTarget = "bootloader"
        )
        val lastBlTask = tasksRebootBootloader.last()
        assertEquals(TaskType.REBOOT_BOOTLOADER, lastBlTask.type)
        assertEquals("fastboot reboot bootloader", lastBlTask.rawCommandLine)
    }

    @Test
    fun testAdaptiveBulkChunkSchedule() {
        assertEquals(4096, FastbootUsbDevice.nextFallbackChunkSize(16384, 512))
        assertEquals(512, FastbootUsbDevice.nextFallbackChunkSize(4096, 512))
        assertEquals(1024, FastbootUsbDevice.nextFallbackChunkSize(4096, 1024))
        assertNull(FastbootUsbDevice.nextFallbackChunkSize(512, 512))
        assertNull(FastbootUsbDevice.nextFallbackChunkSize(1024, 1024))
    }

    @Test
    fun testBuildExtractedPartitionInventory() {
        val baseImages = listOf(
            PartitionImageSource("boot.img", null, 64L * 1024 * 1024),
            PartitionImageSource("boot_b.img", null, 64L * 1024 * 1024), // duplicate stem "boot"
            PartitionImageSource("lk.img", null, 4L * 1024 * 1024),
            PartitionImageSource("vbmeta.img", null, 8192L),
            PartitionImageSource("odm_dlkm.img", null, 12L * 1024 * 1024),
            PartitionImageSource("system.img", null, 1200L * 1024 * 1024),
            PartitionImageSource("super_empty.img", null, 5392L)
        )

        // Check slot = "both": Bootloader targets A + B, Fastbootd targets active slot A only, Super Wipe flagged
        val tasksBoth = RomZipExtractor.generateSequenceFromImages(
            images = baseImages,
            targetSlot = "both",
            wipeSuper = true
        )
        val invBoth = RomZipExtractor.buildExtractedPartitionInventory(
            images = baseImages,
            plannedTasks = tasksBoth
        )

        // boot.img + boot_b.img deduplicate to single stem "boot" => 6 unique stems
        assertEquals(6, invBoth.size)
        val bootItem = invBoth.first { it.stem == "boot" }
        assertEquals("Core", bootItem.category)
        assertEquals("Bootloader (Fastboot)", bootItem.flashMode)
        assertFalse(bootItem.isFastbootd)
        assertEquals("Bootloader (Fastboot)", bootItem.phaseLabel)
        assertEquals(listOf("boot_a", "boot_b"), bootItem.targetPartitions)
        assertTrue(bootItem.isIncludedInFlashPlan)
        assertEquals(64L * 1024 * 1024, bootItem.fileSize)

        val lkItem = invBoth.first { it.stem == "lk" }
        assertEquals("Firmware", lkItem.category)
        assertEquals("Bootloader (Fastboot)", lkItem.flashMode)
        assertFalse(lkItem.isFastbootd)

        val vbmetaItem = invBoth.first { it.stem == "vbmeta" }
        assertEquals("VBMeta", vbmetaItem.category)
        assertEquals("Bootloader (Fastboot)", vbmetaItem.flashMode)
        assertFalse(vbmetaItem.isFastbootd)

        val systemItem = invBoth.first { it.stem == "system" }
        assertEquals("Logical", systemItem.category)
        assertEquals("FastbootD", systemItem.flashMode)
        assertTrue(systemItem.isFastbootd)
        assertEquals("FastbootD", systemItem.phaseLabel)
        assertEquals(listOf("system_a"), systemItem.targetPartitions)
        assertTrue(systemItem.isIncludedInFlashPlan)

        val superEmptyItem = invBoth.first { it.stem == "super_empty" }
        assertEquals("Super Wipe", superEmptyItem.category)
        assertEquals("FastbootD", superEmptyItem.flashMode)
        assertTrue(superEmptyItem.isFastbootd)
        assertEquals("Super Wipe", superEmptyItem.phaseLabel)
        assertEquals(listOf("super (wipe)"), superEmptyItem.targetPartitions)
        assertTrue(superEmptyItem.isIncludedInFlashPlan)

        // Check slot = "b": Bootloader and Fastbootd both target slot _b only
        val tasksB = RomZipExtractor.generateSequenceFromImages(
            images = baseImages,
            targetSlot = "b",
            wipeSuper = false
        )
        val invB = RomZipExtractor.buildExtractedPartitionInventory(
            images = baseImages,
            plannedTasks = tasksB
        )
        assertEquals(listOf("boot_b"), invB.first { it.stem == "boot" }.targetPartitions)
        assertEquals(listOf("system_b"), invB.first { it.stem == "system" }.targetPartitions)

        // Check custom override replacement (lk replaced by custom patched_lk.img + extra init_boot)
        // plus an excluded extra image not present in plannedTasks
        val overriddenImages = baseImages.filterNot { it.stem == "lk" } + listOf(
            PartitionImageSource("patched_lk_v2.img", null, 4194304L, stemOverride = "lk"),
            PartitionImageSource("custom_init_boot.img", null, 8L * 1024 * 1024, stemOverride = "init_boot"),
            PartitionImageSource("unplanned_misc.img", null, 1024L)
        )
        val plannedWithoutMisc = RomZipExtractor.generateSequenceFromImages(
            images = overriddenImages.filterNot { it.stem == "unplanned_misc" },
            targetSlot = "a",
            wipeSuper = true
        )
        val invOverride = RomZipExtractor.buildExtractedPartitionInventory(
            images = overriddenImages,
            plannedTasks = plannedWithoutMisc,
            customOverrideStems = setOf("lk", "init_boot")
        )

        val lkOverridden = invOverride.first { it.stem == "lk" }
        assertEquals("patched_lk_v2.img", lkOverridden.fileName)
        assertEquals(4194304L, lkOverridden.fileSize)
        assertTrue(lkOverridden.isCustomOverride)
        assertTrue(lkOverridden.isIncludedInFlashPlan)

        val initBootCustom = invOverride.first { it.stem == "init_boot" }
        assertEquals("custom_init_boot.img", initBootCustom.fileName)
        assertTrue(initBootCustom.isCustomOverride)
        assertEquals(listOf("init_boot_a"), initBootCustom.targetPartitions)

        // Unplanned images sort after planned items and mark isIncludedInFlashPlan = false
        val unplanned = invOverride.last()
        assertEquals("unplanned_misc", unplanned.stem)
        assertEquals("Extra", unplanned.category)
        assertFalse(unplanned.isIncludedInFlashPlan)
        assertTrue(unplanned.targetPartitions.isEmpty())
        assertTrue(invOverride.indexOf(invOverride.first { o -> o.stem == "boot" }) < invOverride.indexOf(invOverride.first { o -> o.stem == "system" }))
    }

    @Test
    fun testStrictAdbInterfaceFiltering() {
        assertTrue(FastbootUsbManager.isStrictAdbInterface(0x18D1, 0x4EE7, 255, 66, 1))
        assertTrue(FastbootUsbManager.isStrictAdbInterface(0x0E8D, 0x201C, 255, 66, 1))

        // Fastboot (protocol 3) must NOT match ADB matcher
        assertFalse(FastbootUsbManager.isStrictAdbInterface(0x18D1, 0xD00D, 255, 66, 3))
        // MediaTek BROM/Preloader PIDs must be rejected
        assertFalse(FastbootUsbManager.isStrictAdbInterface(0x0E8D, 0x0003, 255, 66, 1))
        assertFalse(FastbootUsbManager.isStrictAdbInterface(0x0E8D, 0x2000, 255, 66, 1))
        // MTP / CDC / generic class must be rejected
        assertFalse(FastbootUsbManager.isStrictAdbInterface(0x2717, 0xFF08, 6, 1, 1))
        assertFalse(FastbootUsbManager.isStrictAdbInterface(0x2717, 0xFF08, 255, 0, 1))
    }

    @Test
    fun testAdbModeAndDeviceInfoMapping() {
        assertTrue(FastbootMode.ADB.isAdbConnected)
        assertTrue(FastbootMode.ADB_RECOVERY.isAdbConnected)
        assertTrue(FastbootMode.ADB_SIDELOAD.isAdbConnected)
        assertFalse(FastbootMode.ADB.isBootloaderOrFastbootd)
        assertFalse(FastbootMode.ADB_RECOVERY.isBootloaderOrFastbootd)
        assertFalse(FastbootMode.ADB_SIDELOAD.isBootloaderOrFastbootd)
        assertFalse(FastbootMode.BOOTLOADER.isAdbConnected)
        assertFalse(FastbootMode.FASTBOOTD.isAdbConnected)
        assertFalse(FastbootMode.DISCONNECTED.isAdbConnected)

        val sideloadInfo = DeviceInfo(
            productName = "Pong",
            isVerifiedFastboot = false,
            isAdbMode = true,
            adbSubMode = FastbootMode.ADB_SIDELOAD,
            isAdbAuthorized = true
        )
        assertEquals(FastbootMode.ADB_SIDELOAD, sideloadInfo.mode)

        val recoveryInfo = DeviceInfo(
            productName = "Tetris",
            isVerifiedFastboot = false,
            isAdbMode = true,
            adbSubMode = FastbootMode.ADB_RECOVERY,
            isAdbAuthorized = true
        )
        assertEquals(FastbootMode.ADB_RECOVERY, recoveryInfo.mode)

        val adbOsInfo = DeviceInfo(
            productName = "OnePlus",
            isVerifiedFastboot = false,
            isAdbMode = true,
            adbSubMode = FastbootMode.ADB,
            isAdbAuthorized = true
        )
        assertEquals(FastbootMode.ADB, adbOsInfo.mode)

        // Guard: isAdbMode + isVerifiedFastboot simultaneously true must collapse safely
        val anomalous = DeviceInfo(
            isVerifiedFastboot = true,
            isAdbMode = true,
            adbSubMode = FastbootMode.ADB
        )
        assertEquals(FastbootMode.DISCONNECTED, anomalous.mode)
    }

    @Test
    fun testAdbBannerParsingAndHeaderFraming() {
        val sideload = AdbMessage.parseBanner("sideload::\u0000")
        assertEquals(FastbootMode.ADB_SIDELOAD, sideload.mode)
        assertEquals("Recovery Sideload", sideload.productName)

        val recovery = AdbMessage.parseBanner("recovery::ro.product.model=Nothing Phone (2);ro.product.device=Pong;\u0000")
        assertEquals(FastbootMode.ADB_RECOVERY, recovery.mode)
        assertEquals("Nothing Phone (2)", recovery.productName)

        val osAdb = AdbMessage.parseBanner("device::ro.product.device=tetris;ro.product.name=tetris;\u0000")
        assertEquals(FastbootMode.ADB, osAdb.mode)
        assertEquals("tetris", osAdb.productName)

        val msg = AdbMessage.create(AdbConstants.A_OPEN, 7, 0, "sideload-host:1048576:65536\u0000".toByteArray())
        val hdr = msg.headerBytes()
        assertEquals(24, hdr.size)
        val parsed = AdbMessage.parseHeader(hdr)
        assertNotNull(parsed)
        assertEquals(AdbConstants.A_OPEN, parsed!!.command)
        assertEquals(7, parsed.arg0)
        assertEquals(msg.dataLength, parsed.dataLength)
        assertEquals(msg.dataCheck, parsed.dataCheck)
        assertArrayEquals(hdr + msg.payload, msg.toBytes())
    }

    @Test
    fun testAdbRsaKeyManagerAndTokenSigning() {
        val tempKeyDir = java.io.File(System.getProperty("java.io.tmpdir"), "leaf_adb_key_test")
        tempKeyDir.deleteRecursively()
        try {
            val kp1 = AdbRsaKeyManager.loadOrCreateKeyPair(tempKeyDir)
            val kp2 = AdbRsaKeyManager.loadOrCreateKeyPair(tempKeyDir)
            assertArrayEquals(kp1.public.encoded, kp2.public.encoded)
            assertArrayEquals(kp1.private.encoded, kp2.private.encoded)

            val rsaPub = kp1.public as java.security.interfaces.RSAPublicKey
            val struct = AdbRsaKeyManager.encodeAndroidPublicKeyStruct(rsaPub)
            assertEquals(524, struct.size)

            val buf = java.nio.ByteBuffer.wrap(struct).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            assertEquals(64, buf.getInt(0))
            assertEquals(rsaPub.publicExponent.toInt(), buf.getInt(520))

            val payloadStr = String(AdbRsaKeyManager.encodeAndroidPublicKeyPayload(rsaPub), Charsets.UTF_8)
            assertTrue(payloadStr.endsWith(" mitoolplus@android\u0000"))
            val b64Part = payloadStr.substringBefore(' ')
            assertEquals(700, b64Part.length)

            val token20B = ByteArray(20) { (it * 13 + 5).toByte() }
            val sigBytes = AdbRsaKeyManager.signAuthToken(kp1.private, token20B)
            assertEquals(256, sigBytes.size)

            val expectedDigestInfo = AdbRsaKeyManager.SHA1_DIGEST_INFO_PREFIX + token20B
            val verifier = java.security.Signature.getInstance("NONEwithRSA")
            verifier.initVerify(kp1.public)
            verifier.update(expectedDigestInfo)
            assertTrue("ADB RSA token signature must verify against DigestInfo+token", verifier.verify(sigBytes))

            val cipher = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, kp1.public)
            assertArrayEquals(expectedDigestInfo, cipher.doFinal(sigBytes))
        } finally {
            tempKeyDir.deleteRecursively()
        }
    }

    @Test
    fun testApplyVbmetaVerityOption() {
        val baseImages = listOf(
            PartitionImageSource("boot.img", null, 64L * 1024 * 1024),
            PartitionImageSource("vbmeta.img", null, 8192L),
            PartitionImageSource("vbmeta_system.img", null, 4096L),
            PartitionImageSource("vbmeta_vendor.img", null, 4096L),
            PartitionImageSource("system.img", null, 512L * 1024 * 1024)
        )
        val generated = RomZipExtractor.generateSequenceFromImages(
            images = baseImages,
            targetSlot = "a"
        )

        val defaultTasks = FlashScriptParser.applyVbmetaVerityOption(generated, disableVerityAndVerification = false)
        assertTrue(defaultTasks.filter { it.partition.startsWith("vbmeta") }.all { !it.disableVerity && !it.disableVerification })

        val portRomTasks = FlashScriptParser.applyVbmetaVerityOption(generated, disableVerityAndVerification = true)
        val vbmetaTasks = portRomTasks.filter { it.type == TaskType.FLASH && it.partition.startsWith("vbmeta") }
        assertEquals(3, vbmetaTasks.size)
        assertTrue(vbmetaTasks.all { it.disableVerity && it.disableVerification })

        val nonVbmetaTasks = portRomTasks.filter { it.type == TaskType.FLASH && !it.partition.startsWith("vbmeta") }
        assertTrue(nonVbmetaTasks.isNotEmpty())
        assertTrue(nonVbmetaTasks.all { !it.disableVerity && !it.disableVerification })
    }

    @Test
    fun testSyntheticPayloadParallelExtractionSnapshots() = runBlocking {
        fun encodeVarint(out: java.io.ByteArrayOutputStream, value: Long) {
            var v = value
            while (true) {
                if ((v and 0x7FL.inv()) == 0L) {
                    out.write(v.toInt())
                    return
                }
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
        }

        fun writeFieldBytes(out: java.io.ByteArrayOutputStream, fieldNum: Int, bytes: ByteArray) {
            encodeVarint(out, ((fieldNum shl 3) or 2).toLong())
            encodeVarint(out, bytes.size.toLong())
            out.write(bytes)
        }

        fun writeFieldVarint(out: java.io.ByteArrayOutputStream, fieldNum: Int, value: Long) {
            encodeVarint(out, ((fieldNum shl 3) or 0).toLong())
            encodeVarint(out, value)
        }

        val blockSize = 4096L
        val specs = listOf(
            "boot" to ByteArray(4096) { 0x42 },
            "dtbo" to ByteArray(4096) { 0x2A },
            "vbmeta" to ByteArray(4096) { 0x56 }
        )

        val dataStream = java.io.ByteArrayOutputStream()
        val manifestOut = java.io.ByteArrayOutputStream()
        writeFieldVarint(manifestOut, 3, blockSize)

        var currentDataOffset = 0L
        for ((name, rawBytes) in specs) {
            dataStream.write(rawBytes)

            val extOut = java.io.ByteArrayOutputStream().also {
                writeFieldVarint(it, 1, 0L)
                writeFieldVarint(it, 2, 1L)
            }.toByteArray()

            val opOut = java.io.ByteArrayOutputStream().also {
                writeFieldVarint(it, 1, 0L) // REPLACE
                writeFieldVarint(it, 2, currentDataOffset)
                writeFieldVarint(it, 3, rawBytes.size.toLong())
                writeFieldBytes(it, 6, extOut)
            }.toByteArray()

            val infoOut = java.io.ByteArrayOutputStream().also {
                writeFieldVarint(it, 1, rawBytes.size.toLong())
                // AOSP full OTAs always carry the partition hash; the extractor now requires it.
                writeFieldBytes(it, 2, java.security.MessageDigest.getInstance("SHA-256").digest(rawBytes))
            }.toByteArray()

            val partOut = java.io.ByteArrayOutputStream().also {
                writeFieldBytes(it, 1, name.toByteArray(Charsets.UTF_8))
                writeFieldBytes(it, 7, infoOut)
                writeFieldBytes(it, 8, opOut)
            }.toByteArray()

            writeFieldBytes(manifestOut, 13, partOut)
            currentDataOffset += rawBytes.size
        }

        val manifestBytes = manifestOut.toByteArray()
        val dataBytes = dataStream.toByteArray()

        val tempDir = java.io.File(System.getProperty("java.io.tmpdir"), "leaf_synthetic_payload_test")
        tempDir.deleteRecursively()
        tempDir.mkdirs()

        try {
            val payloadFile = java.io.File(tempDir, "payload.bin")
            val outDir = java.io.File(tempDir, "out")
            val hdr = java.nio.ByteBuffer.allocate(24).apply {
                putInt(0x43724155) // CrAU
                putLong(2L)
                putLong(manifestBytes.size.toLong())
                putInt(0)
            }.array()

            java.io.FileOutputStream(payloadFile).use { fos ->
                fos.write(hdr)
                fos.write(manifestBytes)
                fos.write(dataBytes)
            }

            val snapshots = java.util.Collections.synchronizedList(mutableListOf<PayloadDumper.PayloadProgressSnapshot>())
            val files = PayloadDumper.extractPayload(
                payloadFile = payloadFile,
                outputDir = outDir,
                onSnapshot = { snap -> snapshots.add(snap) }
            )

            assertEquals(3, files.size)
            assertTrue("Expected snapshots to be emitted", snapshots.isNotEmpty())
            val lastSnap = snapshots.last()
            assertEquals(3, lastSnap.completedFiles)
            assertEquals(3, lastSnap.totalFiles)
            assertEquals(100, lastSnap.overallPercent)
            assertEquals(12288L, lastSnap.bytesExtracted)
            assertTrue(lastSnap.activeWorkers.isEmpty())

            // Verify monotonic percentage and completedFiles invariant across all emitted snapshots
            var maxSeen = 0
            var maxDoneSeen = 0
            for (snap in snapshots) {
                assertTrue("Progress went backwards: ${snap.overallPercent} < $maxSeen", snap.overallPercent >= maxSeen)
                assertTrue("Completed files went backwards: ${snap.completedFiles} < $maxDoneSeen", snap.completedFiles >= maxDoneSeen)
                maxSeen = snap.overallPercent
                maxDoneSeen = snap.completedFiles
                snap.activeWorkers.forEach { w ->
                    assertTrue(w.percent in 0..99)
                    assertTrue(w.partitionName.isNotBlank())
                }
            }

            // Verify extracted partition files match input bytes identically
            for ((name, expectedBytes) in specs) {
                val img = java.io.File(outDir, "$name.img")
                assertTrue("${img.name} missing", img.exists())
                assertArrayEquals(expectedBytes, img.readBytes())
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testFastbootCapabilitiesDetectDynamicAndLegacyLayouts() = runBlocking {
        val dynamicDevice = FastbootSimulatedDevice(hasDynamicPartitions = true)
        assertEquals(
            true,
            FastbootCapabilities.supportsDynamicPartitions(dynamicDevice)
        )
        dynamicDevice.close()

        val legacyDevice = FastbootSimulatedDevice(hasDynamicPartitions = false)
        assertEquals(
            false,
            FastbootCapabilities.supportsDynamicPartitions(legacyDevice)
        )
        // A legacy device must never be treated as fastbootd-capable, even after a probe.
        assertEquals(FastbootMode.BOOTLOADER, legacyDevice.currentMode)
        legacyDevice.close()
    }

    @Test
    fun testLegacyLayoutReclassifiesFastbootdTasksForBootloader() {
        val script = """
            fastboot flash boot_a boot.img
            fastboot reboot fastboot
            fastboot flash system_a system.img
            fastboot flash vendor_a vendor.img
            fastboot --set-active=a
            fastboot reboot
        """.trimIndent()

        val tasks = FlashScriptParser.parseScript(script)
        assertTrue(FlashExecutor.requiresFastbootd(tasks))
        assertTrue(tasks.any { it.phase == FlashingPhase.LOGICAL_DYNAMIC })

        FlashExecutor.applyLegacyBootloaderLayout(tasks)

        assertFalse(
            "Legacy devices must flash system/vendor from the bootloader",
            tasks.any { it.phase == FlashingPhase.LOGICAL_DYNAMIC }
        )
        assertTrue(
            tasks.filter { it.type == TaskType.FLASH }.all { it.phase == FlashingPhase.FIRMWARE_BOOTLOADER }
        )
        // The reboot fastboot task is still present in the plan but is skipped at runtime.
        assertTrue(tasks.any { it.type == TaskType.REBOOT_FASTBOOT })
    }

    @Test
    fun testStorageVolumeHelperPathsAndLabels() {
        assertEquals(
            "/storage/3A1F-9B0C",
            com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.extractStorageRootFromAppFilesDir(
                "/storage/3A1F-9B0C/Android/data/com.sid_imp.leaf/files"
            )
        )
        assertEquals(
            "/storage/emulated/0",
            com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.extractStorageRootFromAppFilesDir(
                "/storage/emulated/0/Android/data/com.sid_imp.leaf/files"
            )
        )
        assertNull(
            com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.extractStorageRootFromAppFilesDir(null)
        )
        assertNull(
            com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.extractStorageRootFromAppFilesDir("/storage/3A1F-9B0C")
        )

        val used = mutableSetOf<String>()
        val firstSd = com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.formatRemovableVolumeLabel(
            rawDescription = "SanDisk SD card",
            existingLabels = used
        )
        assertEquals("SD Card", firstSd)
        used.add(firstSd)

        val secondSd = com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.formatRemovableVolumeLabel(
            rawDescription = "Samsung microSD",
            existingLabels = used
        )
        assertEquals("SD Card 2", secondSd)
        used.add(secondSd)

        val usbDrive = com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.formatRemovableVolumeLabel(
            rawDescription = "USB OTG Drive",
            existingLabels = used
        )
        assertEquals("USB Drive", usbDrive)

        assertTrue(
            com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.isPathInsideRoot(
                "/storage/3A1F-9B0C/ROMs/build",
                "/storage/3A1F-9B0C"
            )
        )
        assertFalse(
            com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.isPathInsideRoot(
                "/storage/3A1F-9B0C_other",
                "/storage/3A1F-9B0C"
            )
        )

        val removable = listOf("/storage/3A1F-9B0C" to "SD Card")
        assertEquals(
            "SD Card",
            com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.formatStorageBreadcrumb(
                currentPath = "/storage/3A1F-9B0C",
                phoneRootPath = "/storage/emulated/0",
                removableRoots = removable
            )
        )
        assertEquals(
            "SD Card/ROMs/Infinity",
            com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.formatStorageBreadcrumb(
                currentPath = "/storage/3A1F-9B0C/ROMs/Infinity",
                phoneRootPath = "/storage/emulated/0",
                removableRoots = removable
            )
        )
        assertEquals(
            "Phone Storage/Download",
            com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper.formatStorageBreadcrumb(
                currentPath = "/storage/emulated/0/Download",
                phoneRootPath = "/storage/emulated/0",
                removableRoots = removable
            )
        )
    }

    @Test
    fun batchWrapperAndBraceVariableSubstitutionParseCleanly() {
        val script = """
            @echo off
            set "FB=fastboot"
            for %%P in (boot,vendor_boot,dtbo) do (
                "%FB%" flash %%P images/%%P.img
            )
            set "PART=system"
            fastboot flash ${'$'}{PART}_a images/system.img
        """.trimIndent()
        val tasks = FlashScriptParser.parseScript(script)
        assertEquals(listOf("boot", "vendor_boot", "dtbo", "system_a"), tasks.map { it.partition })
    }
}
