package com.maheshtechnicals.mitoolplus.data.repository

import android.content.Context
import com.maheshtechnicals.mitoolplus.data.model.ApplyHistoryRun
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogEntry
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogLevel
import com.maheshtechnicals.mitoolplus.data.model.ApplyOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persists the last 50 Mi Apply run summaries and their execution logs to internal storage.
 */
class ApplyHistoryRepository(context: Context) {

    companion object {
        private const val MAX_RUNS = 50
        private const val MAX_LOGS_PER_RUN = 300
    }

    private val historyFile = File(context.filesDir, "mi_apply_history.json")
    private val _runs = MutableStateFlow<List<ApplyHistoryRun>>(emptyList())
    val runs: StateFlow<List<ApplyHistoryRun>> = _runs.asStateFlow()

    suspend fun load() = withContext(Dispatchers.IO) {
        if (!historyFile.exists()) return@withContext
        runCatching {
            val arr = JSONArray(historyFile.readText(Charsets.UTF_8))
            val parsed = mutableListOf<ApplyHistoryRun>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val logsArr = obj.optJSONArray("logs") ?: JSONArray()
                val logs = mutableListOf<ApplyLogEntry>()
                for (j in 0 until logsArr.length()) {
                    val lObj = logsArr.optJSONObject(j) ?: continue
                    logs.add(
                        ApplyLogEntry(
                            id = lObj.optLong("id", j.toLong()),
                            timestampMs = lObj.optLong("ts"),
                            beijingFormatted = lObj.optString("fmt"),
                            level = runCatching { ApplyLogLevel.valueOf(lObj.optString("lvl")) }
                                .getOrDefault(ApplyLogLevel.INFO),
                            message = lObj.optString("msg")
                        )
                    )
                }
                parsed.add(
                    ApplyHistoryRun(
                        id = obj.optLong("id"),
                        startedAtMs = obj.optLong("startedAtMs"),
                        profile = obj.optString("profile"),
                        outcome = runCatching { ApplyOutcome.valueOf(obj.optString("outcome")) }
                            .getOrDefault(ApplyOutcome.NO_RESPONSE),
                        requestsSent = obj.optInt("requestsSent"),
                        avgDriftMs = obj.optDouble("avgDriftMs", 0.0),
                        ntpOffsetMs = obj.optLong("ntpOffsetMs"),
                        burstCount = obj.optInt("burstCount"),
                        burstIntervalMs = obj.optInt("burstIntervalMs"),
                        logs = logs
                    )
                )
            }
            _runs.value = parsed.sortedByDescending { it.startedAtMs }
        }
    }

    suspend fun recordRun(run: ApplyHistoryRun) = withContext(Dispatchers.IO) {
        val updated = (listOf(run) + _runs.value).take(MAX_RUNS)
        _runs.value = updated
        persist(updated)
    }

    suspend fun deleteRun(runId: Long) = withContext(Dispatchers.IO) {
        val updated = _runs.value.filterNot { it.id == runId }
        _runs.value = updated
        persist(updated)
    }

    suspend fun restoreRun(run: ApplyHistoryRun) = withContext(Dispatchers.IO) {
        val updated = (listOf(run) + _runs.value.filterNot { it.id == run.id })
            .sortedByDescending { it.startedAtMs }
            .take(MAX_RUNS)
        _runs.value = updated
        persist(updated)
    }

    private fun persist(items: List<ApplyHistoryRun>) {
        runCatching {
            val arr = JSONArray()
            items.forEach { run ->
                val obj = JSONObject().apply {
                    put("id", run.id)
                    put("startedAtMs", run.startedAtMs)
                    put("profile", run.profile)
                    put("outcome", run.outcome.name)
                    put("requestsSent", run.requestsSent)
                    put("avgDriftMs", run.avgDriftMs)
                    put("ntpOffsetMs", run.ntpOffsetMs)
                    put("burstCount", run.burstCount)
                    put("burstIntervalMs", run.burstIntervalMs)
                    val logsArr = JSONArray()
                    run.logs.takeLast(MAX_LOGS_PER_RUN).forEach { log ->
                        logsArr.put(
                            JSONObject().apply {
                                put("id", log.id)
                                put("ts", log.timestampMs)
                                put("fmt", log.beijingFormatted)
                                put("lvl", log.level.name)
                                put("msg", log.message)
                            }
                        )
                    }
                    put("logs", logsArr)
                }
                arr.put(obj)
            }
            historyFile.writeText(arr.toString(), Charsets.UTF_8)
        }
    }
}
