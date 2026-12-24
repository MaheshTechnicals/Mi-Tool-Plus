package com.maheshtechnicals.mitoolplus.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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

    @Volatile internal var memory: List<MiRom>? = null
    private val loadLock = Mutex()

    suspend fun load(context: Context, forceRefresh: Boolean = false): List<MiRom> =
        withContext(Dispatchers.IO) {
            // One load at a time: several screens ask for this list at once and share the cache file.
            loadLock.withLock { loadCached(File(context.cacheDir, "latest_roms.yml"), forceRefresh, ::download) }
        }

    internal fun loadCached(cache: File, forceRefresh: Boolean, fetch: (String) -> String): List<MiRom> {
        val fresh = !forceRefresh && cache.exists() &&
            System.currentTimeMillis() - cache.lastModified() < CACHE_TTL_MS
        if (fresh) (memory ?: readCache(cache))?.let { memory = it; return it }
        var error: Exception? = null
        for (url in listOf(JSDELIVR, RAW)) {
            try {
                val text = fetch(url)
                val roms = parse(text)
                if (roms.isEmpty()) throw IllegalStateException("ROM list is empty")
                // Caching is best effort (for example a full disk): the list just downloaded is still good.
                runCatching { writeAtomically(cache, text) }
                memory = roms
                return roms
            } catch (e: Exception) {
                error = e
            }
        }
        // Both sources failed: fall back to whatever we cached earlier.
        readCache(cache)?.let { memory = it; return it }
        throw error ?: IllegalStateException("Could not load ROM list")
    }

    /** A cache that cannot be read or holds no ROM (a partial write) is treated as absent. */
    private fun readCache(cache: File): List<MiRom>? =
        runCatching { parse(cache.readText()) }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun writeAtomically(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            tmp.writeText(text)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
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
                    size = f["size"].orEmpty(),
                    // Only a real hash counts: the id falls back to the link when the feed has none.
                    md5 = f["md5"].orEmpty().lowercase().takeIf { it.matches(MD5_HEX) }.orEmpty(),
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
            val value = line.substring(i + 1).trim()
            if (value == "null" || value == "~") continue // YAML's empty value, not a text
            f[line.substring(0, i).trim()] = value.trim('\'', '"')
        }
        flush()
        // A repeated record would give the list two rows with the same key.
        return out.distinctBy { it.id to it.link }.sortedByDescending { it.date }
    }

    private val MD5_HEX = Regex("[0-9a-f]{32}")
    private val ANDROID_TERM = Regex("""(?<![a-z0-9])android\s*(\d+(?:\.\d+)?)?(?![a-z0-9])""")
    private val SPACES = Regex("\\s+")
    private val NAME_SEPARATORS = Regex("[^a-z0-9+]+")

    /**
     * Search over name, codename and version. Every whitespace-separated word must match. The Android version is
     * only searched when asked for as "android 14", so a model number like "12" does not match it.
     * Names containing the whole phrase come first, then newest first.
     */
    fun search(roms: List<MiRom>, query: String, branch: String?, method: String? = null): List<MiRom> {
        val lower = query.lowercase()
        val android = ANDROID_TERM.find(lower)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
        val words = lower.replace(ANDROID_TERM, " ").split(SPACES).filter { it.isNotBlank() }
        val hits = roms.filter { r ->
            (method == null || r.method.equals(method, true)) &&
                (branch == null || r.branch.equals(branch, true)) &&
                (android == null || r.android == android || r.android.startsWith("$android.")) &&
                words.all { matches(r, it) }
        }
        if (words.isEmpty()) return hits
        val phrase = " " + words.joinToString(" ")
        // Stable sort: the date order is kept inside each rank.
        return hits.map { it to phraseRank(it.name, phrase) }.sortedByDescending { it.second }.map { it.first }
    }

    /** 2 = the name holds the phrase as whole words ("note 12 pro"), 1 = as a prefix ("note 12t"), 0 = neither. */
    private fun phraseRank(name: String, phrase: String): Int {
        val n = " " + name.lowercase().split(NAME_SEPARATORS).joinToString(" ") + " "
        return when {
            "$phrase " in n -> 2
            phrase in n -> 1
            else -> 0
        }
    }

    /** A word must start a word of the name or codename; a bare number is a whole model number ("12", "12T", not "120"). */
    private fun matches(r: MiRom, w: String): Boolean {
        val codename = r.codename.lowercase()
        if (codename.startsWith(w)) return true
        val number = w.all { it.isDigit() }
        fun starts(token: String) = token.startsWith(w) && !(number && token.getOrNull(w.length)?.isDigit() == true)
        if (r.name.lowercase().split(NAME_SEPARATORS).any(::starts) || codename.split('_').any(::starts)) return true
        val version = r.version.lowercase()
        return when {
            '.' in w -> w in version
            number -> false
            // "v14", "os1", or part of the region code such as "cnxm".
            else -> version.split('.').any { it.startsWith(w) || (w.length >= 4 && w in it) }
        }
    }
}
