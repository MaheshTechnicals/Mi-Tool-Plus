package com.maheshtechnicals.mitoolplus.universal.fastboot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Audit A1/A4/A5/A6/A10: the fastboot wire protocol against a scripted fake device. */
class FastbootWireTest {

    /** A tiny fastboot device: command parsing, a data phase that counts bytes, and a queue of pending replies. */
    private class FakeDevice : BulkLink {
        override val outMaxPacket = 512
        override val inMaxPacket = 512
        var clock = 0L
        val inQueue = ArrayDeque<ByteArray>()
        var expecting = 0L
        val received = ByteArrayOutputStream()
        val commands = mutableListOf<String>()
        val replies = mutableMapOf<String, String>()
        var dataSizeOverride: Long? = null
        var mute = false
        var inError = false

        var failOutCall = -1
        var acceptedOnFail = 0
        var failIsSlow = false
        var outCalls = 0

        override fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            outCalls++
            if (outCalls == failOutCall) {
                consume(buffer, acceptedOnFail)
                clock += if (failIsSlow) timeoutMs else 5
                return -1
            }
            consume(buffer, length)
            return length
        }

        override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            if (inError) return -1
            val next = inQueue.removeFirstOrNull()
            if (next == null) {
                clock += timeoutMs
                return -1
            }
            System.arraycopy(next, 0, buffer, 0, next.size)
            return next.size
        }

        private fun consume(buffer: ByteArray, n: Int) {
            var off = 0
            if (expecting > 0) {
                val take = minOf(expecting, n.toLong()).toInt()
                received.write(buffer, 0, take)
                expecting -= take
                off = take
                if (expecting == 0L) inQueue.add("OKAY".toByteArray())
            }
            if (off < n) {
                val cmd = String(buffer, off, n - off, Charsets.US_ASCII)
                commands.add(cmd)
                handle(cmd)
            }
        }

        private fun handle(cmd: String) {
            if (cmd.startsWith("download:")) {
                val size = cmd.substring(9).toLong(16)
                expecting = size
                inQueue.add(String.format("DATA%08x", dataSizeOverride ?: size).toByteArray())
                return
            }
            if (mute) return
            val reply = replies.entries.firstOrNull { cmd.startsWith(it.key) }?.value ?: "FAILunknown command"
            inQueue.add(reply.toByteArray())
        }
    }

    private fun wire(dev: FakeDevice) = FastbootWire(dev, pause = { dev.clock += it }, clock = { dev.clock })

    private fun image(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

    private fun download(w: FastbootWire, data: ByteArray): FastbootResponse = runBlocking {
        w.mutex.withLock { w.downloadLocked(ByteArrayInputStream(data), data.size.toLong()) { _, _ -> } }
    }

    @Test fun cleanDownloadDeliversExactBytes() {
        val dev = FakeDevice()
        val data = image(70_000)
        val resp = download(wire(dev), data)
        assertTrue(resp.toString(), resp.isSuccess)
        assertArrayEquals(data, dev.received.toByteArray())
    }

    @Test fun aFailedWriteInsideADataPhaseIsNeverResent() {
        val dev = FakeDevice()
        dev.failOutCall = 4            // call 1 = download:, calls 2.. = 16 KiB chunks
        dev.acceptedOnFail = 100       // the device took part of the failing URB; Android reports only -1
        dev.failIsSlow = true          // a 20 s timeout, not a submit error
        val w = wire(dev)
        val data = image(70_000)
        val resp = download(w, data)
        assertEquals(ResponseType.ERROR, resp.type)
        assertTrue(w.isOutOfSync)
        // 2 full chunks confirmed + the 100 bytes the device took, and not a single byte more or repeated
        assertEquals(2 * 16384 + 100, dev.received.size())
        assertArrayEquals(data.copyOfRange(0, 2 * 16384 + 100), dev.received.toByteArray())
        assertEquals("no write after the failure", 4, dev.outCalls)
    }

    @Test fun nextCommandFinishesTheAbandonedDownloadAndGetsItsOwnReply() {
        val dev = FakeDevice()
        dev.replies["getvar:version"] = "OKAY0.4"
        dev.failOutCall = 3
        dev.failIsSlow = true
        val w = wire(dev)
        download(w, image(70_000))
        val resp = runBlocking { w.mutex.withLock { w.sendCommandLocked("getvar:version", 3000) } }
        assertEquals("0.4", resp.payload)
        assertEquals("device must be idle again", 0L, dev.expecting)
        assertFalse(w.isOutOfSync)
    }

    @Test fun aLateReplyAfterATimeoutIsNotTakenForTheNextCommand() {
        val dev = FakeDevice()
        dev.replies["getvar:version"] = "OKAY0.4"
        dev.mute = true
        val w = wire(dev)
        val first = runBlocking { w.mutex.withLock { w.sendCommandLocked("getvar:product", 3000) } }
        assertEquals(ResponseType.TIMEOUT, first.type)
        assertTrue(w.isOutOfSync)
        dev.mute = false
        dev.inQueue.add("OKAYstale".toByteArray())          // the device finally answers the first command
        val second = runBlocking { w.mutex.withLock { w.sendCommandLocked("getvar:version", 3000) } }
        assertEquals("0.4", second.payload)
    }

    @Test fun dataSizeThatDiffersFromTheRequestIsRejectedBeforeStreaming() {
        val dev = FakeDevice()
        dev.dataSizeOverride = 0x10
        val w = wire(dev)
        val resp = download(w, image(0x20))
        assertEquals(ResponseType.ERROR, resp.type)
        assertTrue(resp.payload, resp.payload.contains("asked for"))
        assertEquals("nothing streamed", 0, dev.received.size())
        assertTrue(w.isOutOfSync)
    }

    @Test fun downloadsOverFourGiBAreRejectedWithoutTouchingTheDevice() {
        val dev = FakeDevice()
        val w = wire(dev)
        val resp = runBlocking { w.mutex.withLock { w.startDownloadLocked(0x1_0000_0000L) } }
        assertEquals(ResponseType.ERROR, resp.type)
        assertEquals(0, dev.outCalls)
        assertEquals(ResponseType.ERROR, runBlocking { w.mutex.withLock { w.startDownloadLocked(0L) } }.type)
    }

    @Test fun aQuickSubmitErrorBeforeAnyDataStepsDownTheChunkSize() {
        val dev = FakeDevice()
        dev.failOutCall = 2            // first data write rejected immediately, nothing accepted
        dev.acceptedOnFail = 0
        val w = wire(dev)
        val data = image(40_000)
        val resp = download(w, data)
        assertTrue(resp.toString(), resp.isSuccess)
        assertArrayEquals(data, dev.received.toByteArray())
        assertTrue(w.activeBulkChunkSize < FastbootConstants.BULK_CHUNK_SIZE)
    }

    @Test fun cancellingStopsTheTransferAndKeepsTheLinkConsistent() {
        val dev = FakeDevice()
        dev.replies["getvar:version"] = "OKAY0.4"
        dev.clock = 1_000          // progress callbacks are throttled to one per 100 ms
        val w = wire(dev)
        val data = image(200_000)
        var job: Job? = null
        var thrown: Throwable? = null
        runBlocking {
            job = launch {
                try {
                    w.mutex.withLock {
                        w.downloadLocked(ByteArrayInputStream(data), data.size.toLong()) { sent, _ ->
                            if (sent >= 16384) job?.cancel()
                        }
                    }
                } catch (e: CancellationException) {
                    thrown = e
                    throw e
                }
            }
            job!!.join()
        }
        assertTrue("cancellation must propagate", thrown is CancellationException)
        val receivedBeforeResync = dev.received.size()
        assertTrue("transfer stopped early", receivedBeforeResync < data.size)
        assertTrue(w.isOutOfSync)
        // and the link is usable again afterwards
        val resp = runBlocking { w.mutex.withLock { w.sendCommandLocked("getvar:version", 3000) } }
        assertEquals("0.4", resp.payload)
        assertEquals(0L, dev.expecting)
    }

    @Test fun aReadErrorThatReturnsAtOnceIsNotWaitedOut() {
        val dev = FakeDevice()
        dev.inError = true
        val w = wire(dev)
        val resp = runBlocking { w.mutex.withLock { w.sendCommandLocked("getvar:product", 240_000) } }
        assertEquals(ResponseType.TIMEOUT, resp.type)
        assertTrue("must not burn the whole timeout", dev.clock < 5_000)
    }

    @Test fun infoLinesRestartTheWait() {
        val dev = FakeDevice()
        val w = wire(dev)
        val infos = mutableListOf<String>()
        dev.replies["flash:"] = "INFOwriting"
        // INFO, then the final OKAY arrives after the first deadline would have passed
        val resp = runBlocking {
            w.mutex.withLock {
                dev.inQueue.add("INFOstart".toByteArray())
                repeat(5) { dev.inQueue.add(ByteArray(0)) }
                dev.inQueue.add("OKAYdone".toByteArray())
                w.readResponse(1000, FastbootWire.NEVER) { infos.add(it) }
            }
        }
        assertEquals("done", resp.payload)
        assertEquals(listOf("start"), infos)
    }
}
