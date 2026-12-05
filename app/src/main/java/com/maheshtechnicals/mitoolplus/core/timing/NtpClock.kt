package com.maheshtechnicals.mitoolplus.core.timing

import android.os.SystemClock
import com.maheshtechnicals.mitoolplus.data.model.NtpServerOption
import com.maheshtechnicals.mitoolplus.data.model.NtpSyncResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.abs

data class SntpSample(
    val server: String,
    val offsetMs: Long,
    val rttMs: Long,
    val serverTxUtcMs: Long,
    val syncedMonotonicNanos: Long
)

interface SntpTransport {
    fun query(host: String, timeoutMs: Int = 2500): SntpSample
}

interface ClockProvider {
    fun currentTimeMillis(): Long
    fun elapsedRealtimeNanos(): Long
}

class SystemClockProvider : ClockProvider {
    override fun currentTimeMillis(): Long = System.currentTimeMillis()
    override fun elapsedRealtimeNanos(): Long = SystemClock.elapsedRealtimeNanos()
}

class UdpSntpTransport(
    private val clock: ClockProvider = SystemClockProvider()
) : SntpTransport {

    companion object {
        private const val NTP_PORT = 123
        private const val NTP_PACKET_SIZE = 48
        private const val OFFSET_1900_TO_1970_SECONDS = 2208988800L
        private const val TRANSMIT_TIME_OFFSET = 40
        private const val RECEIVE_TIME_OFFSET = 32
    }

    override fun query(host: String, timeoutMs: Int): SntpSample {
        val address = InetAddress.getByName(host)
        val buffer = ByteArray(NTP_PACKET_SIZE)
        buffer[0] = 0x1B // LI=0, VN=3, Mode=3 (Client)

        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            val t1Sys = clock.currentTimeMillis()
            val t1Nanos = clock.elapsedRealtimeNanos()
            writeTimeStamp(buffer, TRANSMIT_TIME_OFFSET, t1Sys)

            val request = DatagramPacket(buffer, buffer.size, address, NTP_PORT)
            val responseBuffer = ByteArray(NTP_PACKET_SIZE)
            val response = DatagramPacket(responseBuffer, responseBuffer.size)

            socket.send(request)
            socket.receive(response)

            val t4Nanos = clock.elapsedRealtimeNanos()
            val elapsedMs = (t4Nanos - t1Nanos) / 1_000_000L
            val t4Sys = t1Sys + elapsedMs

            val leap = (responseBuffer[0].toInt() shr 6) and 0x3
            val stratum = responseBuffer[1].toInt() and 0xFF
            val rawT2 = read32(responseBuffer, RECEIVE_TIME_OFFSET)
            val rawT3 = read32(responseBuffer, TRANSMIT_TIME_OFFSET)
            if (leap == 3 || stratum == 0 || stratum > 15 || rawT2 == 0L || rawT3 == 0L) {
                throw java.io.IOException("Invalid SNTP response (LI=$leap, stratum=$stratum)")
            }

            val t2 = readTimeStamp(responseBuffer, RECEIVE_TIME_OFFSET)
            val t3 = readTimeStamp(responseBuffer, TRANSMIT_TIME_OFFSET)

            val rtt = (t4Sys - t1Sys) - (t3 - t2)
            val offset = ((t2 - t1Sys) + (t3 - t4Sys)) / 2L
            val safeRtt = rtt.coerceAtLeast(0L)
            val txNowUtc = t4Sys + offset

            return SntpSample(
                server = host,
                offsetMs = offset,
                rttMs = safeRtt,
                serverTxUtcMs = txNowUtc,
                syncedMonotonicNanos = t4Nanos
            )
        }
    }

    private fun read32(buffer: ByteArray, offset: Int): Long {
        val b0 = buffer[offset].toLong() and 0xFF
        val b1 = buffer[offset + 1].toLong() and 0xFF
        val b2 = buffer[offset + 2].toLong() and 0xFF
        val b3 = buffer[offset + 3].toLong() and 0xFF
        return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    private fun readTimeStamp(buffer: ByteArray, offset: Int): Long {
        val seconds = read32(buffer, offset)
        val fraction = read32(buffer, offset + 4)
        val unixSeconds = seconds - OFFSET_1900_TO_1970_SECONDS
        val millisFraction = (fraction * 1000L) ushr 32
        return unixSeconds * 1000L + millisFraction
    }

    private fun writeTimeStamp(buffer: ByteArray, offset: Int, timeMs: Long) {
        val seconds = timeMs / 1000L
        val millis = timeMs - seconds * 1000L
        val ntpSeconds = seconds + OFFSET_1900_TO_1970_SECONDS
        val fraction = (millis shl 32) / 1000L

        buffer[offset] = (ntpSeconds shr 24).toByte()
        buffer[offset + 1] = (ntpSeconds shr 16).toByte()
        buffer[offset + 2] = (ntpSeconds shr 8).toByte()
        buffer[offset + 3] = ntpSeconds.toByte()

        buffer[offset + 4] = (fraction shr 24).toByte()
        buffer[offset + 5] = (fraction shr 16).toByte()
        buffer[offset + 6] = (fraction shr 8).toByte()
        buffer[offset + 7] = fraction.toByte()
    }
}

/**
 * SNTP-synchronized Beijing clock anchored to monotonic [SystemClock.elapsedRealtimeNanos].
 */
class NtpClock(
    private val clock: ClockProvider = SystemClockProvider(),
    private val transport: SntpTransport = UdpSntpTransport(clock)
) {
    private val _syncState = MutableStateFlow<NtpSyncResult?>(null)
    val syncState: StateFlow<NtpSyncResult?> = _syncState.asStateFlow()

    @Volatile
    private var anchorUtcMs: Long = clock.currentTimeMillis()

    @Volatile
    private var anchorMonotonicNanos: Long = clock.elapsedRealtimeNanos()

    @Volatile
    private var hasNtpSync: Boolean = false

    fun beijingNowMs(): Long {
        if (!hasNtpSync && _syncState.value == null) {
            return clock.currentTimeMillis()
        }
        val elapsedMs = (clock.elapsedRealtimeNanos() - anchorMonotonicNanos) / 1_000_000L
        return anchorUtcMs + elapsedMs
    }

    fun isSynced(): Boolean = hasNtpSync

    fun currentOffsetMs(): Long = _syncState.value?.offsetMs ?: 0L

    fun useDeviceClockFallback(): NtpSyncResult {
        val nowSys = clock.currentTimeMillis()
        val nowMono = clock.elapsedRealtimeNanos()
        anchorUtcMs = nowSys
        anchorMonotonicNanos = nowMono
        hasNtpSync = false
        val result = NtpSyncResult(
            offsetMs = 0L,
            rttMs = 0L,
            serverUsed = "Device Clock",
            syncedAtMonotonicNanos = nowMono,
            syncedBeijingEpochMs = nowSys,
            usedDeviceClockFallback = true
        )
        _syncState.value = result
        return result
    }

    suspend fun sync(
        primary: NtpServerOption = NtpServerOption.GOOGLE,
        fallbacks: List<String> = DEFAULT_FALLBACKS,
        samplesPerServer: Int = 4
    ): Result<NtpSyncResult> = withContext(Dispatchers.IO) {
        val servers = (listOf(primary.host) + fallbacks).distinct()
        for (server in servers) {
            val samples = mutableListOf<SntpSample>()
            repeat(samplesPerServer.coerceIn(3, 5)) {
                runCatching { transport.query(server) }
                    .onSuccess { samples.add(it) }
            }
            val best = selectBestSample(samples)
            if (best != null) {
                anchorUtcMs = best.serverTxUtcMs
                anchorMonotonicNanos = best.syncedMonotonicNanos
                hasNtpSync = true
                val result = NtpSyncResult(
                    offsetMs = best.offsetMs,
                    rttMs = best.rttMs,
                    serverUsed = best.server,
                    syncedAtMonotonicNanos = best.syncedMonotonicNanos,
                    syncedBeijingEpochMs = best.serverTxUtcMs,
                    usedDeviceClockFallback = false
                )
                _syncState.value = result
                return@withContext Result.success(result)
            }
        }
        Result.failure(IllegalStateException("All NTP servers failed"))
    }

    companion object {
        val DEFAULT_FALLBACKS = listOf(
            "ntp.aliyun.com",
            "ntp.tencent.com",
            "cn.pool.ntp.org",
            "pool.ntp.org"
        )

        fun selectBestSample(samples: List<SntpSample>): SntpSample? {
            if (samples.isEmpty()) return null
            if (samples.size < 3) return samples.minByOrNull { it.rttMs }
            val sortedRtts = samples.map { it.rttMs }.sorted()
            val medianRtt = sortedRtts[sortedRtts.size / 2]
            val medianOffset = samples.map { it.offsetMs }.sorted()[samples.size / 2]
            val maxAllowedRtt = maxOf(medianRtt * 2.5, medianRtt + 150.0)
            val filtered = samples.filter {
                it.rttMs <= maxAllowedRtt && abs(it.offsetMs - medianOffset) <= 2_000L
            }
            return (if (filtered.isNotEmpty()) filtered else samples).minByOrNull { it.rttMs }
        }
    }
}
