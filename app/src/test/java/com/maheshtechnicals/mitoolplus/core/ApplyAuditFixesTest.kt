package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.core.timing.ApplyArmBackend
import com.maheshtechnicals.mitoolplus.core.timing.ApplyArmRequest
import com.maheshtechnicals.mitoolplus.core.timing.ApplyArmSession
import com.maheshtechnicals.mitoolplus.core.timing.ApplyExecutor
import com.maheshtechnicals.mitoolplus.core.timing.ApplyKeepAlive
import com.maheshtechnicals.mitoolplus.core.timing.ArmMarker
import com.maheshtechnicals.mitoolplus.core.timing.BurstEngine
import com.maheshtechnicals.mitoolplus.core.timing.BurstRunSummary
import com.maheshtechnicals.mitoolplus.core.timing.ClockProvider
import com.maheshtechnicals.mitoolplus.core.timing.NtpClock
import com.maheshtechnicals.mitoolplus.core.timing.TriggerPlanner
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.ApplyHistoryRun
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogLevel
import com.maheshtechnicals.mitoolplus.data.model.ApplyOutcome
import com.maheshtechnicals.mitoolplus.data.model.ApplyRunState
import com.maheshtechnicals.mitoolplus.data.model.LatencyQuality
import com.maheshtechnicals.mitoolplus.data.model.LatencyResult
import com.maheshtechnicals.mitoolplus.data.model.MiApplySettings
import com.maheshtechnicals.mitoolplus.data.model.MiAssistantDeviceInfo
import com.maheshtechnicals.mitoolplus.data.model.NtpServerOption
import com.maheshtechnicals.mitoolplus.data.model.NtpSyncResult
import com.maheshtechnicals.mitoolplus.data.model.TimingProfile
import com.maheshtechnicals.mitoolplus.data.model.TriggerPlan
import com.maheshtechnicals.mitoolplus.data.repository.ApplyHistoryRepository
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplyAuditFixesTest {

    private val engine = BurstEngine(
        NtpClock(clock = object : ClockProvider {
            override fun currentTimeMillis(): Long = System.currentTimeMillis()
            override fun elapsedRealtimeNanos(): Long = System.nanoTime()
        }),
        XiaomiCommunityClient()
    )

    private fun executor(
        status: AccountApplyState = AccountApplyState.Unknown("no status"),
        reply: (call: Int) -> ApplyParseResult
    ) = object : ApplyExecutor {
        private val calls = AtomicInteger()
        override fun sendApply(): Pair<ApplyParseResult, RawApiCallResult> =
            reply(calls.incrementAndGet()) to RawApiCallResult(200, "{}", 1L)

        override suspend fun checkStatus(): AccountApplyState = status
    }

    private suspend fun burst(
        executor: ApplyExecutor,
        moments: List<Long> = listOf(System.currentTimeMillis()),
        count: Int = 3,
        intervalMs: Int = 20,
        quotaResetMs: Long = 0L,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        onCancelled: (BurstRunSummary) -> Unit = {}
    ) = engine.executeBurst(
        token = "tok",
        deviceId = "dev",
        triggerMomentsBeijingMs = moments,
        burstCount = count,
        burstIntervalMs = intervalMs,
        onProgress = { _, _ -> },
        onLog = { _, _ -> },
        executorOverride = executor,
        dispatcherOverride = dispatcher,
        beijingNowProvider = { System.currentTimeMillis() },
        quotaResetBeijingMs = quotaResetMs,
        onCancelled = onCancelled
    )

    @Test
    fun quotaReplyBeforeTheResetDoesNotStopTheBurst() = runBlocking {
        val summary = burst(
            executor { call ->
                if (call == 1) ApplyParseResult.QuotaReached("today") else ApplyParseResult.Approved("2027-01-01")
            },
            quotaResetMs = System.currentTimeMillis() + 60_000L
        )
        assertEquals(ApplyOutcome.APPROVED, summary.outcome)
    }

    @Test
    fun onlyStaleQuotaRepliesStillReportQuotaAfterSendingEveryShot() = runBlocking {
        val summary = burst(
            executor { ApplyParseResult.QuotaReached("tomorrow") },
            intervalMs = 10,
            quotaResetMs = System.currentTimeMillis() + 60_000L
        )
        assertEquals(ApplyOutcome.QUOTA_REACHED, summary.outcome)
        assertEquals("tomorrow", summary.retryAfter)
        assertEquals(3, summary.requestsSent)
    }

    @Test
    fun quotaReplyAfterTheResetStopsTheBurst() = runBlocking {
        val summary = burst(executor { ApplyParseResult.QuotaReached("tomorrow") }, count = 20, intervalMs = 50)
        assertEquals(ApplyOutcome.QUOTA_REACHED, summary.outcome)
        assertTrue(summary.requestsSent < 20)
    }

    @Test
    fun approvalFromARequestInFlightBeatsAnEarlierRefusal() = runBlocking {
        val summary = burst(
            executor { call ->
                if (call == 1) {
                    Thread.sleep(150)
                    ApplyParseResult.Approved("2027-01-01")
                } else {
                    ApplyParseResult.Blocked("later")
                }
            },
            count = 2,
            dispatcher = Dispatchers.IO
        )
        assertEquals(ApplyOutcome.APPROVED, summary.outcome)
        assertEquals("2027-01-01", summary.validUntil)
    }

    @Test
    fun overlappingMomentsAreInterleavedInTimeOrder() {
        val schedule = BurstEngine.buildShotSchedule(listOf(1_000L, 1_100L), burstCount = 3, burstIntervalMs = 100)
        assertEquals(listOf(1_000L, 1_100L, 1_100L, 1_200L, 1_200L, 1_300L), schedule.map { it.atBeijingMs })
        assertEquals(listOf(0, 0, 1, 0, 1, 1), schedule.map { it.momentIndex })
    }

    @Test
    fun cancelledBurstReportsWhatWasSent() = runBlocking {
        var partial: BurstRunSummary? = null
        val job = launch {
            burst(executor { ApplyParseResult.Rejected }, count = 50, intervalMs = 50, onCancelled = { partial = it })
        }
        delay(250)
        job.cancel()
        job.join()
        val summary = partial!!
        assertTrue(summary.requestsSent in 1..49)
        assertEquals(ApplyOutcome.CANCELLED, summary.outcome)
    }

    @Test
    fun armForTomorrowNeverRepeatsOrSkipsAReset() {
        val midnight = TriggerPlanner.nextMidnightBeijingMs(1_700_000_000_000L)
        val day = 86_400_000L
        fun planned(now: Long) = TriggerPlanner.plan(
            TriggerPlanner.planningNowMs(now, midnight), TimingProfile.AUTO, 200L, emptyList()
        ).midnightBeijingMs
        assertEquals(midnight + day, planned(midnight + 5_000L))
        assertEquals(midnight + day, planned(midnight - 5_000L))
    }

    @Test
    fun displayOnlySettingsDoNotChangeTheSchedule() {
        val settings = MiApplySettings()
        assertFalse(settings.changesScheduleComparedTo(settings.copy(use12HourClock = false, keepScreenOn = false)))
        assertTrue(settings.changesScheduleComparedTo(settings.copy(burstCount = 5)))
        assertTrue(settings.changesScheduleComparedTo(settings.copy(timingProfile = TimingProfile.ASIA)))
    }

    // ---- Armed session ----

    private val midnight = TriggerPlanner.nextMidnightBeijingMs(1_700_000_000_000L)

    private class FakeKeepAlive : ApplyKeepAlive {
        var held = false
        var marker: ArmMarker? = null
        var result: String? = null
        override fun hold(title: String, detail: String, holdForMs: Long, countdownToWallClockMs: Long?) {
            held = true
        }

        override fun release(resultTitle: String?, resultDetail: String) {
            held = false
            result = resultTitle
        }

        override fun saveMarker(marker: ArmMarker?) {
            this.marker = marker
        }

        override fun takeMarker(): ArmMarker? = marker.also { marker = null }
    }

    private class FakeBackend(@Volatile var now: Long) : ApplyArmBackend {
        val history: MutableList<ApplyHistoryRun> = Collections.synchronizedList(mutableListOf())
        var needsSync = false
        var syncFails = false
        var onMeasure: () -> Unit = {}
        var burstToken: String? = null
        val burstStarted = CompletableDeferred<Unit>()

        override fun beijingNowMs(): Long = now
        override fun monotonicMs(): Long = now
        override fun needsClockSync(): Boolean = needsSync
        override fun ntpOffsetMs(): Long = 0L
        override suspend fun syncClock(server: NtpServerOption): Result<NtpSyncResult> =
            if (syncFails) Result.failure(IllegalStateException("offline"))
            else Result.success(NtpSyncResult(0L, 1L, server.host, 0L, now))

        override suspend fun measureLatency(token: String, deviceId: String): Result<LatencyResult> {
            onMeasure()
            return Result.success(LatencyResult(100L, 100L, 100L, LatencyQuality.GREAT, now))
        }

        override suspend fun resolveHost() = Unit
        override suspend fun preWarm(token: String, deviceId: String) = Unit
        override suspend fun checkStatus(token: String, deviceId: String): AccountApplyState =
            AccountApplyState.ReadyToApply

        override suspend fun burst(
            token: String,
            deviceId: String,
            plan: TriggerPlan,
            burstCount: Int,
            burstIntervalMs: Int,
            onProgress: (sent: Int, total: Int) -> Unit,
            onLog: (ApplyLogLevel, String) -> Unit,
            onCancelled: (BurstRunSummary) -> Unit
        ): BurstRunSummary {
            burstToken = token
            onProgress(7, burstCount)
            burstStarted.complete(Unit)
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                onCancelled(BurstRunSummary(ApplyOutcome.CANCELLED, requestsSent = 7, avgDriftMs = 2.0, badResponseCount = 0, records = emptyList()))
                throw e
            }
        }

        override suspend fun recordRun(run: ApplyHistoryRun) {
            history.add(run)
        }
    }

    private fun request(skip: Boolean = false) =
        ApplyArmRequest(token = "token-one", deviceId = "dev", settings = MiApplySettings(), skipLastMidnight = skip)

    private suspend fun ApplyArmSession.awaitRunState(match: (ApplyRunState) -> Boolean) =
        withTimeout(5_000L) { state.first { match(it.runState) } }

    @Test
    fun wakingLongAfterMidnightAbortsInsteadOfFiringLate() = runBlocking {
        val keepAlive = FakeKeepAlive()
        val backend = FakeBackend(midnight - 3_600_000L)
        val session = ApplyArmSession(this, keepAlive)
        session.arm(request(), backend)
        session.awaitRunState { it is ApplyRunState.Armed }
        assertTrue(keepAlive.held)
        assertNotNull(keepAlive.marker)

        backend.now = midnight + 3_600_000L
        val done = session.awaitRunState { it is ApplyRunState.Finished }
        assertEquals(ApplyOutcome.MISSED, (done.runState as ApplyRunState.Finished).outcome)
        delay(50)
        assertNull(backend.burstToken)
        assertEquals(ApplyOutcome.MISSED, backend.history.single().outcome)
        assertFalse(keepAlive.held)
        assertNull(keepAlive.marker)
    }

    @Test
    fun midnightPassingDuringPreparationIsReportedNotMovedToTheNextDay() = runBlocking {
        val backend = FakeBackend(midnight - 3_000L)
        backend.onMeasure = { backend.now = midnight + 1_000L }
        val session = ApplyArmSession(this, FakeKeepAlive())
        session.arm(request(), backend)
        val done = session.awaitRunState { it is ApplyRunState.Finished }
        assertEquals(ApplyOutcome.MISSED, (done.runState as ApplyRunState.Finished).outcome)
    }

    @Test
    fun unreachableNtpArmsNothingAndAsksForConfirmation() = runBlocking {
        val keepAlive = FakeKeepAlive()
        val backend = FakeBackend(midnight - 3_600_000L).apply {
            needsSync = true
            syncFails = true
        }
        val session = ApplyArmSession(this, keepAlive)
        session.arm(request(), backend)
        val state = withTimeout(5_000L) { session.state.first { it.ntpNeedsConfirm } }
        assertEquals(ApplyRunState.Idle, state.runState)
        assertFalse(keepAlive.held)
    }

    @Test
    fun cancelWhileArmedRecordsItAndDropsTheService() = runBlocking {
        val keepAlive = FakeKeepAlive()
        val backend = FakeBackend(midnight - 3_600_000L)
        val session = ApplyArmSession(this, keepAlive)
        session.arm(request(), backend)
        session.awaitRunState { it is ApplyRunState.Armed }
        session.cancel()
        assertEquals(ApplyRunState.Idle, session.state.value.runState)
        assertFalse(keepAlive.held)
        assertNull(keepAlive.marker)
        delay(50)
        assertEquals(ApplyOutcome.CANCELLED, backend.history.single().outcome)
    }

    @Test
    fun cancelledRunningBurstKeepsItsRequestCountAndUsesTheLatestToken() = runBlocking {
        val backend = FakeBackend(midnight - 3_600_000L)
        val session = ApplyArmSession(this, FakeKeepAlive())
        session.arm(request(), backend)
        session.awaitRunState { it is ApplyRunState.Armed }
        session.updateToken("token-two")
        backend.now = midnight - 1_000L
        withTimeout(5_000L) { backend.burstStarted.await() }
        assertEquals("token-two", backend.burstToken)
        assertEquals(7, (session.state.value.runState as ApplyRunState.Running).sent)

        session.cancel()
        withTimeout(5_000L) { while (backend.history.isEmpty()) delay(10) }
        delay(50)
        assertEquals(7, backend.history.single().requestsSent)
        assertEquals(ApplyRunState.Idle, session.state.value.runState)
    }

    @Test
    fun aLostScheduleIsReportedOnTheNextStart() = runBlocking {
        val keepAlive = FakeKeepAlive().apply { marker = ArmMarker(5L, "AUTO", 20, 100) }
        val recorded = mutableListOf<ApplyHistoryRun>()
        val session = ApplyArmSession(this, keepAlive)
        session.reportInterrupted { recorded.add(it) }
        delay(50)
        assertEquals(ApplyOutcome.MISSED, recorded.single().outcome)
        assertTrue(session.state.value.resultTitle.isNotBlank())
        assertNull(keepAlive.marker)
    }

    // ---- History, formatting, Mi Assistant helpers ----

    private fun run(id: Long) = ApplyHistoryRun(id, id, "AUTO", ApplyOutcome.NO_RESPONSE, 1, 0.0, 0L, 1, 100)

    @Test
    fun concurrentHistoryWritesAreAllKeptAndReloaded() = runBlocking {
        val dir = Files.createTempDirectory("apply-history").toFile()
        try {
            val file = File(dir, "history.json")
            val repo = ApplyHistoryRepository(file)
            (1L..20L).map { id -> async(Dispatchers.Default) { repo.recordRun(run(id)) } }.awaitAll()
            val reloaded = ApplyHistoryRepository(file)
            reloaded.load()
            assertEquals((1L..20L).toSet(), reloaded.runs.value.map { it.id }.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun unreadableHistoryIsKeptAsideNotOverwritten() = runBlocking {
        val dir = Files.createTempDirectory("apply-history").toFile()
        try {
            val file = File(dir, "history.json").apply { writeText("[{\"id\":1,") }
            ApplyHistoryRepository(file).recordRun(run(2L))
            assertEquals("[{\"id\":1,", File(dir, "history.json.corrupt").readText())
            assertTrue(file.readText().contains("\"id\":2"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun localMidnightZoneNameFollowsDaylightSaving() {
        val newYork = ZoneId.of("America/New_York")
        val july = ZonedDateTime.of(2026, 7, 2, 0, 0, 0, 0, FormatUtils.BEIJING_ZONE).toInstant().toEpochMilli()
        val summer = FormatUtils.formatBeijingMidnightInLocal(july, true, newYork)
        assertFalse(summer, summer.contains("EST"))
        val utc = FormatUtils.formatBeijingMidnightInLocal(july, true, ZoneOffset.UTC)
        assertFalse(utc, utc.contains("(Z)"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun assistantInfoWithoutAVersionIsRejected() {
        MiAssistantClient.requireUsableInfo(MiAssistantDeviceInfo(isLoaded = true, device = "fuxi"))
    }

    @Test
    fun romFromAPipeIsBufferedCompletelyOrFails() = runBlocking {
        val dir = Files.createTempDirectory("sideload-buffer").toFile()
        try {
            val data = ByteArray(3_000_000) { it.toByte() }
            val target = File(dir, "rom.zip")
            MiAssistantClient.copyToFile({ ByteArrayInputStream(data) }, target, expectedBytes = -1L)
            assertArrayEquals(data, target.readBytes())
            val truncated = runCatching {
                MiAssistantClient.copyToFile({ ByteArrayInputStream(data) }, target, expectedBytes = data.size + 1L)
            }
            assertTrue(truncated.isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }
}
