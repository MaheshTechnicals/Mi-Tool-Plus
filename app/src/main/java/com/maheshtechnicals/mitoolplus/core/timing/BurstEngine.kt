package com.maheshtechnicals.mitoolplus.core.timing

import android.os.Build
import com.maheshtechnicals.mitoolplus.core.ApplyParseResult
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.core.RawApiCallResult
import com.maheshtechnicals.mitoolplus.core.XiaomiCommunityClient
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogLevel
import com.maheshtechnicals.mitoolplus.data.model.ApplyOutcome
import com.maheshtechnicals.mitoolplus.data.model.BurstRequestRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

interface ApplyExecutor {
    fun sendApply(): Pair<ApplyParseResult, RawApiCallResult>
    suspend fun checkStatus(): AccountApplyState
}

data class BurstRunSummary(
    val outcome: ApplyOutcome,
    val validUntil: String = "",
    val retryAfter: String = "",
    val requestsSent: Int,
    val avgDriftMs: Double,
    val badResponseCount: Int,
    val records: List<BurstRequestRecord>
)

/**
 * High-precision concurrent request burst engine targeting scheduled Beijing trigger moments.
 */
class BurstEngine(
    private val ntpClock: NtpClock,
    private val apiClient: XiaomiCommunityClient
) {
    companion object {
        const val MIN_BURST_COUNT = 1
        const val MAX_BURST_COUNT = 50
        const val MIN_BURST_INTERVAL_MS = 10
        const val MAX_BURST_INTERVAL_MS = 500
        private const val BUSY_WAIT_WINDOW_MS = 30L
        private const val POST_BURST_WAIT_MS = 10_000L
    }

    suspend fun executeBurst(
        token: String,
        deviceId: String,
        triggerMomentsBeijingMs: List<Long>,
        burstCount: Int,
        burstIntervalMs: Int,
        onProgress: (sent: Int, total: Int) -> Unit,
        onLog: (ApplyLogLevel, String) -> Unit,
        dryRun: Boolean = false,
        executorOverride: ApplyExecutor? = null,
        dispatcherOverride: CoroutineDispatcher? = null,
        beijingNowProvider: () -> Long = { ntpClock.beijingNowMs() }
    ): BurstRunSummary {
        val safeCount = burstCount.coerceIn(MIN_BURST_COUNT, MAX_BURST_COUNT)
        val safeInterval = burstIntervalMs.coerceIn(MIN_BURST_INTERVAL_MS, MAX_BURST_INTERVAL_MS)
        val moments = triggerMomentsBeijingMs.ifEmpty { listOf(beijingNowProvider()) }
        val totalPlanned = moments.size * safeCount

        val executor = executorOverride ?: object : ApplyExecutor {
            override fun sendApply(): Pair<ApplyParseResult, RawApiCallResult> {
                if (dryRun) {
                    val (_, raw) = kotlinx.coroutines.runBlocking { apiClient.checkStatusTyped(token, deviceId) }
                    return ApplyParseResult.Rejected to raw
                }
                return apiClient.sendApplyBlocking(token, deviceId)
            }

            override suspend fun checkStatus(): AccountApplyState {
                return apiClient.checkStatusTyped(token, deviceId).first
            }
        }

        val pool = if (dispatcherOverride == null) {
            val size = safeCount.coerceIn(2, 24)
            ThreadPoolExecutor(
                size, size, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()
            ) { r ->
                Thread(r, "MiToolPlus-Burst").apply { priority = Thread.MAX_PRIORITY }
            }.apply { prestartAllCoreThreads() }
        } else null

        val dispatcher = dispatcherOverride ?: pool!!.asCoroutineDispatcher()
        val stopFlag = AtomicBoolean(false)
        val sentCounter = AtomicInteger(0)
        val badResponseCounter = AtomicInteger(0)
        val records = Collections.synchronizedList(mutableListOf<BurstRequestRecord>())

        val terminalOutcome = AtomicReference<ApplyOutcome?>(null)
        val terminalValidUntil = AtomicReference("")
        val terminalRetryAfter = AtomicReference("")
        val terminalSignal = CompletableDeferred<Unit>()

        fun stopWith(outcome: ApplyOutcome, validUntil: String = "", retryAfter: String = "") {
            if (stopFlag.compareAndSet(false, true)) {
                terminalOutcome.set(outcome)
                terminalValidUntil.set(validUntil)
                terminalRetryAfter.set(retryAfter)
                terminalSignal.complete(Unit)
            }
        }

        try {
            supervisorScope {
                for ((momentIdx, momentMs) in moments.withIndex()) {
                    if (stopFlag.get() || !isActive) break
                    for (shotIdx in 0 until safeCount) {
                        if (stopFlag.get() || !isActive) break
                        val scheduledMs = momentMs + (shotIdx.toLong() * safeInterval)
                        waitUntilBeijing(scheduledMs, stopFlag, beijingNowProvider)
                        if (stopFlag.get() || !isActive) break

                        launch(dispatcher) {
                            if (stopFlag.get()) return@launch
                            val sentNow = sentCounter.incrementAndGet()
                            val actualSentMs = beijingNowProvider()
                            onProgress(sentNow, totalPlanned)
                            val (parsed, raw) = executor.sendApply()
                            val responseMs = beijingNowProvider()

                            val (apiCode, applyResult, deadline) = when (parsed) {
                                is ApplyParseResult.Approved -> Triple(0, 1, parsed.validUntil)
                                is ApplyParseResult.QuotaReached -> Triple(0, 3, parsed.retryAfter)
                                is ApplyParseResult.Blocked -> Triple(0, 4, parsed.until)
                                ApplyParseResult.Rejected -> Triple(100001, null, null)
                                ApplyParseResult.MaybeApprovedRecheck -> Triple(100003, null, null)
                                ApplyParseResult.TokenExpired -> Triple(100004, null, null)
                                is ApplyParseResult.Unknown -> Triple(parsed.apiCode, parsed.applyResult, parsed.note)
                            }

                            records.add(
                                BurstRequestRecord(
                                    index = sentNow,
                                    triggerMomentIndex = momentIdx,
                                    scheduledBeijingMs = scheduledMs,
                                    actualSentBeijingMs = actualSentMs,
                                    responseBeijingMs = responseMs,
                                    httpCode = raw.httpCode,
                                    apiCode = apiCode,
                                    applyResult = applyResult,
                                    deadlineFormat = deadline,
                                    errorNote = raw.error
                                )
                            )

                            val drift = actualSentMs - scheduledMs
                            onLog(
                                ApplyLogLevel.INFO,
                                "Shot #$sentNow | sched ${FormatUtils.formatBeijingClockMs(scheduledMs)} | " +
                                    "sent ${if (drift >= 0) "+" else ""}${drift}ms | resp ${responseMs - actualSentMs}ms | " +
                                    "HTTP ${raw.httpCode ?: "-"} code ${apiCode}${applyResult?.let { " result $it" } ?: ""}"
                            )

                            when (parsed) {
                                is ApplyParseResult.Approved -> {
                                    onLog(ApplyLogLevel.SUCCESS, "#$sentNow APPROVED (drift ${drift}ms, valid: ${parsed.validUntil})")
                                    stopWith(ApplyOutcome.APPROVED, validUntil = parsed.validUntil)
                                }
                                is ApplyParseResult.QuotaReached -> {
                                    onLog(ApplyLogLevel.WARNING, "#$sentNow Quota reached (drift ${drift}ms, retry: ${parsed.retryAfter})")
                                    stopWith(ApplyOutcome.QUOTA_REACHED, retryAfter = parsed.retryAfter)
                                }
                                is ApplyParseResult.Blocked -> {
                                    onLog(ApplyLogLevel.ERROR, "#$sentNow Blocked until ${parsed.until} (drift ${drift}ms)")
                                    stopWith(ApplyOutcome.BLOCKED, retryAfter = parsed.until)
                                }
                                ApplyParseResult.TokenExpired -> {
                                    onLog(ApplyLogLevel.ERROR, "#$sentNow Token expired (100004, drift ${drift}ms)")
                                    stopWith(ApplyOutcome.TOKEN_EXPIRED)
                                }
                                ApplyParseResult.MaybeApprovedRecheck -> {
                                    onLog(ApplyLogLevel.INFO, "#$sentNow Code 100003 — rechecking status...")
                                    val status = executor.checkStatus()
                                    if (status is AccountApplyState.Approved) {
                                        onLog(ApplyLogLevel.SUCCESS, "Status confirmed APPROVED until ${status.until}")
                                        stopWith(ApplyOutcome.APPROVED, validUntil = status.until)
                                    }
                                }
                                ApplyParseResult.Rejected -> {
                                    onLog(ApplyLogLevel.INFO, "#$sentNow Rejected (100001, drift ${drift}ms)")
                                }
                                is ApplyParseResult.Unknown -> {
                                    badResponseCounter.incrementAndGet()
                                    onLog(ApplyLogLevel.WARNING, "#$sentNow HTTP ${raw.httpCode ?: "-"} ${parsed.note}")
                                }
                            }
                        }
                    }
                }

                if (!stopFlag.get()) {
                    withTimeoutOrNull(POST_BURST_WAIT_MS) {
                        terminalSignal.await()
                    }
                }
            }

            var finalOutcome = terminalOutcome.get() ?: ApplyOutcome.NO_RESPONSE
            var finalValidUntil = terminalValidUntil.get()
            val finalRetryAfter = terminalRetryAfter.get()

            if (!dryRun && (finalOutcome == ApplyOutcome.NO_RESPONSE || finalOutcome == ApplyOutcome.APPROVED)) {
                val status = executor.checkStatus()
                when (status) {
                    is AccountApplyState.Approved -> {
                        finalOutcome = ApplyOutcome.APPROVED
                        if (finalValidUntil.isBlank()) finalValidUntil = status.until
                    }
                    is AccountApplyState.Blocked -> if (finalOutcome == ApplyOutcome.NO_RESPONSE) finalOutcome = ApplyOutcome.BLOCKED
                    AccountApplyState.TokenExpired -> if (finalOutcome == ApplyOutcome.NO_RESPONSE) finalOutcome = ApplyOutcome.TOKEN_EXPIRED
                    else -> Unit
                }
            }

            if (dryRun) finalOutcome = ApplyOutcome.DRY_RUN
            val snapshot = records.toList()
            val avgDrift = if (snapshot.isEmpty()) 0.0 else snapshot.map { it.driftMs }.average()
            return BurstRunSummary(
                outcome = finalOutcome,
                validUntil = finalValidUntil,
                retryAfter = finalRetryAfter,
                requestsSent = sentCounter.get(),
                avgDriftMs = avgDrift,
                badResponseCount = badResponseCounter.get(),
                records = snapshot
            )
        } finally {
            pool?.shutdownNow()
        }
    }

    private suspend fun waitUntilBeijing(
        targetBeijingMs: Long,
        stopFlag: AtomicBoolean,
        beijingNowProvider: () -> Long
    ) {
        while (!stopFlag.get()) {
            val remainingMs = targetBeijingMs - beijingNowProvider()
            if (remainingMs <= 0L) break
            if (remainingMs > BUSY_WAIT_WINDOW_MS) {
                delay((remainingMs - BUSY_WAIT_WINDOW_MS).coerceAtLeast(1L))
            } else {
                val guardNano = System.nanoTime() + ((remainingMs + 2L) * 1_000_000L)
                while (!stopFlag.get() && beijingNowProvider() < targetBeijingMs && System.nanoTime() < guardNano) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Thread.onSpinWait()
                    } else {
                        Thread.yield()
                    }
                }
                break
            }
        }
    }
}
