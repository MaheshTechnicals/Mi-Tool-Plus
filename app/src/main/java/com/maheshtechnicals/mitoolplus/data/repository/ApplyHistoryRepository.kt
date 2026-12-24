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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Persists the last 50 Mi Apply run summaries and their execution logs to internal storage.
 */
class ApplyHistoryRepository internal constructor(private val historyFile: File) {

    companion object {
        private const val MAX_RUNS = 50
        private const val MAX_LOGS_PER_RUN = 300

        @Volatile
        private var instance: ApplyHistoryRepository? = null

        /** One per process: the armed burst service and the screens must see the same list. */
        fun get(context: Context): ApplyHistoryRepository = instance ?: synchronized(this) {
            instance ?: ApplyHistoryRepository(File(context.applicationContext.filesDir, "mi_apply_history.json"))
                .also { instance = it }
        }
    }

    private val mutex = Mutex()
    private var loaded = false
    private val _runs = MutableStateFlow<List<ApplyHistoryRun>>(emptyList())
    val runs: StateFlow<List<ApplyHistoryRun>> = _runs.asStateFlow()

    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock { loadIfNeeded() }
    }

    private fun loadIfNeeded() {
        if (loaded) return
        loaded = true
        if (!historyFile.exists()) return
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
        }.onFailure {
            // Keep the unreadable file aside instead of overwriting it with the next run.
            historyFile.renameTo(File(historyFile.parentFile, historyFile.name + ".corrupt"))
        }
    }

    suspend fun recordRun(run: ApplyHistoryRun) = update { listOf(run) + it }

    suspend fun deleteRun(runId: Long) = update { runs -> runs.filterNot { it.id == runId } }

    suspend fun restoreRun(run: ApplyHistoryRun) = update { runs ->
        (listOf(run) + runs.filterNot { it.id == run.id }).sortedByDescending { it.startedAtMs }
    }

    /** Read, change and write as one step, so two concurrent changes cannot lose each other. */
    private suspend fun update(transform: (List<ApplyHistoryRun>) -> List<ApplyHistoryRun>): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            loadIfNeeded()
            val updated = transform(_runs.value).take(MAX_RUNS)
            _runs.value = updated
            persist(updated)
        }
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
            // Write beside the file and rename over it: a killed process leaves the old history intact.
            val temp = File(historyFile.parentFile, historyFile.name + ".tmp")
            FileOutputStream(temp).use { out ->
                out.write(arr.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(
                temp.toPath(),
                historyFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }
}
