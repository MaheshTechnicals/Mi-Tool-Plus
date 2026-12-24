package com.maheshtechnicals.mitoolplus.core.timing

import android.content.Context
import android.os.SystemClock
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.core.XiaomiCommunityClient
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.ApplyHistoryRun
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogEntry
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogLevel
import com.maheshtechnicals.mitoolplus.data.model.ApplyOutcome
import com.maheshtechnicals.mitoolplus.data.model.ApplyRunState
import com.maheshtechnicals.mitoolplus.data.model.LatencyResult
import com.maheshtechnicals.mitoolplus.data.model.MiApplySettings
import com.maheshtechnicals.mitoolplus.data.model.NtpServerOption
import com.maheshtechnicals.mitoolplus.data.model.NtpSyncResult
import com.maheshtechnicals.mitoolplus.data.model.TriggerPlan
import com.maheshtechnicals.mitoolplus.data.repository.ApplyHistoryRepository
import java.net.InetAddress
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the armed schedule needs from the outside world (faked in unit tests). */
interface ApplyArmBackend {
    fun beijingNowMs(): Long

    /** Milliseconds that keep counting while the device sleeps. */
    fun monotonicMs(): Long
    fun needsClockSync(): Boolean
    fun ntpOffsetMs(): Long
    suspend fun syncClock(server: NtpServerOption): Result<NtpSyncResult>
    suspend fun measureLatency(token: String, deviceId: String): Result<LatencyResult>
    suspend fun resolveHost()
    suspend fun preWarm(token: String, deviceId: String)
    suspend fun checkStatus(token: String, deviceId: String): AccountApplyState
    suspend fun burst(
        token: String,
        deviceId: String,
        plan: TriggerPlan,
        burstCount: Int,
        burstIntervalMs: Int,
        onProgress: (sent: Int, total: Int) -> Unit,
        onLog: (ApplyLogLevel, String) -> Unit,
        onCancelled: (BurstRunSummary) -> Unit
    ): BurstRunSummary

    suspend fun recordRun(run: ApplyHistoryRun)
}

/** Keeps the process alive, visible and awake while a schedule exists, and remembers it across process death. */
interface ApplyKeepAlive {
    /** Shows or updates the ongoing notification (with Cancel) and holds a wake lock for [holdForMs]. */
    fun hold(title: String, detail: String, holdForMs: Long, countdownToWallClockMs: Long? = null)

    /** Drops the protection; a non-null [resultTitle] is left behind as a normal notification. */
    fun release(resultTitle: String? = null, resultDetail: String = "")
    fun saveMarker(marker: ArmMarker?)

    /** Returns the saved marker and removes it. */
    fun takeMarker(): ArmMarker?
}

/** What is written to disk while armed, so that a killed process can be reported on the next start. */
data class ArmMarker(
    val armedAtMs: Long,
    val profile: String,
    val burstCount: Int,
    val burstIntervalMs: Int
)

data class ApplyArmRequest(
    val token: String,
    val deviceId: String,
    val settings: MiApplySettings,
    val latency: LatencyResult? = null,
    /** Set by "Arm for Tomorrow": the midnight that was just used must not be armed again. */
    val skipLastMidnight: Boolean = false
)

data class ApplyArmSnapshot(
    val runState: ApplyRunState = ApplyRunState.Idle,
    val countdown: String = "",
    val plan: TriggerPlan? = null,
    val resultTitle: String = "",
    val resultDetail: String = "",
    val accountState: AccountApplyState? = null,
    val latency: LatencyResult? = null,
    val ntpSync: NtpSyncResult? = null,
    val ntpNeedsConfirm: Boolean = false
)

data class ApplyArmLog(val beijingMs: Long, val level: ApplyLogLevel, val message: String)

/**
 * The armed midnight schedule. It lives as long as the process (not the screen or the ViewModel), so backgrounding the
 * app, turning the screen off or leaving the Activity does not stop it. All public functions are main-thread only.
 */
class ApplyArmSession(
    private val scope: CoroutineScope,
    private val keepAlive: ApplyKeepAlive
) {
    private val _state = MutableStateFlow(ApplyArmSnapshot())
    val state: StateFlow<ApplyArmSnapshot> = _state.asStateFlow()

    private val _logs = MutableSharedFlow<ApplyArmLog>(
        replay = MAX_RUN_LOGS,
        extraBufferCapacity = MAX_RUN_LOGS,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val logs: SharedFlow<ApplyArmLog> = _logs.asSharedFlow()

    private val runLogs = ArrayList<ApplyLogEntry>()
    private var job: Job? = null

    @Volatile
    private var generation = 0

    @Volatile
    private var token = ""
    private var current: Pair<ApplyArmRequest, ApplyArmBackend>? = null
    private var lastRunMidnightMs = 0L

    val isActive: Boolean get() = _state.value.runState.isActive

    fun arm(request: ApplyArmRequest, backend: ApplyArmBackend) {
        job?.cancel()
        val runId = ++generation
        token = request.token
        current = request to backend
        synchronized(runLogs) { runLogs.clear() }
        _state.value = ApplyArmSnapshot(runState = ApplyRunState.Preparing)
        // Started right here, while the app is certainly in the foreground: a later background start is refused.
        keepAlive.hold("Mi Apply: preparing", "Syncing the clock and measuring latency…", PREPARE_HOLD_MS)
        job = scope.launch {
            try {
                runSchedule(runId, request, backend)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "Unexpected error"
                log(backend, ApplyLogLevel.ERROR, "Armed burst failed: $message")
                publish(runId) {
                    it.copy(runState = ApplyRunState.Idle, countdown = "", resultTitle = "Armed Burst Failed", resultDetail = message)
                }
                finish(runId, "Mi Apply: armed burst failed", message)
            }
        }
    }

    fun cancel() {
        val previous = _state.value.runState
        if (!previous.isActive) return
        val (request, backend) = current ?: return
        generation++
        log(backend, ApplyLogLevel.WARNING, "Armed burst schedule cancelled.")
        job?.cancel()
        job = null
        _state.value = ApplyArmSnapshot(
            resultTitle = "Schedule Cancelled",
            resultDetail = "Quota resets daily at 00:00 Beijing Time (UTC+8)"
        )
        // A burst that was already sending records itself, with the requests it got out.
        if (previous !is ApplyRunState.Running) {
            val run = historyRun(request, backend, ApplyOutcome.CANCELLED, 0, 0.0)
            scope.launch { backend.recordRun(run) }
        }
        keepAlive.saveMarker(null)
        keepAlive.release()
    }

    /** A token pasted or refreshed while armed is the one the burst sends. */
    fun updateToken(newToken: String) {
        if (newToken.isBlank() || newToken == token) return
        token = newToken
        if (isActive) current?.let { log(it.second, ApplyLogLevel.INFO, "The armed burst will use the new token.") }
    }

    fun dismissResult() {
        _state.update { if (it.runState is ApplyRunState.Finished) it.copy(runState = ApplyRunState.Idle) else it }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun clearLogs() = _logs.resetReplayCache()

    /** Reports a schedule that was lost because Android killed the process. */
    fun reportInterrupted(recordRun: suspend (ApplyHistoryRun) -> Unit) {
        if (isActive) return
        val marker = keepAlive.takeMarker() ?: return
        val message = "Android closed the app while a burst was armed, so it may not have been sent. " +
            "Check Status, then arm again for the next reset."
        _state.update { it.copy(resultTitle = "Armed Burst Interrupted", resultDetail = message) }
        _logs.tryEmit(ApplyArmLog(System.currentTimeMillis(), ApplyLogLevel.WARNING, message))
        scope.launch {
            recordRun(
                ApplyHistoryRun(
                    id = marker.armedAtMs,
                    startedAtMs = marker.armedAtMs,
                    profile = marker.profile,
                    outcome = ApplyOutcome.MISSED,
                    requestsSent = 0,
                    avgDriftMs = 0.0,
                    ntpOffsetMs = 0L,
                    burstCount = marker.burstCount,
                    burstIntervalMs = marker.burstIntervalMs
                )
            )
        }
    }

    private suspend fun runSchedule(runId: Int, request: ApplyArmRequest, backend: ApplyArmBackend): Unit = coroutineScope {
        val settings = request.settings
        val startedMonotonicMs = backend.monotonicMs()

        if (backend.needsClockSync()) {
            log(backend, ApplyLogLevel.INFO, "Auto-syncing NTP clock before arming...")
            val sync = backend.syncClock(settings.ntpServer).getOrElse {
                // Stop here: arming on an unconfirmed device clock is a decision only the user may take.
                val message = "NTP servers are unreachable. Choose \"Use Clock\" to accept the device clock, then arm again."
                log(backend, ApplyLogLevel.WARNING, "Nothing was armed. $message")
                publish(runId) {
                    it.copy(runState = ApplyRunState.Idle, ntpNeedsConfirm = true, resultTitle = "Not Armed", resultDetail = message)
                }
                finish(runId, "Mi Apply: not armed", message)
                return@coroutineScope
            }
            publish(runId) { it.copy(ntpSync = sync) }
            log(backend, ApplyLogLevel.SUCCESS, "NTP synced (${sync.serverUsed}): offset ${sync.offsetMs} ms.")
        }

        // The reset the user meant is the one ahead of the tap, however long the preparation takes.
        val tapBeijingMs = backend.beijingNowMs() - (backend.monotonicMs() - startedMonotonicMs)
        val skipMidnightMs = if (request.skipLastMidnight) lastRunMidnightMs else 0L
        val targetMidnightMs =
            TriggerPlanner.nextMidnightBeijingMs(TriggerPlanner.planningNowMs(tapBeijingMs, skipMidnightMs))

        val latency = request.latency ?: run {
            log(backend, ApplyLogLevel.INFO, "Measuring API latency before computing trigger...")
            backend.measureLatency(token, request.deviceId).getOrNull()?.also { measured ->
                publish(runId) { it.copy(latency = measured) }
                log(backend, ApplyLogLevel.SUCCESS, "Measured avg latency: ${measured.avgLatencyMs} ms (${measured.quality.name}).")
            }
        }

        val plan = TriggerPlanner.plan(
            nowBeijingMs = TriggerPlanner.planningNowMs(backend.beijingNowMs(), skipMidnightMs),
            profile = settings.timingProfile,
            avgLatencyMs = latency?.avgLatencyMs ?: 0L,
            customTimingsMs = settings.customTimingsMs
        )
        if (plan.midnightBeijingMs > targetMidnightMs) {
            missed(runId, request, backend, targetMidnightMs, "The 00:00 reset passed while preparing, so nothing was armed.")
            return@coroutineScope
        }

        val primaryMs = plan.primaryTriggerBeijingMs
        val whenText = "${FormatUtils.formatBeijingDay(primaryMs)}, " +
            FormatUtils.formatBeijingDisplay(primaryMs, settings.use12HourClock, settings.showMilliseconds)
        val armedDetail = "First shot at $whenText UTC+8 (${settings.burstCount} shots @ ${settings.burstIntervalMs} ms)."
        val isTomorrow = plan.midnightBeijingMs > TriggerPlanner.nextMidnightBeijingMs(backend.beijingNowMs())
        publish(runId) {
            it.copy(
                runState = ApplyRunState.Armed(primaryMs, plan.triggerMomentsBeijingMs, isTomorrow),
                plan = plan,
                resultTitle = "Burst Armed (${settings.timingProfile.displayName})",
                resultDetail = armedDetail
            )
        }
        log(
            backend,
            ApplyLogLevel.INFO,
            "Armed ${settings.timingProfile.displayName} profile for $whenText UTC+8 " +
                "(${plan.triggerMomentsBeijingMs.size} triggers × ${settings.burstCount} shots)."
        )
        val untilFirstMs = (primaryMs - backend.beijingNowMs()).coerceAtLeast(0L)
        keepAlive.saveMarker(
            ArmMarker(System.currentTimeMillis(), settings.timingProfile.name, settings.burstCount, settings.burstIntervalMs)
        )
        keepAlive.hold(
            "Mi Apply armed (${settings.timingProfile.displayName})",
            "First request $whenText Beijing time",
            untilFirstMs + HOLD_MARGIN_MS,
            System.currentTimeMillis() + untilFirstMs
        )

        // T-60s NTP clock re-sync, T-30s DNS pre-resolve, T-10s TLS pre-warm, then the T-2s precision window.
        var resynced = false
        var dnsWarmed = false
        var preWarmed = false
        while (true) {
            val nowMs = backend.beijingNowMs()
            // Never fire hours late (a suspended or frozen process): the quota of that day is gone.
            if (nowMs > plan.midnightBeijingMs + MISSED_TOLERANCE_MS) {
                val late = FormatUtils.formatDuration(nowMs - plan.midnightBeijingMs)
                missed(runId, request, backend, plan.midnightBeijingMs, "The phone woke $late after the 00:00 reset, so nothing was sent.")
                return@coroutineScope
            }
            val remainingMs = primaryMs - nowMs
            if (remainingMs <= PRECISION_WINDOW_MS) break
            if (!resynced && remainingMs <= 60_000L) {
                resynced = true
                launch {
                    backend.syncClock(settings.ntpServer).onSuccess { sync ->
                        publish(runId) { it.copy(ntpSync = sync) }
                        log(backend, ApplyLogLevel.INFO, "T-60s NTP re-sync: ${sync.offsetMs} ms (${sync.serverUsed}).")
                    }
                }
            }
            if (!dnsWarmed && remainingMs <= 30_000L) {
                dnsWarmed = true
                launch {
                    backend.resolveHost()
                    log(backend, ApplyLogLevel.INFO, "T-30s DNS pre-resolved for ${XiaomiCommunityClient.API_HOST}.")
                }
            }
            if (!preWarmed && remainingMs <= 10_000L) {
                preWarmed = true
                log(backend, ApplyLogLevel.INFO, "T-10s Pre-warming TLS connection to ${XiaomiCommunityClient.API_HOST}...")
                launch { backend.preWarm(token, request.deviceId) }
            }
            publish(runId) { it.copy(countdown = FormatUtils.formatCountdown(remainingMs, settings.showMilliseconds)) }
            delay(minOf(250L, remainingMs - PRECISION_WINDOW_MS).coerceAtLeast(50L))
        }

        val lateMs = backend.beijingNowMs() - primaryMs
        if (lateMs > 500L) log(backend, ApplyLogLevel.WARNING, "Woke ${lateMs} ms after the first trigger; sending now.")

        lastRunMidnightMs = plan.midnightBeijingMs
        val totalShots = plan.triggerMomentsBeijingMs.size * settings.burstCount
        val startedAtMs = System.currentTimeMillis()
        val runToken = token
        publish(runId) { it.copy(runState = ApplyRunState.Running(0, totalShots), countdown = "") }
        keepAlive.hold("Mi Apply: sending requests", "$totalShots requests around the 00:00 Beijing reset", BURST_HOLD_MS)
        log(backend, ApplyLogLevel.INFO, "Entering final precision window — firing $totalShots requests...")

        val summary = backend.burst(
            token = runToken,
            deviceId = request.deviceId,
            plan = plan,
            burstCount = settings.burstCount,
            burstIntervalMs = settings.burstIntervalMs,
            onProgress = { sent, total ->
                _state.update {
                    val running = it.runState as? ApplyRunState.Running
                    if (running == null || runId != generation) it
                    else it.copy(runState = ApplyRunState.Running(maxOf(sent, running.sent), total))
                }
            },
            onLog = { level, message -> log(backend, level, message) },
            onCancelled = { partial -> recordCancelledBurst(request, backend, partial, startedAtMs, runToken) }
        )

        val detail = "${summary.requestsSent} requests sent • Avg drift: ${String.format(Locale.US, "%.1f", summary.avgDriftMs)} ms"
        val title = when (summary.outcome) {
            ApplyOutcome.APPROVED -> "Unlock Permission Granted!"
            ApplyOutcome.QUOTA_REACHED -> "Daily Quota Reached"
            ApplyOutcome.BLOCKED -> "Account Blocked / Cooldown"
            ApplyOutcome.TOKEN_EXPIRED -> "Session Token Expired"
            ApplyOutcome.NO_RESPONSE -> "No Definitive Response"
            ApplyOutcome.CANCELLED -> "Schedule Cancelled"
            ApplyOutcome.MISSED -> "Missed Midnight"
        }
        publish(runId) {
            it.copy(
                runState = ApplyRunState.Finished(
                    outcome = summary.outcome,
                    validUntil = summary.validUntil,
                    retryAfter = summary.retryAfter,
                    requestsSent = summary.requestsSent,
                    avgDriftMs = summary.avgDriftMs,
                    badResponseCount = summary.badResponseCount
                ),
                resultTitle = title,
                resultDetail = detail,
                accountState = when (summary.outcome) {
                    ApplyOutcome.APPROVED -> AccountApplyState.Approved(summary.validUntil.ifBlank { "Active" })
                    ApplyOutcome.BLOCKED -> AccountApplyState.Blocked(summary.retryAfter.ifBlank { "Unknown" })
                    ApplyOutcome.TOKEN_EXPIRED -> AccountApplyState.TokenExpired
                    else -> null
                }
            )
        }
        backend.recordRun(
            historyRun(request, backend, summary.outcome, summary.requestsSent, summary.avgDriftMs, startedAtMs)
        )
        finish(runId, "Mi Apply: $title", detail)
    }

    private suspend fun missed(
        runId: Int,
        request: ApplyArmRequest,
        backend: ApplyArmBackend,
        midnightMs: Long,
        reason: String
    ) {
        if (runId != generation) return
        lastRunMidnightMs = midnightMs
        log(backend, ApplyLogLevel.ERROR, "Missed midnight: $reason")
        publish(runId) {
            it.copy(
                runState = ApplyRunState.Finished(ApplyOutcome.MISSED),
                countdown = "",
                resultTitle = "Missed Midnight",
                resultDetail = reason
            )
        }
        backend.recordRun(historyRun(request, backend, ApplyOutcome.MISSED, 0, 0.0))
        finish(runId, "Mi Apply missed midnight", reason)
    }

    private fun recordCancelledBurst(
        request: ApplyArmRequest,
        backend: ApplyArmBackend,
        partial: BurstRunSummary,
        startedAtMs: Long,
        runToken: String
    ) {
        log(backend, ApplyLogLevel.WARNING, "Burst cancelled after ${partial.requestsSent} requests.")
        val logsAtCancel = lastLogs()
        scope.launch {
            var outcome = partial.outcome
            var validUntil = partial.validUntil
            // A request that was already on its way may have been accepted: ask the server.
            if (partial.requestsSent > 0 && outcome != ApplyOutcome.APPROVED) {
                val status = backend.checkStatus(runToken, request.deviceId)
                if (status is AccountApplyState.Approved) {
                    outcome = ApplyOutcome.APPROVED
                    validUntil = status.until
                }
            }
            if (outcome == ApplyOutcome.APPROVED && runToken == token) {
                log(backend, ApplyLogLevel.SUCCESS, "A request sent before the cancel was APPROVED.")
                _state.update { it.copy(accountState = AccountApplyState.Approved(validUntil.ifBlank { "Active" })) }
            }
            backend.recordRun(
                historyRun(request, backend, outcome, partial.requestsSent, partial.avgDriftMs, startedAtMs)
                    .copy(logs = logsAtCancel)
            )
        }
    }

    private fun historyRun(
        request: ApplyArmRequest,
        backend: ApplyArmBackend,
        outcome: ApplyOutcome,
        requestsSent: Int,
        avgDriftMs: Double,
        startedAtMs: Long = System.currentTimeMillis()
    ) = ApplyHistoryRun(
        id = startedAtMs,
        startedAtMs = startedAtMs,
        profile = request.settings.timingProfile.name,
        outcome = outcome,
        requestsSent = requestsSent,
        avgDriftMs = avgDriftMs,
        ntpOffsetMs = backend.ntpOffsetMs(),
        burstCount = request.settings.burstCount,
        burstIntervalMs = request.settings.burstIntervalMs,
        logs = lastLogs()
    )

    private fun lastLogs(): List<ApplyLogEntry> = synchronized(runLogs) { runLogs.takeLast(120) }

    private fun publish(runId: Int, transform: (ApplyArmSnapshot) -> ApplyArmSnapshot) {
        _state.update { if (runId == generation) transform(it) else it }
    }

    private fun finish(runId: Int, resultTitle: String, resultDetail: String) {
        if (runId != generation) return
        keepAlive.saveMarker(null)
        keepAlive.release(resultTitle, resultDetail)
    }

    private fun log(backend: ApplyArmBackend, level: ApplyLogLevel, message: String) {
        val nowMs = backend.beijingNowMs()
        synchronized(runLogs) {
            runLogs.add(
                ApplyLogEntry(
                    id = (runLogs.lastOrNull()?.id ?: 0L) + 1L,
                    timestampMs = nowMs,
                    beijingFormatted = FormatUtils.formatBeijingClockMs(nowMs),
                    level = level,
                    message = message
                )
            )
            while (runLogs.size > MAX_RUN_LOGS) runLogs.removeAt(0)
        }
        _logs.tryEmit(ApplyArmLog(nowMs, level, message))
    }

    companion object {
        /** How long after 00:00 Beijing a late wake-up may still fire. */
        const val MISSED_TOLERANCE_MS = 5_000L
        private const val PRECISION_WINDOW_MS = 2_000L
        private const val PREPARE_HOLD_MS = 5 * 60_000L
        private const val BURST_HOLD_MS = 10 * 60_000L
        private const val HOLD_MARGIN_MS = 10 * 60_000L
        private const val MAX_RUN_LOGS = 300

        @Volatile
        private var instance: ApplyArmSession? = null

        fun get(context: Context): ApplyArmSession = instance ?: synchronized(this) {
            instance ?: ApplyArmSession(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                keepAlive = AndroidApplyKeepAlive(context.applicationContext)
            ).also { instance = it }
        }

        /** The session of this process, if one was created. */
        fun existing(): ApplyArmSession? = instance
    }
}

/** The real network, clock and history behind an armed schedule. Holds no reference to any screen. */
class LiveApplyArmBackend(
    private val ntpClock: NtpClock,
    private val latencyProbe: LatencyProbe,
    private val client: XiaomiCommunityClient,
    private val engine: BurstEngine,
    private val history: ApplyHistoryRepository
) : ApplyArmBackend {
    override fun beijingNowMs(): Long = ntpClock.beijingNowMs()

    override fun monotonicMs(): Long = SystemClock.elapsedRealtime()

    override fun needsClockSync(): Boolean =
        !ntpClock.isSynced() && ntpClock.syncState.value?.usedDeviceClockFallback != true

    override fun ntpOffsetMs(): Long = ntpClock.currentOffsetMs()

    override suspend fun syncClock(server: NtpServerOption): Result<NtpSyncResult> = ntpClock.sync(primary = server)

    override suspend fun measureLatency(token: String, deviceId: String): Result<LatencyResult> =
        latencyProbe.measure(token, deviceId)

    override suspend fun resolveHost() {
        withContext(Dispatchers.IO) { runCatching { InetAddress.getAllByName(XiaomiCommunityClient.API_HOST) } }
    }

    override suspend fun preWarm(token: String, deviceId: String) {
        client.preWarmConnection(token, deviceId)
    }

    override suspend fun checkStatus(token: String, deviceId: String): AccountApplyState =
        client.checkStatusTyped(token, deviceId).first

    override suspend fun burst(
        token: String,
        deviceId: String,
        plan: TriggerPlan,
        burstCount: Int,
        burstIntervalMs: Int,
        onProgress: (sent: Int, total: Int) -> Unit,
        onLog: (ApplyLogLevel, String) -> Unit,
        onCancelled: (BurstRunSummary) -> Unit
    ): BurstRunSummary = engine.executeBurst(
        token = token,
        deviceId = deviceId,
        triggerMomentsBeijingMs = plan.triggerMomentsBeijingMs,
        burstCount = burstCount,
        burstIntervalMs = burstIntervalMs,
        onProgress = onProgress,
        onLog = onLog,
        quotaResetBeijingMs = plan.midnightBeijingMs,
        onCancelled = onCancelled
    )

    override suspend fun recordRun(run: ApplyHistoryRun) = history.recordRun(run)
}
