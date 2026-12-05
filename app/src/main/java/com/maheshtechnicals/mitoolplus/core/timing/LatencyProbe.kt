package com.maheshtechnicals.mitoolplus.core.timing

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.maheshtechnicals.mitoolplus.core.XiaomiCommunityClient
import com.maheshtechnicals.mitoolplus.data.model.LatencyQuality
import com.maheshtechnicals.mitoolplus.data.model.LatencyResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Probes TCP + HTTPS latency to Xiaomi's unlock API and tracks per-transport (Wi-Fi vs Mobile) results.
 */
class LatencyProbe(
    private val context: Context,
    private val apiClient: XiaomiCommunityClient
) {
    private val _latency = MutableStateFlow<LatencyResult?>(null)
    val latency: StateFlow<LatencyResult?> = _latency.asStateFlow()

    private val _byTransport = MutableStateFlow<Map<String, LatencyResult>>(emptyMap())
    val byTransport: StateFlow<Map<String, LatencyResult>> = _byTransport.asStateFlow()

    suspend fun measure(token: String, deviceId: String): Result<LatencyResult> =
        withContext(Dispatchers.IO) {
            val host = XiaomiCommunityClient.API_HOST
            val tcpSamples = mutableListOf<Long>()
            val httpSamples = mutableListOf<Long>()

            repeat(5) {
                runCatching { measureTcpConnectMs(host, 443) }
                    .onSuccess { tcpSamples.add(it) }
                if (token.isNotBlank()) {
                    val (_, raw) = apiClient.checkStatusTyped(token, deviceId)
                    if (raw.httpCode != null) {
                        httpSamples.add(raw.elapsedMs)
                    }
                }
            }

            if (tcpSamples.isEmpty() && httpSamples.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("Unable to reach $host"))
            }

            val tcpAvg = dropHighestAndAverage(tcpSamples)
            val httpAvg = if (httpSamples.isNotEmpty()) dropHighestAndAverage(httpSamples) else tcpAvg
            val avg = (httpAvg + tcpAvg) / 2L

            val result = LatencyResult(
                httpLatencyMs = httpAvg,
                tcpLatencyMs = tcpAvg,
                avgLatencyMs = avg,
                quality = classifyQuality(avg),
                measuredAtEpochMs = System.currentTimeMillis()
            )
            _latency.value = result
            val key = if (isOnWifi()) "wifi" else "mobile"
            _byTransport.value = _byTransport.value + (key to result)
            Result.success(result)
        }

    private fun isOnWifi(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun measureTcpConnectMs(host: String, port: Int): Long {
        val start = System.nanoTime()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 2500)
        }
        return ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
    }

    companion object {
        fun dropHighestAndAverage(samples: List<Long>): Long {
            if (samples.isEmpty()) return 0L
            if (samples.size == 1) return samples.first()
            val trimmed = samples.sorted().dropLast(1)
            return trimmed.sum() / trimmed.size
        }

        fun classifyQuality(avgMs: Long): LatencyQuality = when {
            avgMs < 150L -> LatencyQuality.GREAT
            avgMs <= 350L -> LatencyQuality.GOOD
            else -> LatencyQuality.POOR
        }
    }
}
