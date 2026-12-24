package com.maheshtechnicals.mitoolplus.universal.fastboot

import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.universal.util.LogRedactor
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** Audit F (transport): late fastboot replies, data phases, stream skipping, ADB helpers and redaction. */
class TransportFixesTest {

    /** A bootloader whose replies arrive after a delay on a virtual clock. */
    private class SlowDevice : BulkLink {
        override val outMaxPacket = 512
        override val inMaxPacket = 512
        var clock = 0L
        /** Data bytes the device still waits for (it is in a download data phase). */
        var expecting = 0L
        var zeroBytes = 0L
        var failData = false
        val commands = mutableListOf<String>()
        val replies = ArrayDeque<Pair<Long, String>>()
        /** command -> (delay in ms, reply) */
        val answers = mutableMapOf<String, Pair<Long, String>>()

        override fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            if (buffer[0] == 0.toByte()) {
                if (failData) return -1
                zeroBytes += length
                if (expecting > 0) {
                    expecting -= length
                    if (expecting <= 0) replies.add(clock to "OKAY")
                }
                return length
            }
            val command = String(buffer, 0, length, Charsets.US_ASCII)
            commands.add(command)
            answers[command]?.let { (delay, reply) ->
                replies.add(clock + delay to reply)
                if (reply.startsWith("DATA")) expecting = reply.substring(4).toLong(16)
            }
            return length
        }

        override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            val next = replies.firstOrNull()
            if (next != null && next.first <= clock + timeoutMs) {
                clock = maxOf(clock, next.first)
                replies.removeFirst()
                val bytes = next.second.toByteArray()
                System.arraycopy(bytes, 0, buffer, 0, bytes.size)
                return bytes.size
            }
            clock += timeoutMs
            return -1
        }
    }

    private fun wire(d: SlowDevice) = FastbootWire(d, pause = { d.clock += it }, clock = { d.clock })

    private fun slowDevice() = SlowDevice().apply { answers["getvar:version"] = 0L to "OKAY0.4" }

    @Test fun aReplyThatArrivesAfterTheTimeoutIsNotTakenForTheNextCommand() {
        val d = slowDevice()
        d.answers["getvar:product"] = 4_000L to "OKAYpong"
        val w = wire(d)
        assertEquals(ResponseType.TIMEOUT, w.sendCommandLocked("getvar:product", 3000).type)
        assertEquals("0.4", w.sendCommandLocked("getvar:version", 3000).payload)
        assertFalse(w.isOutOfSync)
    }

    @Test fun cancellingABusyCommandConsumesItsReplyBeforeTheNextOne() {
        val d = slowDevice()
        d.answers["erase:userdata"] = 30_000L to "OKAYerased"
        val w = wire(d)
        assertThrows(CancellationException::class.java) {
            w.sendCommandLocked("erase:userdata", 900_000, { d.clock >= 1_000 })
        }
        assertEquals("0.4", w.sendCommandLocked("getvar:version", 3000).payload)
        assertEquals(listOf("erase:userdata", "getvar:version"), d.commands)
    }

    @Test fun nothingNewIsSentWhileTheOwedReplyIsMissing() {
        val d = slowDevice()
        val w = wire(d)
        assertEquals(ResponseType.TIMEOUT, w.sendCommandLocked("getvar:product", 3000).type)
        repeat(2) {
            val next = w.sendCommandLocked("getvar:version", 3000)
            assertEquals(ResponseType.ERROR, next.type)
            assertTrue(next.payload, next.payload.contains("out of sync"))
        }
        assertEquals(listOf("getvar:product"), d.commands)
    }

    @Test fun okayInReplyToDownloadIsAProtocolError() {
        val d = slowDevice()
        d.answers["download:00000064"] = 0L to "OKAY"
        val w = wire(d)
        assertEquals(ResponseType.ERROR, w.startDownloadLocked(100).type)
        assertTrue(w.isOutOfSync)
    }

    @Test fun aDataReplyOwedAfterCancelIsCompletedWithZeros() {
        val d = slowDevice()
        d.answers["download:00000064"] = 2_000L to "DATA00000064"
        val w = wire(d)
        assertThrows(CancellationException::class.java) { w.startDownloadLocked(100) { d.clock >= 500 } }
        assertEquals("0.4", w.sendCommandLocked("getvar:version", 3000).payload)
        assertEquals(100L, d.zeroBytes)
    }

    @Test fun failedZeroPaddingKeepsTheDataPhaseOpen() {
        val d = slowDevice()
        d.expecting = 1000
        d.failData = true
        val w = wire(d)
        w.beginDataPhase(1000)
        w.abandonDataPhase()
        w.abandonDataPhase()   // calling it twice must not shrink what is still owed
        assertEquals(ResponseType.ERROR, w.sendCommandLocked("getvar:version", 3000).type)
        assertTrue("no command may reach a device in its data phase", d.commands.isEmpty())
        d.failData = false
        assertEquals("0.4", w.sendCommandLocked("getvar:version", 3000).payload)
        assertEquals(1000L, d.zeroBytes)
    }

    @Test fun failedPaddingIsFineWhenTheDeviceAlreadyHasEverything() {
        val d = slowDevice()
        d.failData = true
        d.replies.add(0L to "OKAY")
        val w = wire(d)
        w.beginDataPhase(1000)
        w.abandonDataPhase()
        assertEquals("0.4", w.sendCommandLocked("getvar:version", 3000).payload)
    }

    @Test fun skippingIsRelativeToWhereTheStreamAlreadyIs() {
        val file = File.createTempFile("window", ".bin").apply {
            writeBytes(ByteArray(256) { it.toByte() })
            deleteOnExit()
        }
        // A window into a larger file (AssetFileDescriptor) starts at a non-zero position.
        FileInputStream(file).use { input ->
            assertEquals(16L, input.skip(16))
            assertTrue(FastbootUsbDevice.skipExactly(input, 10))
            assertEquals(26, input.read())
        }
        // A pipe cannot seek: its channel throws and the bytes are consumed instead.
        object : FileInputStream(file) {
            override fun getChannel(): FileChannel = throw IOException("Illegal seek")
        }.use { pipe ->
            assertTrue(FastbootUsbDevice.skipExactly(pipe, 100))
            assertEquals(100, pipe.read())
        }
        val noSkip = object : InputStream() {
            private val source = ByteArrayInputStream(ByteArray(8) { it.toByte() })
            override fun read(): Int = source.read()
            override fun skip(n: Long): Long = 0L
        }
        assertTrue(FastbootUsbDevice.skipExactly(noSkip, 5))
        assertEquals(5, noSkip.read())
        assertFalse(FastbootUsbDevice.skipExactly(noSkip, 100))
    }

    @Test fun lockAndUnlockCommandsInvalidateTheCachedLockState() {
        for (c in listOf("oem unlock", "oem lock", "flashing lock", "flashing unlock_critical", "flashing lock_critical", "OEM Unlock-go")) {
            assertTrue(c, FastbootUsbDevice.changesLockState(c))
        }
        for (c in listOf("oem device-info", "getvar:unlocked", "flash:boot", "oem locked-state", "flashing get_unlock_ability")) {
            assertFalse(c, FastbootUsbDevice.changesLockState(c))
        }
    }

    @Test fun aPlaceholderSerialNeverRulesAPhoneOut() {
        assertFalse(ReconnectIdentityMatcher.usbSerialRulesOut("0123456789ABCDEF", "R58M12ABCDE"))
        assertFalse(ReconnectIdentityMatcher.usbSerialRulesOut("R58M12ABCDE", null))
        assertFalse(ReconnectIdentityMatcher.usbSerialRulesOut("R58M12ABCDE", "r58m12abcde"))
        assertTrue(ReconnectIdentityMatcher.usbSerialRulesOut("R58M12ABCDE", "99887766AA"))
    }

    private fun shellPacket(id: Int, data: ByteArray): ByteArray =
        ByteBuffer.allocate(5 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(id.toByte()).putInt(data.size).put(data).array()

    @Test fun shellV2CarriesOutputAndTheExitStatus() {
        val stream = ByteArrayOutputStream().apply {
            write(shellPacket(1, "out ".toByteArray()))
            write(shellPacket(2, "ls: /nope: No such file".toByteArray()))
            write(shellPacket(3, byteArrayOf(1)))
        }.toByteArray()
        val result = AdbShellProtocol.decode(stream)
        assertEquals("out ls: /nope: No such file", String(result.output))
        assertEquals(1, result.exitCode)

        val cut = AdbShellProtocol.decode(shellPacket(1, "partial".toByteArray()).copyOf(9))
        assertEquals("part", String(cut.output))
        assertNull(cut.exitCode)

        assertTrue(AdbShellProtocol.isSupported(mapOf("features" to "cmd,stat_v2,shell_v2")))
        assertFalse(AdbShellProtocol.isSupported(mapOf("features" to "cmd")))
        assertFalse(AdbShellProtocol.isSupported(emptyMap()))
    }

    @Test fun zeroLengthPacketOnlyAfterPayloadsEndingOnAPacketBoundary() {
        assertTrue(AdbMessage.needsZeroLengthPacket(65536, 512))
        assertTrue(AdbMessage.needsZeroLengthPacket(1024, 1024))
        assertFalse(AdbMessage.needsZeroLengthPacket(24, 512))
        assertFalse(AdbMessage.needsZeroLengthPacket(65535, 512))
        assertFalse(AdbMessage.needsZeroLengthPacket(0, 512))
    }

    @Test fun aXiaomiPhoneBootedIntoAndroidIsNotAMiAssistantDevice() {
        assertEquals(ConnectionMode.DISCONNECTED, UsbHub.mapModeToConnectionMode(FastbootMode.ADB, isXiaomiVendor = true))
        assertEquals(ConnectionMode.MI_ASSISTANT, UsbHub.mapModeToConnectionMode(FastbootMode.ADB_RECOVERY, isXiaomiVendor = true))
    }

    @Test fun serialsInOtherShapesAreMaskedToo() {
        assertEquals("Serial number: ****BCDE", LogRedactor.redact("Serial number: R58M12ABCDE"))
        assertEquals("Serial No.: ****BCDE", LogRedactor.redact("Serial No.: R58M12ABCDE"))
        assertEquals("****BCDE\tdevice", LogRedactor.redact("R58M12ABCDE\tdevice"))
        assertEquals("[12:00:01.000] ****BCDE fastboot", LogRedactor.redact("[12:00:01.000] R58M12ABCDE fastboot"))
        for (line in listOf("Reading the serial number failed", "Connect your device", "> fastboot devices")) {
            assertEquals(line, LogRedactor.redact(line))
        }
    }
}
