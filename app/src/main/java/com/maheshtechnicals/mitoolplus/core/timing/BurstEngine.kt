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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext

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

/** One request of the burst: which trigger moment it belongs to and when it must leave. */
data class BurstShot(val momentIndex: Int, val atBeijingMs: Long)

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
        private const val MAX_SENDER_THREADS = 50

        /** All shots of all moments in send order. Moments overlap, so they must be interleaved, not run one by one. */
        fun buildShotSchedule(momentsBeijingMs: List<Long>, burstCount: Int, burstIntervalMs: Int): List<BurstShot> =
            momentsBeijingMs
                .flatMapIndexed { momentIdx, momentMs ->
                    List(burstCount) { shot -> BurstShot(momentIdx, momentMs + shot.toLong() * burstIntervalMs) }
                }
                .sortedBy { it.atBeijingMs }
    }

    suspend fun executeBurst(
        token: String,
        deviceId: String,
        triggerMomentsBeijingMs: List<Long>,
        burstCount: Int,
        burstIntervalMs: Int,
        onProgress: (sent: Int, total: Int) -> Unit,
        onLog: (ApplyLogLevel, String) -> Unit,
        executorOverride: ApplyExecutor? = null,
        dispatcherOverride: CoroutineDispatcher? = null,
        beijingNowProvider: () -> Long = { ntpClock.beijingNowMs() },
        // The quota resets at this instant: a "quota reached" answer to a request sent earlier is yesterday's quota.
        quotaResetBeijingMs: Long = 0L,
        // Called with what had happened so far when the burst is cancelled, before the cancellation propagates.
        onCancelled: (BurstRunSummary) -> Unit = {}
    ): BurstRunSummary {
        val safeCount = burstCount.coerceIn(MIN_BURST_COUNT, MAX_BURST_COUNT)
        val safeInterval = burstIntervalMs.coerceIn(MIN_BURST_INTERVAL_MS, MAX_BURST_INTERVAL_MS)
        val moments = triggerMomentsBeijingMs.ifEmpty { listOf(beijingNowProvider()) }
        val schedule = buildShotSchedule(moments, safeCount, safeInterval)
        val totalPlanned = schedule.size

        val executor = executorOverride ?: object : ApplyExecutor {
            override fun sendApply(): Pair<ApplyParseResult, RawApiCallResult> {
                return apiClient.sendApplyBlocking(token, deviceId)
            }

            override suspend fun checkStatus(): AccountApplyState {
                return apiClient.checkStatusTyped(token, deviceId).first
            }
        }

        val pool = if (dispatcherOverride == null) {
            val size = totalPlanned.coerceIn(2, MAX_SENDER_THREADS)
            ThreadPoolExecutor(
                size, size, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()
            ) { r ->
                Thread(r, "MiToolPlus-Burst").apply { priority = Thread.MAX_PRIORITY }
            }.apply { prestartAllCoreThreads() }
        } else null

        val dispatcher = dispatcherOverride ?: pool!!.asCoroutineDispatcher()
        // The timing loop spin-waits, so it gets its own thread: never the UI thread the caller is on.
        val timingThread = if (dispatcherOverride == null) {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "MiToolPlus-BurstClock").apply { priority = Thread.MAX_PRIORITY }
            }.asCoroutineDispatcher()
        } else null
        val stopFlag = AtomicBoolean(false)
        val sentCounter = AtomicInteger(0)
        val badResponseCounter = AtomicInteger(0)
        val records = Collections.synchronizedList(mutableListOf<BurstRequestRecord>())

        val terminalOutcome = AtomicReference<ApplyOutcome?>(null)
        val terminalValidUntil = AtomicReference("")
        val terminalRetryAfter = AtomicReference("")
        val terminalSignal = CompletableDeferred<Unit>()
        val staleQuotaRetryAfter = AtomicReference<String?>(null)

        fun stopWith(outcome: ApplyOutcome, validUntil: String = "", retryAfter: String = "") {
            synchronized(terminalOutcome) {
                val current = terminalOutcome.get()
                // The first definitive answer wins, except that an approval (from a request already in flight)
                // beats any earlier refusal.
                if (current == null || (outcome == ApplyOutcome.APPROVED && current != ApplyOutcome.APPROVED)) {
                    terminalOutcome.set(outcome)
                    terminalValidUntil.set(validUntil)
                    terminalRetryAfter.set(retryAfter)
                }
            }
            stopFlag.set(true)
            terminalSignal.complete(Unit)
        }

        fun summarize(outcome: ApplyOutcome, validUntil: String, retryAfter: String): BurstRunSummary {
            val snapshot = synchronized(records) { records.toList() }
            return BurstRunSummary(
                outcome = outcome,
                validUntil = validUntil,
                retryAfter = retryAfter,
                requestsSent = sentCounter.get(),
                avgDriftMs = if (snapshot.isEmpty()) 0.0 else snapshot.map { it.driftMs }.average(),
                badResponseCount = badResponseCounter.get(),
                records = snapshot
            )
        }

        try {
            withContext(timingThread ?: EmptyCoroutineContext) {
                supervisorScope {
                    for ((momentIdx, scheduledMs) in schedule) {
                        if (stopFlag.get() || !isActive) break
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
                                    if (actualSentMs >= quotaResetBeijingMs) {
                                        onLog(ApplyLogLevel.WARNING, "#$sentNow Quota reached (drift ${drift}ms, retry: ${parsed.retryAfter})")
                                        stopWith(ApplyOutcome.QUOTA_REACHED, retryAfter = parsed.retryAfter)
                                    } else {
                                        // Sent before the reset: the answer is about the quota that is about to expire.
                                        staleQuotaRetryAfter.set(parsed.retryAfter)
                                        onLog(ApplyLogLevel.INFO, "#$sentNow Quota reached before the 00:00 reset — still firing.")
                                    }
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

                    if (!stopFlag.get()) {
                        withTimeoutOrNull(POST_BURST_WAIT_MS) {
                            terminalSignal.await()
                        }
                    }
                }
            }

            var finalOutcome = terminalOutcome.get() ?: ApplyOutcome.NO_RESPONSE
            var finalValidUntil = terminalValidUntil.get()
            var finalRetryAfter = terminalRetryAfter.get()

            if (finalOutcome == ApplyOutcome.NO_RESPONSE || finalOutcome == ApplyOutcome.APPROVED) {
                val status = executor.checkStatus()
                when (status) {
                    is AccountApplyState.Approved -> {
                        finalOutcome = ApplyOutcome.APPROVED
                        if (finalValidUntil.isBlank()) finalValidUntil = status.until
                    }
                    is AccountApplyState.Blocked -> if (finalOutcome == ApplyOutcome.NO_RESPONSE) {
                        finalOutcome = ApplyOutcome.BLOCKED
                        finalRetryAfter = status.until
                    }
                    AccountApplyState.TokenExpired -> if (finalOutcome == ApplyOutcome.NO_RESPONSE) finalOutcome = ApplyOutcome.TOKEN_EXPIRED
                    else -> Unit
                }
            }

            // Nothing better than a quota answer from before the reset arrived: report that one.
            val staleQuota = staleQuotaRetryAfter.get()
            if (finalOutcome == ApplyOutcome.NO_RESPONSE && staleQuota != null) {
                finalOutcome = ApplyOutcome.QUOTA_REACHED
                finalRetryAfter = staleQuota
            }

            return summarize(finalOutcome, finalValidUntil, finalRetryAfter)
        } catch (e: CancellationException) {
            onCancelled(
                summarize(
                    terminalOutcome.get() ?: ApplyOutcome.CANCELLED,
                    terminalValidUntil.get(),
                    terminalRetryAfter.get()
                )
            )
            throw e
        } finally {
            pool?.shutdownNow()
            timingThread?.close()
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
