package com.maheshtechnicals.mitoolplus.universal.fastboot

import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class UniversalProtocolTest {

    @Test
    fun fastbootUsbDevice_nextFallbackChunkSize_stepsDownCleanly() {
        assertEquals(4096, FastbootUsbDevice.nextFallbackChunkSize(16384, 512))
        assertEquals(512, FastbootUsbDevice.nextFallbackChunkSize(4096, 512))
        assertNull(FastbootUsbDevice.nextFallbackChunkSize(512, 512))
    }

    @Test
    fun usbInterfaceFilter_excludesMediaTekBromAndPreloader() {
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x0E8D, 0x0003, 255, 66, 3))
        assertFalse(FastbootUsbManager.isStrictFastbootInterface(0x0E8D, 0x2000, 255, 66, 3))
        assertFalse(FastbootUsbManager.isStrictAdbInterface(0x0E8D, 0x0003, 255, 66, 1))
        assertTrue(FastbootUsbManager.isStrictFastbootInterface(0x2717, 0xFF08, 255, 66, 3))
        assertTrue(FastbootUsbManager.isStrictAdbInterface(0x18D1, 0xD001, 255, 66, 1))
    }

    @Test
    fun sparseChunkHelper_buildsRawSliceHeadersAndResparesesPlan() {
        val rawHdr = SparseChunkHelper.createRawSliceHeader(
            startBlock = 10L,
            chunkBlocks = 4L,
            sliceDataBytes = 4L * 4096L
        )
        assertTrue(SparseChunkHelper.isSparse(rawHdr))
        val bb = ByteBuffer.wrap(rawHdr).order(ByteOrder.LITTLE_ENDIAN)
        bb.int // magic
        bb.short // major
        bb.short // minor
        assertEquals(28, bb.short.toInt())
        assertEquals(12, bb.short.toInt())
        assertEquals(4096, bb.int)
        assertEquals(14, bb.int) // total_blks = startBlock + chunkBlocks
        assertEquals(2, bb.int)  // DONT_CARE + RAW

        // Build a valid 2-chunk sparse file (RAW 4 blocks + RAW 4 blocks) and resparse at 20KB slice limit
        val block = ByteArray(4096) { 0x5A }
        val chunk1 = SparseChunkHelper.createChunkHeader(SparseChunkHelper.CHUNK_TYPE_RAW, 4L, 12L + 4L * 4096L)
        val fileHdr = SparseChunkHelper.createSliceSparseHeader(totalBlks = 8L, totalChunks = 2, blkSz = 4096L, startBlock = 0L)
        val sparseBytes = ByteBuffer.allocate(fileHdr.size + 2 * (chunk1.size + 4 * 4096)).apply {
            put(fileHdr)
            put(chunk1); repeat(4) { put(block) }
            put(chunk1); repeat(4) { put(block) }
        }.array()

        val plan = SparseChunkHelper.buildSparseResparsePlan(
            openStream = { ByteArrayInputStream(sparseBytes) },
            maxSliceBytes = 20_000L
        )!!
        assertEquals(2, plan.size)
        assertEquals(0L, plan[0].startBlock)
        assertEquals(4L, plan[1].startBlock)
    }

    @Test
    fun simulatedDevice_supportsCapabilitiesAndFastbootdTransitions() = runBlocking {
        val dyn = FastbootSimulatedDevice(hasDynamicPartitions = true)
        assertEquals(FastbootMode.BOOTLOADER, dyn.currentMode)
        assertEquals(true, FastbootCapabilities.supportsDynamicPartitions(dyn))

        dyn.reboot("fastboot")
        assertEquals(FastbootMode.FASTBOOTD, dyn.currentMode)
        val info = dyn.fetchDeviceInfo()
        assertTrue(info.isUserspace)
        assertEquals(FastbootMode.FASTBOOTD, info.mode)

        val legacy = FastbootSimulatedDevice(hasDynamicPartitions = false)
        assertEquals(false, FastbootCapabilities.supportsDynamicPartitions(legacy))
    }

    @Test
    fun usbHub_mapsFastbootModeToMiConnectionModeCleanly() {
        assertEquals(ConnectionMode.FASTBOOT, UsbHub.mapModeToConnectionMode(FastbootMode.BOOTLOADER, isXiaomiVendor = true))
        assertEquals(ConnectionMode.FASTBOOT, UsbHub.mapModeToConnectionMode(FastbootMode.FASTBOOTD, isXiaomiVendor = false))
        assertEquals(ConnectionMode.MI_ASSISTANT, UsbHub.mapModeToConnectionMode(FastbootMode.ADB_SIDELOAD, isXiaomiVendor = true))
        assertEquals(ConnectionMode.DISCONNECTED, UsbHub.mapModeToConnectionMode(FastbootMode.ADB_SIDELOAD, isXiaomiVendor = false))
        assertEquals(ConnectionMode.DISCONNECTED, UsbHub.mapModeToConnectionMode(FastbootMode.DISCONNECTED, isXiaomiVendor = true))
    }
}
