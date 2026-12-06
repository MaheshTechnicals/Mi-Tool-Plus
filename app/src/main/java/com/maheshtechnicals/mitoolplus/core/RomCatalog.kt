package com.maheshtechnicals.mitoolplus.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** One Fastboot ROM entry from the XiaomiFirmwareUpdater miui-updates-tracker feed. */
data class MiRom(
    val name: String,
    val codename: String,
    val version: String,
    val android: String,
    val branch: String,
    val date: String,
    val size: String,
    val md5: String,
    val link: String,
    /** "Fastboot" (flash with Mi Flash) or "Recovery" (sideload with Mi Assistant). */
    val method: String = "Fastboot"
) {
    val fileName: String get() = link.substringAfterLast('/').substringBefore('?')
    val id: String get() = md5.ifBlank { link }

    /** Size from the feed ("10.1 GB", "279.7 MB", "346 Bytes") in bytes, decimal units like the feed. */
    val sizeBytes: Long get() {
        val parts = size.trim().split(Regex("\\s+"))
        val n = parts.getOrNull(0)?.toDoubleOrNull() ?: return 0L
        val mult = when (parts.getOrNull(1)?.uppercase()) {
            "GB" -> 1e9; "MB" -> 1e6; "KB" -> 1e3; else -> 1.0
        }
        return (n * mult).toLong()
    }

    val isRecovery: Boolean get() = method.equals("Recovery", true)

    /** `.tgz`, `.zip` ... of the package. */
    val fileType: String get() = fileName.substringAfterLast('.', "").lowercase()
}

/** Human-readable size that switches unit automatically (B / KB / MB / GB), decimal like the ROM feed. */
fun formatSize(bytes: Long): String = when {
    bytes < 1_000L -> "$bytes B"
    bytes < 1_000_000L -> "%.0f KB".format(bytes / 1e3)
    bytes < 1_000_000_000L -> "%.1f MB".format(bytes / 1e6)
    bytes < 10_000_000_000L -> "%.2f GB".format(bytes / 1e9)
    else -> "%.1f GB".format(bytes / 1e9)
}

/**
 * Loads the tracker's latest.yml (served through the jsDelivr CDN, with raw.githubusercontent.com
 * as a fallback), keeps the Fastboot and Recovery ROMs and caches the result on disk so the list still works offline.
 */
object RomCatalog {
    private const val JSDELIVR =
        "https://cdn.jsdelivr.net/gh/XiaomiFirmwareUpdater/miui-updates-tracker@master/data/latest.yml"
    private const val RAW =
        "https://raw.githubusercontent.com/XiaomiFirmwareUpdater/miui-updates-tracker/master/data/latest.yml"
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L

    @Volatile private var memory: List<MiRom>? = null

    suspend fun load(context: Context, forceRefresh: Boolean = false): List<MiRom> =
        withContext(Dispatchers.IO) {
            val cache = File(context.cacheDir, "latest_roms.yml")
            val cached = memory
            if (!forceRefresh && cached != null && cache.exists() &&
                System.currentTimeMillis() - cache.lastModified() < CACHE_TTL_MS
            ) return@withContext cached

            val fresh = !forceRefresh && cache.exists() &&
                System.currentTimeMillis() - cache.lastModified() < CACHE_TTL_MS
            if (fresh) {
                return@withContext parse(cache.readText()).also { memory = it }
            }
            var error: Exception? = null
            for (url in listOf(JSDELIVR, RAW)) {
                try {
                    val text = download(url)
                    val roms = parse(text)
                    if (roms.isEmpty()) throw IllegalStateException("ROM list is empty")
                    cache.writeText(text)
                    memory = roms
                    return@withContext roms
                } catch (e: Exception) {
                    error = e
                }
            }
            // Both sources failed: fall back to whatever we cached earlier.
            if (cache.exists()) return@withContext parse(cache.readText()).also { memory = it }
            throw error ?: IllegalStateException("Could not load ROM list")
        }

    private fun download(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "MiToolPlus")
        try {
            if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** The feed is a flat list of `- key: value` records, so a tiny line parser is enough. */
    internal fun parse(text: String): List<MiRom> {
        val out = ArrayList<MiRom>(2048)
        var f = HashMap<String, String>()
        fun flush() {
            val m = f["method"].orEmpty()
            if ((m.equals("Fastboot", true) || m.equals("Recovery", true)) && !f["link"].isNullOrBlank()) {
                out += MiRom(
                    name = f["name"].orEmpty(), codename = f["codename"].orEmpty(),
                    version = f["version"].orEmpty(), android = f["android"].orEmpty(),
                    branch = f["branch"].orEmpty(), date = f["date"].orEmpty(),
                    size = f["size"].orEmpty(), md5 = f["md5"].orEmpty().lowercase(),
                    link = f["link"].orEmpty(), method = if (m.equals("Recovery", true)) "Recovery" else "Fastboot"
                )
            }
            f = HashMap()
        }
        for (raw in text.lineSequence()) {
            if (raw.isBlank()) continue
            var line = raw
            if (line.startsWith("- ")) { flush(); line = line.substring(2) }
            else line = line.trimStart()
            val i = line.indexOf(':')
            if (i <= 0) continue
            f[line.substring(0, i).trim()] = line.substring(i + 1).trim().trim('\'', '"')
        }
        flush()
        return out.sortedByDescending { it.date }
    }

    /**
     * Search over name, codename, version and branch. Every whitespace-separated word must match.
     * [exactCodename] (for the connected device) also accepts regional variants like `lmi_global`.
     */
    fun search(roms: List<MiRom>, query: String, branch: String?, method: String? = null): List<MiRom> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        return roms.filter { r ->
            (method == null || r.method.equals(method, true)) &&
                (branch == null || r.branch.equals(branch, true)) &&
                words.all { w ->
                    r.codename.lowercase().contains(w) || r.name.lowercase().contains(w) ||
                        r.version.lowercase().contains(w) || r.android.startsWith(w)
                }
        }
    }
}
