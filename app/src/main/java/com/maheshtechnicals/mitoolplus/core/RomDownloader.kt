package com.maheshtechnicals.mitoolplus.core

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.maheshtechnicals.mitoolplus.universal.service.DownloadForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.BitSet
import java.util.concurrent.atomic.AtomicLong

enum class DlStatus { QUEUED, CONNECTING, DOWNLOADING, VERIFYING, PAUSED, DONE, FAILED }

data class DownloadTask(
    val id: String,
    val item: DlItem,
    val file: File,
    val status: DlStatus = DlStatus.QUEUED,
    val downloaded: Long = 0,
    val total: Long = 0,
    val speedBps: Long = 0,
    val connections: Int = 0,
    val verifyPercent: Int = 0,
    val error: String? = null,
    /** Result of a manual "Verify MD5": null = not run, true = matches, false = corrupted. */
    val verified: Boolean? = null
) {
    val fraction: Float get() = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else 0f
    val etaSeconds: Long get() = if (speedBps > 0 && total > downloaded) (total - downloaded) / speedBps else -1
    val isActive: Boolean get() = status == DlStatus.QUEUED || status == DlStatus.CONNECTING ||
        status == DlStatus.DOWNLOADING || status == DlStatus.VERIFYING
}

/**
 * Built-in download engine. It does what aria2c does, natively, with no external binary:
 *  - splits the file into 4 MB chunks and downloads [CONNECTIONS] chunks in parallel over
 *    separate HTTP range connections (work-queue, so fast connections take more chunks),
 *  - writes straight into a pre-allocated file (RandomAccessFile),
 *  - persists a chunk bitmap so a paused / killed / failed download resumes where it stopped,
 *  - retries each chunk with back-off, falls back to one stream if the server ignores ranges,
 *  - verifies the MD5 from the ROM feed at the end.
 */
object RomDownloader {
    const val CONNECTIONS = 16
    private const val CHUNK = 4L * 1024 * 1024
    private const val MAX_RETRIES = 6

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = HashMap<String, Job>()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    fun downloadDir(context: Context): File {
        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager())
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MiToolPlus")
        else File(context.getExternalFilesDir(null) ?: context.filesDir, "roms")
        dir.mkdirs()
        return dir
    }

    private fun update(id: String, block: (DownloadTask) -> DownloadTask) =
        _tasks.update { list -> list.map { if (it.id == id) block(it) else it } }

    fun start(context: Context, item: DlItem) {
        val app = context.applicationContext
        val id = item.id
        val existing = _tasks.value.firstOrNull { it.id == id }
        if (existing != null && (existing.isActive || existing.status == DlStatus.DONE)) return
        val file = itemFile(app, item)
        val task = DownloadTask(id, item, file)
        _tasks.update { list -> list.filter { it.id != id } + task }
        run(app, task)
    }

    fun resume(context: Context, id: String) {
        val t = _tasks.value.firstOrNull { it.id == id } ?: return
        if (t.isActive) return
        run(context.applicationContext, t)
    }

    fun pause(id: String) {
        jobs.remove(id)?.cancel()
        update(id) { if (it.isActive) it.copy(status = DlStatus.PAUSED, speedBps = 0) else it }
    }

    /** Stops the download and deletes the partial file. */
    fun cancel(context: Context, id: String) {
        jobs.remove(id)?.cancel()
        _tasks.value.firstOrNull { it.id == id }?.let {
            if (it.status != DlStatus.DONE) { it.file.delete(); stateFile(it.file).delete() }
        }
        _tasks.update { list -> list.filter { it.id != id } }
        DownloadForegroundService.refresh(context.applicationContext)
    }

    /** Deletes the file (and any partial data) from storage and removes the entry. */
    fun deleteFile(context: Context, id: String) {
        jobs.remove(id)?.cancel()
        _tasks.value.firstOrNull { it.id == id }?.let {
            it.file.delete(); stateFile(it.file).delete()
            if (it.item.subDir.isNotBlank()) it.file.parentFile?.delete() // only succeeds when empty
        }
        _tasks.update { list -> list.filter { it.id != id } }
        DownloadForegroundService.refresh(context.applicationContext)
    }

    /** Re-computes the MD5 of a finished download and compares it with the feed. Never deletes the file. */
    fun reverify(id: String) {
        val t = _tasks.value.firstOrNull { it.id == id } ?: return
        if (t.status != DlStatus.DONE || jobs[id]?.isActive == true) return
        jobs[id] = scope.launch {
            try {
                if (!t.file.exists()) throw IllegalStateException("File no longer exists")
                val ok = verify(t, t.file, deleteOnMismatch = false)
                update(id) { it.copy(status = DlStatus.DONE, verified = ok) }
            } catch (e: CancellationException) {
                update(id) { it.copy(status = DlStatus.DONE) }
                throw e
            } catch (e: Exception) {
                update(id) { it.copy(status = DlStatus.DONE, verified = false, error = e.message) }
            }
        }
    }

    /**
     * Brings back downloads from earlier sessions: complete files show as finished, interrupted ones
     * (with a .mtpart map) show as paused and can be resumed.
     */
    fun restore(context: Context, items: List<DlItem>) {
        val known = _tasks.value.map { it.id }.toSet()
        val found = ArrayList<DownloadTask>()
        for (rom in items) {
            if (rom.id in known) continue
            val file = itemFile(context, rom)
            if (!file.exists()) continue
            val part = stateFile(file)
            if (part.exists()) {
                val lines = runCatching { part.readText().lines() }.getOrDefault(emptyList())
                val total = lines.firstOrNull()?.substringBefore(':')?.toLongOrNull() ?: continue
                val done = BitSet()
                lines.getOrNull(1)?.split(',')?.filter { it.isNotBlank() }?.forEach { done.set(it.toInt()) }
                val n = ((total + CHUNK - 1) / CHUNK).toInt()
                found += DownloadTask(rom.id, rom, file, DlStatus.PAUSED, sizeOfDone(done, total, n), total)
            } else if (file.length() > 0) {
                found += DownloadTask(rom.id, rom, file, DlStatus.DONE, file.length(), file.length())
            }
        }
        if (found.isNotEmpty()) _tasks.update { list -> list + found.filter { f -> list.none { it.id == f.id } } }
    }

    /** Removes a finished entry from the list without deleting the file. */
    fun dismiss(id: String) = _tasks.update { list -> list.filter { it.id != id } }

    private fun itemFile(context: Context, item: DlItem): File {
        val base = downloadDir(context)
        val dir = if (item.subDir.isBlank()) base else File(base, item.subDir).also { it.mkdirs() }
        return File(dir, item.fileName)
    }

    private fun stateFile(f: File) = File(f.parentFile, f.name + ".mtpart")

    private fun run(app: Context, task: DownloadTask) {
        jobs.remove(task.id)?.cancel()
        update(task.id) { it.copy(status = DlStatus.CONNECTING, error = null) }
        DownloadForegroundService.refresh(app)
        jobs[task.id] = scope.launch {
            try {
                download(app, task)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                update(task.id) { it.copy(status = DlStatus.FAILED, speedBps = 0, error = e.message ?: "Download failed") }
            } finally {
                DownloadForegroundService.refresh(app)
            }
        }
    }

    private fun open(url: String, range: String? = null, referer: String? = null): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MiToolPlus")
            setRequestProperty("Accept-Encoding", "identity")
            if (range != null) setRequestProperty("Range", range)
            if (referer != null) setRequestProperty("Referer", referer)
        }

    private class Probe(val url: String, val total: Long, val ranges: Boolean)

    private fun probe(url: String, referer: String? = null): Probe {
        val conn = open(url, "bytes=0-0", referer)
        try {
            val code = conn.responseCode
            val finalUrl = conn.url.toString()
            return when (code) {
                206 -> {
                    val total = conn.getHeaderField("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull() ?: -1L
                    if (total <= 0) throw IllegalStateException("Server did not report file size")
                    Probe(finalUrl, total, true)
                }
                200 -> Probe(finalUrl, conn.contentLengthLong, false)
                else -> throw IllegalStateException("Server returned HTTP $code")
            }
        } finally { conn.disconnect() }
    }

    private suspend fun download(app: Context, task: DownloadTask) {
        val id = task.id
        val p = withContext(Dispatchers.IO) { probe(task.item.link, task.item.referer) }
        val total = p.total
        val file = task.file
        val stateFile = stateFile(file)

        if (total > 0) {
            val dir = file.parentFile!!
            val have = if (file.exists()) file.length() else 0L
            val free = StatFs(dir.path).availableBytes
            if (free + have < total) {
                throw IllegalStateException("Not enough storage: need ${formatSize(total)}, only ${formatSize(free)} free")
            }
        }

        val chunkCount = if (total > 0) ((total + CHUNK - 1) / CHUNK).toInt() else 1
        val done = BitSet(chunkCount)
        if (p.ranges && file.exists() && file.length() == total && stateFile.exists()) {
            runCatching {
                val raw = stateFile.readText().lines()
                if (raw.firstOrNull() == "$total:${task.item.id}") {
                    raw.getOrNull(1)?.split(',')?.filter { it.isNotBlank() }?.forEach { done.set(it.toInt()) }
                }
            }
        }
        if (done.cardinality() == 0 && file.exists() && !(p.ranges && file.length() == total)) file.delete()

        val progress = AtomicLong(sizeOfDone(done, total, chunkCount))
        update(id) { it.copy(status = DlStatus.DOWNLOADING, total = total, downloaded = progress.get(), connections = if (p.ranges) CONNECTIONS else 1) }

        val raf = RandomAccessFile(file, "rw")
        try {
            if (p.ranges && raf.length() != total) raf.setLength(total)
            coroutineScope {
                val ticker = launch { reportLoop(id, progress, done, stateFile, total, task.item.id) }
                try {
                    if (p.ranges) downloadChunks(p.url, raf, done, chunkCount, total, progress, id, task.item.referer)
                    else downloadSingle(p.url, raf, progress, task.item.referer)
                } finally { ticker.cancel() }
            }
        } finally {
            runCatching { raf.close() }
        }
        persist(stateFile, done, total, task.item.id)

        if (total > 0 && file.length() != total) throw IllegalStateException("Downloaded size does not match the server size")
        val checked = verify(task, file) && hasChecksum(task.item)
        stateFile.delete()
        update(id) { it.copy(status = DlStatus.DONE, downloaded = it.total, speedBps = 0, verified = if (checked) true else null) }
    }

    private fun sizeOfDone(done: BitSet, total: Long, n: Int): Long {
        var sum = 0L
        var i = done.nextSetBit(0)
        while (i >= 0 && i < n) {
            sum += minOf(CHUNK, total - i * CHUNK)
            i = done.nextSetBit(i + 1)
        }
        return sum
    }

    private suspend fun reportLoop(id: String, progress: AtomicLong, done: BitSet, stateFile: File, total: Long, romId: String) {
        var last = progress.get()
        var lastTime = System.nanoTime()
        var smooth = 0.0
        var ticks = 0
        while (true) {
            delay(500)
            val now = System.nanoTime()
            val cur = progress.get()
            val inst = (cur - last) / ((now - lastTime) / 1e9)
            smooth = if (smooth == 0.0) inst else smooth * 0.7 + inst * 0.3
            last = cur; lastTime = now
            update(id) { it.copy(downloaded = cur, speedBps = smooth.toLong()) }
            DownloadForegroundService.refresh(null)
            if (++ticks % 4 == 0) persist(stateFile, done, total, romId)
        }
    }

    private fun persist(stateFile: File, done: BitSet, total: Long, romId: String) {
        if (total <= 0) return
        val sb = StringBuilder("$total:$romId\n")
        synchronized(done) {
            var i = done.nextSetBit(0)
            while (i >= 0) { sb.append(i).append(','); i = done.nextSetBit(i + 1) }
        }
        runCatching { stateFile.writeText(sb.toString()) }
    }

    private suspend fun downloadChunks(
        url: String, raf: RandomAccessFile, done: BitSet, chunkCount: Int,
        total: Long, progress: AtomicLong, id: String, referer: String?
    ) = coroutineScope {
        val queue = Channel<Int>(Channel.UNLIMITED)
        for (i in 0 until chunkCount) if (!synchronized(done) { done.get(i) }) queue.trySend(i)
        queue.close()
        val workers = minOf(CONNECTIONS, chunkCount)
        val buffers = List(workers) { ByteArray(256 * 1024) }
        val jobs = (0 until workers).map { w ->
            launch(Dispatchers.IO) {
                for (idx in queue) {
                    val start = idx * CHUNK
                    val end = minOf(start + CHUNK, total) - 1
                    var attempt = 0
                    while (true) {
                        ensureActive()
                        var counted = 0L
                        try {
                            val conn = open(url, "bytes=$start-$end", referer)
                            try {
                                if (conn.responseCode != 206) throw IllegalStateException("HTTP ${conn.responseCode}")
                                var pos = start
                                conn.inputStream.use { input ->
                                    while (true) {
                                        ensureActive()
                                        val n = input.read(buffers[w])
                                        if (n < 0) break
                                        synchronized(raf) { raf.seek(pos); raf.write(buffers[w], 0, n) }
                                        pos += n; counted += n
                                        progress.addAndGet(n.toLong())
                                    }
                                }
                                if (pos != end + 1) throw IllegalStateException("Short chunk")
                            } finally { conn.disconnect() }
                            synchronized(done) { done.set(idx) }
                            break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            progress.addAndGet(-counted)
                            if (++attempt >= MAX_RETRIES) throw IllegalStateException("Connection failed: ${e.message}")
                            delay(500L * attempt)
                        }
                    }
                }
            }
        }
        jobs.forEach { it.join() }
    }

    private suspend fun downloadSingle(url: String, raf: RandomAccessFile, progress: AtomicLong, referer: String?) = withContext(Dispatchers.IO) {
        raf.setLength(0); progress.set(0)
        val conn = open(url, null, referer)
        try {
            if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
            val buf = ByteArray(256 * 1024)
            conn.inputStream.use { input ->
                while (true) {
                    ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    raf.write(buf, 0, n)
                    progress.addAndGet(n.toLong())
                }
            }
        } finally { conn.disconnect() }
    }

    /** Size of a remote file in bytes, or 0 if the server does not say. Used for catalogs without sizes (TWRP). */
    suspend fun headSize(item: DlItem): Long = withContext(Dispatchers.IO) {
        runCatching {
            val c = open(item.link, null, item.referer).apply { requestMethod = "HEAD" }
            try { if (c.responseCode in 200..299) c.contentLengthLong.coerceAtLeast(0) else 0L } finally { c.disconnect() }
        }.getOrDefault(0L)
    }

    /** True when the file has a checksum (MD5 or SHA-256) we can verify against. */
    fun hasChecksum(item: DlItem) = item.md5.length == 32 || item.sha256.length == 64

    private suspend fun verify(task: DownloadTask, file: File, deleteOnMismatch: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val useSha = task.item.sha256.length == 64
        val expected = if (useSha) task.item.sha256.lowercase() else task.item.md5.lowercase()
        if (!useSha && expected.length != 32) return@withContext true
        val label = if (useSha) "SHA-256" else "MD5"
        update(task.id) { it.copy(status = DlStatus.VERIFYING, verifyPercent = 0, speedBps = 0) }
        val md = MessageDigest.getInstance(if (useSha) "SHA-256" else "MD5")
        val size = file.length().coerceAtLeast(1)
        var read = 0L
        var lastPct = -1
        file.inputStream().buffered(1 shl 20).use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n); read += n
                val pct = (read * 100 / size).toInt()
                if (pct != lastPct) { lastPct = pct; update(task.id) { it.copy(verifyPercent = pct) } }
            }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        if (actual != expected) {
            if (!deleteOnMismatch) return@withContext false
            file.delete(); stateFile(file).delete()
            throw IllegalStateException("$label mismatch - the file was corrupted. Please download again.")
        }
        true
    }
}
