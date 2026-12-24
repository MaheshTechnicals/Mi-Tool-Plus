package com.maheshtechnicals.mitoolplus.core

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.core.content.edit
import com.maheshtechnicals.mitoolplus.universal.service.DownloadForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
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
    /**
     * The single rule every screen and consumer (installer, ROM hand-off) uses: only a finished file whose
     * available checksum was actually verified against the current bytes may be installed or flashed.
     * Items without any published checksum are usable but are never labelled "verified".
     */
    val usable: Boolean get() = status == DlStatus.DONE && verified != false &&
        (verified == true || !RomDownloader.hasChecksum(item))
    val needsVerification: Boolean get() = status == DlStatus.DONE && verified == null && RomDownloader.hasChecksum(item)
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
    private val jobsLock = Any()
    private val jobs = HashMap<String, Job>()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    fun downloadDir(context: Context): File {
        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager())
            publicDir()
        else privateDir(context)
        dir.mkdirs()
        return dir
    }

    private fun publicDir() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MiToolPlus")

    private fun privateDir(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, "roms")

    /**
     * Every folder a download may be in, the current one first: granting (or revoking) "All files access" changes
     * where new downloads go, and the earlier ones must stay visible.
     */
    private fun downloadRoots(context: Context): List<File> = listOfNotNull(
        downloadDir(context),
        privateDir(context),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) publicDir() else null
    ).distinct()

    private const val PREFS = "downloads"
    private const val KEY_DISMISSED = "dismissed_ids"

    /** Ids the user removed from the list while keeping the file; restore() leaves them out. */
    private fun setDismissed(context: Context, change: (Set<String>) -> Set<String>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = prefs.getStringSet(KEY_DISMISSED, null).orEmpty()
        val new = change(old)
        if (new != old) prefs.edit { putStringSet(KEY_DISMISSED, new) }
    }

    private fun dismissedIds(context: Context): Set<String> =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_DISMISSED, null).orEmpty()

    private fun update(id: String, block: (DownloadTask) -> DownloadTask) =
        _tasks.update { list -> list.map { if (it.id == id) block(it) else it } }

    private fun itemTag(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(6).joinToString("") { "%02x".format(it) }

    internal fun partFile(f: File, id: String = "") =
        if (id.isBlank()) File(f.parentFile, f.name + ".part")
        else File(f.parentFile, ".${f.name}.${itemTag(id)}.part")

    private fun stateFile(f: File, id: String = "") =
        if (id.isBlank()) File(f.parentFile, f.name + ".mtpart")
        else File(f.parentFile, ".${f.name}.${itemTag(id)}.mtpart")

    /** Only a name that is a single, safe path component is ever used on disk. */
    internal fun safeName(raw: String, fallback: String): String {
        val n = raw.substringAfterLast('/').substringAfterLast('\\').trim().trim('.')
        return if (n.isBlank() || n == ".." ) fallback else n.replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_")
    }

    fun start(context: Context, item: DlItem) {
        val app = context.applicationContext
        val id = item.id
        synchronized(jobsLock) {
            val existing = _tasks.value.firstOrNull { it.id == id }
            if (existing != null && (existing.isActive || existing.status == DlStatus.DONE)) return
            setDismissed(app) { it - id }
            // Partial data is continued where it is, even if the download folder has changed since.
            val file = existing?.file?.takeIf { partFile(it, id).canWrite() }
                ?: reserveDestinationFile(itemFile(downloadDir(app), item), id)
            val task = DownloadTask(id, item, file)
            _tasks.update { list -> list.filter { it.id != id } + task }
            runLocked(app, task)
        }
    }

    private fun reserveDestinationFile(candidate: File, itemId: String): File {
        val candPath = candidate.canonicalPath
        val colliding = _tasks.value.any { it.id != itemId && it.file.canonicalPath == candPath }
        if (!colliding) return candidate
        val name = candidate.name
        val dot = name.lastIndexOf('.')
        val tag = itemTag(itemId)
        val disambiguated = if (dot > 0) "${name.substring(0, dot)}-$tag${name.substring(dot)}" else "$name-$tag"
        return File(candidate.parentFile, disambiguated)
    }

    fun resume(context: Context, id: String) {
        synchronized(jobsLock) {
            val t = _tasks.value.firstOrNull { it.id == id } ?: return
            if (t.isActive) return
            runLocked(context.applicationContext, t)
        }
    }

    fun pause(id: String) {
        synchronized(jobsLock) {
            jobs[id]?.cancel()
        }
        update(id) { if (it.isActive) it.copy(status = DlStatus.PAUSED, speedBps = 0) else it }
    }

    /** Stops the download and deletes the partial file. */
    fun cancel(context: Context, id: String) {
        val app = context.applicationContext
        synchronized(jobsLock) {
            val t = _tasks.value.firstOrNull { it.id == id }
            val prev = jobs.remove(id)
            _tasks.update { list -> list.filter { it.id != id } }
            jobs[id] = scope.launch {
                try {
                    prev?.cancelAndJoin() // the old writer must be gone before its files are touched
                    if (t != null && t.status != DlStatus.DONE) {
                        partFile(t.file, id).delete()
                        stateFile(t.file, id).delete()
                        partFile(t.file).delete()
                        stateFile(t.file).delete()
                    }
                } finally {
                    DownloadForegroundService.refresh(app)
                }
            }
        }
    }

    /** Deletes the file (and any partial data) from storage and removes the entry. */
    fun deleteFile(context: Context, id: String) {
        val app = context.applicationContext
        synchronized(jobsLock) {
            val t = _tasks.value.firstOrNull { it.id == id }
            val prev = jobs.remove(id)
            _tasks.update { list -> list.filter { it.id != id } }
            jobs[id] = scope.launch {
                try {
                    prev?.cancelAndJoin()
                    t?.let {
                        it.file.delete()
                        partFile(it.file, id).delete()
                        stateFile(it.file, id).delete()
                        partFile(it.file).delete()
                        stateFile(it.file).delete()
                        if (it.item.subDir.isNotBlank()) it.file.parentFile?.delete() // only succeeds when empty
                    }
                } finally {
                    DownloadForegroundService.refresh(app)
                }
            }
        }
    }

    /** Re-computes the MD5 of a finished download and compares it with the feed. Never deletes the file. */
    fun reverify(id: String) {
        synchronized(jobsLock) {
            val t = _tasks.value.firstOrNull { it.id == id } ?: return
            if (t.status != DlStatus.DONE || jobs[id]?.isActive == true) return
            jobs[id] = scope.launch {
                try {
                    if (!t.file.exists()) throw IllegalStateException("File no longer exists")
                    // Without a published checksum nothing can be proven: stay "unknown", never "verified".
                    val ok: Boolean? = if (hasChecksum(t.item)) verify(t, t.file, deleteOnMismatch = false) else null
                    update(id) { it.copy(status = DlStatus.DONE, verified = ok, error = null) }
                } catch (e: CancellationException) {
                    update(id) { it.copy(status = DlStatus.DONE) }
                    throw e
                } catch (e: Exception) {
                    update(id) { it.copy(status = DlStatus.DONE, verified = false, error = e.message) }
                }
            }
        }
    }

    /**
     * Brings back downloads from earlier sessions: complete files show as finished, interrupted ones
     * (with a .mtpart map) show as paused and can be resumed.
     */
    fun restore(context: Context, items: List<DlItem>) =
        restore(downloadRoots(context), dismissedIds(context), items)

    internal fun restore(roots: List<File>, dismissed: Set<String>, items: List<DlItem>) {
        // Ids that must not be added (again). Several catalog records can share one, and it is the list key.
        val skip = _tasks.value.mapTo(HashSet()) { it.id }
        skip.addAll(dismissed)
        val folders = roots.filter { it.isDirectory } // thousands of records: do not probe folders that are not there
        val found = ArrayList<DownloadTask>()
        for (rom in items) {
            if (rom.id in skip) continue
            // One broken record must never stop the others from loading.
            val task = folders.firstNotNullOfOrNull { root -> runCatching { restoreOne(root, rom) }.getOrNull() } ?: continue
            found += task
            skip += rom.id
        }
        if (found.isNotEmpty()) _tasks.update { list -> list + found.filter { f -> list.none { it.id == f.id } } }
        // Files restored from an earlier session are only trusted once their checksum matches the bytes on disk.
        found.filter { it.needsVerification }.forEach { reverify(it.id) }
    }

    private fun restoreOne(root: File, rom: DlItem): DownloadTask? {
        val file = itemFile(root, rom, create = false) // browsing history must not create folders
        if (rom.isRom && rom.md5.isEmpty()) adoptNullIdPartial(file, rom.id)
        val scopedPart = partFile(file, rom.id)
        val scopedState = stateFile(file, rom.id)
        val legacyPart = partFile(file)
        val legacyState = stateFile(file)
        if (legacyState.exists() && file.exists() && !legacyPart.exists()) file.renameTo(legacyPart)
        val (part, state) = if (scopedState.exists() || scopedPart.exists()) scopedPart to scopedState else legacyPart to legacyState
        if (state.exists() && part.exists()) {
            val rec = parseState(state, rom.id)
            if (rec == null) { state.delete(); part.delete(); return null } // invalid record: quarantined, not resumable
            return DownloadTask(rom.id, rom, file, DlStatus.PAUSED, sizeOfDone(rec.done, rec.total, rec.chunks), rec.total)
        }
        if (part.exists() && !state.exists()) { part.delete(); return null } // partial data with no map is not actionable
        if (file.exists() && file.length() > 0 && !state.exists()) {
            return DownloadTask(rom.id, rom, file, DlStatus.DONE, file.length(), file.length())
        }
        return null
    }

    /** Older builds gave every ROM without a published MD5 the id "null": keep its partial download resumable. */
    private fun adoptNullIdPartial(file: File, id: String) {
        val oldState = stateFile(file, "null")
        val oldPart = partFile(file, "null")
        val newPart = partFile(file, id)
        if (!oldState.exists() || !oldPart.exists() || newPart.exists()) return
        val text = oldState.readText()
        val head = text.substringBefore('\n')
        if (!head.endsWith(":null")) return
        val newState = stateFile(file, id)
        newState.writeText(head.removeSuffix("null") + id + text.substring(head.length))
        if (oldPart.renameTo(newPart)) oldState.delete() else newState.delete()
    }

    private class StateRec(
        val total: Long,
        val chunks: Int,
        val done: BitSet,
        val validator: String = ""
    )

    /** Strictly validated resume map: v2 header with total/id/validator/url, or legacy "<total>:<itemId>". */
    private fun parseState(state: File, id: String): StateRec? = runCatching {
        if (state.length() > 4L * 1024 * 1024) return null
        val lines = state.readText().lines()
        val head = lines.firstOrNull() ?: return null
        val isV2 = head.startsWith("v2:")
        val totalStr = if (isV2) head.removePrefix("v2:").substringBefore(':') else head.substringBefore(':')
        val idStr = if (isV2) head.removePrefix("v2:").substringAfter(':', "") else head.substringAfter(':', "")
        val total = totalStr.toLongOrNull() ?: return null
        if (total <= 0 || idStr != id) return null
        val n = ((total + CHUNK - 1) / CHUNK)
        if (n > 1_000_000) return null
        val validator = if (isV2) lines.getOrNull(1).orEmpty() else ""
        val chunksLine = if (isV2) lines.getOrNull(3) else lines.getOrNull(1)
        val done = BitSet()
        chunksLine?.split(',')?.filter { it.isNotBlank() }?.forEach {
            val idx = it.trim().toIntOrNull() ?: return null
            if (idx < 0 || idx >= n) return null
            done.set(idx)
        }
        StateRec(total, n.toInt(), done, validator)
    }.getOrNull()

    /**
     * Removes an entry from the list without deleting the file, for good (until it is downloaded again).
     * Running jobs cannot be hidden.
     */
    fun dismiss(context: Context, id: String) {
        synchronized(jobsLock) {
            if (_tasks.value.none { it.id == id && !it.isActive }) return
            _tasks.update { list -> list.filter { it.id != id } }
            setDismissed(context) { it + id }
        }
    }

    private fun itemFile(base: File, item: DlItem, create: Boolean = true): File {
        val sub = item.subDir.split('/').map { it.trim() }.filter { it.isNotBlank() && it != "." && it != ".." }.joinToString("/")
        val dir = if (sub.isBlank()) base else File(base, sub).also { if (create) it.mkdirs() }
        val f = File(dir, safeName(item.fileName, "download-" + item.id.hashCode().toUInt().toString(16)))
        // Canonical containment: whatever the catalog says, the file must stay inside the download folder.
        require(f.canonicalPath.startsWith(base.canonicalPath + File.separator)) { "Unsafe download path" }
        return f
    }

    private fun runLocked(app: Context, task: DownloadTask) {
        val previous = jobs.remove(task.id)
        previous?.cancel()
        update(task.id) { it.copy(status = DlStatus.CONNECTING, error = null) }
        DownloadForegroundService.refresh(app)
        jobs[task.id] = scope.launch {
            try {
                previous?.join() // previous writer or cleanup must finish before files are touched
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

    private fun open(url: String, range: String? = null, referer: String? = null, ifRange: String? = null): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MiToolPlus")
            setRequestProperty("Accept-Encoding", "identity")
            if (range != null) setRequestProperty("Range", range)
            if (!ifRange.isNullOrBlank()) setRequestProperty("If-Range", ifRange)
            if (referer != null) setRequestProperty("Referer", referer)
        }

    private class Probe(val url: String, val total: Long, val ranges: Boolean, val validator: String)

    private fun strongValidatorFrom(conn: HttpURLConnection): String {
        val etag = conn.getHeaderField("ETag")?.trim().orEmpty()
        if (etag.isNotBlank() && !etag.startsWith("W/", ignoreCase = true)) return etag
        val lastMod = conn.getHeaderField("Last-Modified")?.trim().orEmpty()
        return lastMod
    }

    private fun probe(url: String, referer: String? = null): Probe {
        val conn = open(url, "bytes=0-0", referer)
        try {
            val code = conn.responseCode
            val finalUrl = conn.url.toString()
            val validator = strongValidatorFrom(conn)
            return when (code) {
                206 -> {
                    val total = conn.getHeaderField("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull() ?: -1L
                    if (total <= 0) throw IllegalStateException("Server did not report file size")
                    Probe(finalUrl, total, true, validator)
                }
                200 -> Probe(finalUrl, conn.contentLengthLong, false, validator)
                else -> throw IllegalStateException("Server returned HTTP $code")
            }
        } finally { conn.disconnect() }
    }

    internal suspend fun downloadToTaskForTest(task: DownloadTask): DownloadTask {
        _tasks.update { list -> list.filter { it.id != task.id } + task }
        return try {
            downloadInternal(task)
            _tasks.value.first { it.id == task.id }
        } catch (e: Exception) {
            update(task.id) { it.copy(status = DlStatus.FAILED, speedBps = 0, error = e.message ?: "Download failed") }
            _tasks.value.first { it.id == task.id }
        }
    }

    private suspend fun download(app: Context, task: DownloadTask) = downloadInternal(task)

    private suspend fun downloadInternal(task: DownloadTask) {
        val id = task.id
        val p = withContext(Dispatchers.IO) { probe(task.item.link, task.item.referer) }
        val total = p.total
        val file = task.file
        val part = partFile(file, id)
        val stateFile = stateFile(file, id)

        val chunkCount = if (total > 0) ((total + CHUNK - 1) / CHUNK).toInt() else 1
        val done = BitSet(chunkCount)
        if (p.ranges && part.exists() && part.length() == total) {
            // The URL after redirects is not compared: GitHub and SourceForge sign a new one for every request.
            // Item id, size and validator here, then If-Range and Content-Range on every chunk, protect the file.
            parseState(stateFile, task.item.id)?.takeIf { rec ->
                rec.total == total && p.validator.isNotEmpty() && rec.validator == p.validator
            }?.let { done.or(it.done) }
        }
        // Anything that cannot be proven to match this exact server revision starts from scratch.
        if (done.cardinality() == 0) { part.delete(); stateFile.delete() }

        if (total > 0) {
            // A preallocated file takes no real space until written: budget for what is still missing.
            val missing = total - sizeOfDone(done, total, chunkCount)
            val free = try {
                StatFs(file.parentFile!!.path).availableBytes
            } catch (e: RuntimeException) {
                if (e.message?.contains("not mocked", ignoreCase = true) == true) Long.MAX_VALUE else throw e
            }
            if (free < missing) throw IllegalStateException("Not enough storage: need ${formatSize(missing)}, only ${formatSize(free)} free")
        }

        val progress = AtomicLong(sizeOfDone(done, total, chunkCount))
        update(id) { it.copy(status = DlStatus.DOWNLOADING, total = total, downloaded = progress.get(), connections = if (p.ranges) CONNECTIONS else 1) }

        val raf = RandomAccessFile(part, "rw")
        try {
            if (p.ranges && raf.length() != total) raf.setLength(total)
            // The resume map exists before the first byte arrives.
            if (p.ranges) persist(stateFile, done, total, task.item.id, p.validator, p.url)
            coroutineScope {
                val ticker = launch { reportLoop(id, progress, done, stateFile, total, task.item.id, p.validator, p.url) }
                try {
                    if (p.ranges) downloadChunks(p.url, raf, done, chunkCount, total, progress, id, task.item.referer, p.validator)
                    else downloadSingle(p.url, raf, progress, task.item.referer)
                } finally { ticker.cancel() }
            }
        } finally {
            runCatching { raf.close() }
        }
        if (p.ranges) persist(stateFile, done, total, task.item.id, p.validator, p.url)

        if (total > 0 && part.length() != total) throw IllegalStateException("Downloaded size does not match the server size")
        if (p.ranges && done.cardinality() != chunkCount) throw IllegalStateException("Download incomplete")
        // Check the bytes while they still sit under the private partial name; only a good file gets its real name.
        val checked = verify(task, part, stateFile) && hasChecksum(task.item)
        val finalSize = part.length()
        java.nio.file.Files.move(part.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        stateFile.delete()
        update(id) { it.copy(status = DlStatus.DONE, total = finalSize, downloaded = finalSize, speedBps = 0, verified = if (checked) true else null) }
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

    private suspend fun reportLoop(
        id: String, progress: AtomicLong, done: BitSet, stateFile: File,
        total: Long, romId: String, validator: String, sourceUrl: String
    ) {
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
            if (++ticks % 4 == 0) persist(stateFile, done, total, romId, validator, sourceUrl)
        }
    }

    private fun persist(stateFile: File, done: BitSet, total: Long, romId: String, validator: String, sourceUrl: String) {
        if (total <= 0) return
        val sb = StringBuilder("v2:$total:$romId\n$validator\n$sourceUrl\n")
        synchronized(done) {
            var i = done.nextSetBit(0)
            while (i >= 0) { sb.append(i).append(','); i = done.nextSetBit(i + 1) }
        }
        runCatching {
            val tmp = File(stateFile.parentFile, stateFile.name + ".tmp")
            tmp.writeText(sb.toString())
            java.nio.file.Files.move(tmp.toPath(), stateFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private suspend fun downloadChunks(
        url: String, raf: RandomAccessFile, done: BitSet, chunkCount: Int,
        total: Long, progress: AtomicLong, id: String, referer: String?, validator: String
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
                            val conn = open(url, "bytes=$start-$end", referer, ifRange = validator.ifBlank { null })
                            try {
                                if (conn.responseCode != 206) {
                                    throw IllegalStateException("Mirror returned HTTP ${conn.responseCode} (file revision or range changed)")
                                }
                                if (!contentRangeMatches(conn.getHeaderField("Content-Range"), start, end, total))
                                    throw IllegalStateException("Server returned a different byte range than requested")
                                val respValidator = strongValidatorFrom(conn)
                                if (validator.isNotBlank() && respValidator.isNotBlank() && respValidator != validator) {
                                    throw IllegalStateException("Server validator changed during download")
                                }
                                var pos = start
                                conn.inputStream.use { input ->
                                    while (pos <= end) {
                                        ensureActive()
                                        // Never read (or write) past this chunk, however long the body claims to be.
                                        val want = minOf(buffers[w].size.toLong(), end + 1 - pos).toInt()
                                        val n = input.read(buffers[w], 0, want)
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

    /** "bytes start-end/total" must describe exactly the interval that was asked for. */
    internal fun contentRangeMatches(header: String?, start: Long, end: Long, total: Long): Boolean {
        val m = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""").matchEntire(header?.trim() ?: return false) ?: return false
        val (a, b, t) = m.destructured
        return a.toLong() == start && b.toLong() == end && (t == "*" || t.toLong() == total)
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

    private suspend fun verify(
        task: DownloadTask,
        file: File,
        stateFileToDelete: File? = null,
        deleteOnMismatch: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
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
            file.delete()
            stateFileToDelete?.delete()
            stateFile(file, task.id).delete()
            throw IllegalStateException("$label mismatch - the file was corrupted. Please download again.")
        }
        true
    }
}
