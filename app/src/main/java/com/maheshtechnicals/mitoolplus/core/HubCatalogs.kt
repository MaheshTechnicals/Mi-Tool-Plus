package com.maheshtechnicals.mitoolplus.core

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

private const val API_BASE = "https://mi-tool-plus-api.netlify.app"
/** The APIs are regenerated daily, so a few hours of caching is plenty. */
private const val TTL_MS = 3 * 60 * 60 * 1000L

private fun fetchJson(context: Context, name: String, forceRefresh: Boolean): String =
    fetchJsonFrom(context, name, listOf("$API_BASE/$name"), forceRefresh)

/** Tries each URL in turn, caches the first valid answer and falls back to the cached copy when offline. */
private fun fetchJsonFrom(context: Context, name: String, urls: List<String>, forceRefresh: Boolean): String {
    val cache = File(context.cacheDir, name)
    val fresh = cache.exists() && System.currentTimeMillis() - cache.lastModified() < TTL_MS
    if (fresh && !forceRefresh) return cache.readText()
    var error: Exception? = null
    for (u in urls) {
        try {
            val conn = URL(u).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000; conn.readTimeout = 40_000
            conn.setRequestProperty("User-Agent", "MiToolPlus")
            try {
                if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(text) // validate before caching
                cache.writeText(text)
                return text
            } finally { conn.disconnect() }
        } catch (e: Exception) { error = e }
    }
    if (cache.exists()) return cache.readText() // offline: use the last good copy
    throw error ?: IllegalStateException("Could not load $name")
}

// ───────────────────────── Custom recoveries ─────────────────────────

/** One recovery build (TWRP / OrangeFox / PBRP) for a device. */
data class RecoveryBuild(
    val source: String,
    val version: String,
    val channel: String,
    val fileName: String,
    val sizeBytes: Long,
    val md5: String,
    val date: String,
    val link: String,
    val referer: String? = null,
    val archived: Boolean = false,
    val infoPage: String? = null
)

data class RecoveryDevice(
    val codename: String,
    val name: String,
    val brand: String,
    val builds: List<RecoveryBuild>
) {
    val isXiaomi: Boolean get() = brand.lowercase() in XIAOMI_BRANDS
    val sources: Set<String> get() = builds.map { it.source }.toSet()

    fun item(b: RecoveryBuild) = DlItem(
        id = "rec:${b.source}:$codename:${b.fileName}", kind = DlKind.CUSTOM_RECOVERY,
        title = name.ifBlank { codename }, subtitle = codename, version = "${b.source} ${b.version}".trim(),
        channel = b.channel, source = b.source, date = b.date.take(10), sizeBytes = b.sizeBytes, md5 = b.md5,
        link = b.link, fileName = b.fileName, referer = b.referer
    )

    companion object { val XIAOMI_BRANDS = setOf("xiaomi", "redmi", "poco", "mi") }
}

object RecoveryCatalog {
    @Volatile private var memory: List<RecoveryDevice>? = null

    suspend fun load(context: Context, forceRefresh: Boolean = false): List<RecoveryDevice> = withContext(Dispatchers.IO) {
        memory?.takeIf { !forceRefresh }?.let { return@withContext it }
        parse(fetchJson(context, "recoveries.json", forceRefresh)).also { memory = it }
    }

    fun parse(text: String): List<RecoveryDevice> {
        val devices = JSONObject(text).optJSONObject("devices") ?: return emptyList()
        val out = ArrayList<RecoveryDevice>(devices.length())
        for (code in devices.keys()) {
            val d = devices.getJSONObject(code)
            val builds = ArrayList<RecoveryBuild>()
            var name = ""; var brand = ""

            d.optJSONObject("twrp")?.let { t ->
                name = t.optString("name"); brand = t.optString("brand")
                val file = t.optString("filename")
                if (file.isNotBlank()) {
                    val page = t.optString("page")
                    builds += RecoveryBuild(
                        source = "TWRP", version = t.optString("version"), channel = "Official", fileName = file,
                        sizeBytes = t.optLong("size", 0), md5 = "", date = t.optString("date").take(10),
                        // dl.twrp.me serves the file directly when the release page is the Referer.
                        link = "https://dl.twrp.me/$code/$file", referer = page.ifBlank { "https://dl.twrp.me/$code/" },
                        infoPage = t.optString("info").ifBlank { null }
                    )
                }
            }
            d.optJSONObject("orangefox")?.let { o ->
                for (ch in listOf("stable", "beta")) {
                    val b = o.optJSONObject(ch) ?: continue
                    val mirror = b.optJSONObject("mirrors")?.let { m -> m.keys().asSequence().firstOrNull()?.let { m.optString(it) } }
                    val link = mirror?.takeIf { it.isNotBlank() } ?: b.optString("download")
                    if (b.optString("filename").isBlank() || link.isBlank()) continue
                    val variant = b.optString("variant").takeIf { it.isNotBlank() && it != "default" }
                    builds += RecoveryBuild(
                        source = "OrangeFox", version = b.optString("version") + (variant?.let { " ($it)" } ?: ""),
                        channel = if (ch == "stable") "Stable" else "Beta", fileName = b.optString("filename"),
                        sizeBytes = b.optLong("size", 0), md5 = b.optString("md5").lowercase(),
                        date = b.optString("date").take(10), link = link, archived = b.optBoolean("archived"),
                        infoPage = b.optString("page").ifBlank { null }
                    )
                }
            }
            d.optJSONObject("pbrp")?.let { p ->
                if (name.isBlank()) brand = p.optString("vendor").replaceFirstChar { it.uppercase() }
                val file = p.optString("filename")
                if (file.isNotBlank() && p.optString("download").isNotBlank()) {
                    builds += RecoveryBuild(
                        source = "PBRP", version = p.optString("version").takeIf { it.isNotBlank() && it != "null" }
                            ?: Regex("PBRP-[^-]+-([\\d.]+)").find(file)?.groupValues?.get(1).orEmpty(),
                        channel = if (file.contains("BETA", true)) "Beta" else "Official", fileName = file,
                        sizeBytes = p.optLong("size", 0), md5 = p.optString("md5").lowercase(),
                        date = p.optString("date").take(10), link = p.optString("download")
                    )
                }
            }
            if (builds.isNotEmpty()) out += RecoveryDevice(code, name, brand, builds.sortedBy { sourceRank(it.source) })
        }
        return out.sortedWith(compareByDescending<RecoveryDevice> { it.isXiaomi }.thenBy { it.codename })
    }

    /** Every file the catalog knows, used to recognise earlier downloads after an app restart. */
    fun allItems(devices: List<RecoveryDevice>): List<DlItem> = devices.flatMap { d -> d.builds.map { d.item(it) } }

    private fun sourceRank(s: String) = when (s) { "TWRP" -> 0; "OrangeFox" -> 1; else -> 2 }

    fun search(devices: List<RecoveryDevice>, query: String, source: String?, xiaomiOnly: Boolean): List<RecoveryDevice> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        return devices.filter { d ->
            (!xiaomiOnly || d.isXiaomi) && (source == null || source in d.sources) &&
                words.all { w -> d.codename.lowercase().contains(w) || d.name.lowercase().contains(w) || d.brand.lowercase().contains(w) }
        }
    }
}

// ───────────────────────── Root managers ─────────────────────────

data class RootAsset(val name: String, val size: Long, val url: String, val downloads: Long, val sha256: String)

data class RootRelease(
    val tag: String, val version: String, val prerelease: Boolean, val published: String,
    val page: String, val changelog: String, val assets: List<RootAsset>
)

data class RootManager(
    val key: String, val name: String, val kind: String, val repo: String, val homepage: String,
    val stable: RootRelease?, val prerelease: RootRelease?
) {
    /** Kernel-based (KernelSU family, APatch) or user-space (Magisk). */
    val kindLabel: String get() = if (kind.equals("kernel", true)) "Kernel-based" else "Userspace"

    fun item(r: RootRelease, a: RootAsset) = DlItem(
        id = "root:$key:${r.tag}:${a.name}", kind = DlKind.ROOT_MANAGER, title = name, subtitle = repo,
        version = r.version, channel = if (r.prerelease) "Pre-release" else "Stable", source = "GitHub",
        date = r.published.take(10), sizeBytes = a.size, sha256 = a.sha256.lowercase(),
        link = a.url, fileName = a.name
    )
}

object RootCatalog {
    @Volatile private var memory: List<RootManager>? = null

    suspend fun load(context: Context, forceRefresh: Boolean = false): List<RootManager> = withContext(Dispatchers.IO) {
        memory?.takeIf { !forceRefresh }?.let { return@withContext it }
        parse(fetchJson(context, "root_managers.json", forceRefresh)).also { memory = it }
    }

    private fun release(o: JSONObject?): RootRelease? {
        o ?: return null
        val arr = o.optJSONArray("assets")
        val assets = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
            val a = arr!!.getJSONObject(i)
            val name = a.optString("name"); val url = a.optString("download")
            if (name.isBlank() || url.isBlank() || !name.endsWith(".apk", true)) null
            else RootAsset(name, a.optLong("size"), url, a.optLong("downloads"), a.optString("sha256"))
        }
        if (assets.isEmpty()) return null
        return RootRelease(
            o.optString("tag"), o.optString("version").ifBlank { o.optString("tag") }, o.optBoolean("prerelease"),
            o.optString("published"), o.optString("page"), o.optString("changelog"), assets
        )
    }

    fun parse(text: String): List<RootManager> {
        val m = JSONObject(text).optJSONObject("root_managers") ?: return emptyList()
        val out = ArrayList<RootManager>()
        for (key in m.keys()) {
            val o = m.getJSONObject(key)
            val stable = release(o.optJSONObject("stable")) ?: release(o.optJSONObject("latest"))?.takeIf { !it.prerelease }
            val pre = release(o.optJSONObject("prerelease"))
            if (stable == null && pre == null) continue
            out += RootManager(key, o.optString("name", key), o.optString("kind"), o.optString("repo"), o.optString("homepage"), stable, pre)
        }
        // Magisk first (most popular), then the rest alphabetically.
        return out.sortedWith(compareBy({ if (it.key == "magisk") 0 else 1 }, { it.name.lowercase() }))
    }

    fun allItems(managers: List<RootManager>): List<DlItem> = managers.flatMap { m ->
        listOfNotNull(m.stable, m.prerelease).flatMap { r -> r.assets.map { m.item(r, it) } }
    }

    /** Picks the APK that matches this phone's CPU: arm64-v8a > armeabi-v7a > x86_64 > x86 > universal; else the first one. */
    fun bestAsset(assets: List<RootAsset>): RootAsset {
        for (abi in Build.SUPPORTED_ABIS) assets.firstOrNull { it.name.contains(abi, true) }?.let { return it }
        return assets.firstOrNull { it.name.contains("universal", true) }
            ?: assets.firstOrNull { !it.name.contains("spoofed", true) } ?: assets.first()
    }
}


// ───────────────────────── Magisk / KernelSU modules ─────────────────────────

data class ModuleVersion(val version: String, val versionCode: Long, val zipUrl: String, val timestamp: Long, val changelog: String)

data class ModuleInfo(
    val id: String, val name: String, val author: String, val description: String,
    val version: String, val versionCode: Long, val sizeBytes: Long, val stars: Int,
    val updated: Long, val added: Long, val verified: Boolean, val license: String,
    val minApi: Int, val maxApi: Int, val features: List<String>, val categories: List<String>,
    val readme: String, val support: String, val donate: String, val homepage: String,
    val versions: List<ModuleVersion>
) {
    val latest: ModuleVersion? get() = versions.maxByOrNull { it.timestamp }

    fun item(v: ModuleVersion) = DlItem(
        id = "mod:$id:${v.version}:${v.versionCode}", kind = DlKind.MODULE, title = name, subtitle = id,
        version = v.version.ifBlank { "v${v.versionCode}" }, channel = if (verified) "Verified" else "Community",
        source = "Magisk Alt Repo", date = java.time.Instant.ofEpochSecond(v.timestamp).toString().take(10),
        sizeBytes = if (v == latest) sizeBytes else 0L, link = v.zipUrl,
        // Keep the file's real name; the module id is the folder so equal names never collide.
        fileName = java.net.URLDecoder.decode(v.zipUrl.substringAfterLast('/').substringBefore('?'), "UTF-8"),
        subDir = "modules/" + id.replace(Regex("[^A-Za-z0-9._-]"), "_")
    )
}

/** Magisk-Modules-Alt-Repo catalog (also installable with KernelSU / APatch), served through jsDelivr. */
object ModuleCatalog {
    private const val JSDELIVR = "https://cdn.jsdelivr.net/gh/Magisk-Modules-Alt-Repo/json-v2/json/modules.json"
    private const val PAGES = "https://magisk-modules-alt-repo.github.io/json-v2/json/modules.json"
    @Volatile private var memory: List<ModuleInfo>? = null

    suspend fun load(context: Context, forceRefresh: Boolean = false): List<ModuleInfo> = withContext(Dispatchers.IO) {
        memory?.takeIf { !forceRefresh }?.let { return@withContext it }
        parse(fetchJsonFrom(context, "modules.json", listOf(JSDELIVR, PAGES), forceRefresh)).also { memory = it }
    }

    private fun strings(a: org.json.JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.getString(it) }
    private fun str(o: JSONObject, k: String) = if (o.isNull(k)) "" else o.optString(k)

    fun parse(text: String): List<ModuleInfo> {
        val arr = JSONObject(text).optJSONArray("modules") ?: return emptyList()
        val out = ArrayList<ModuleInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val va = o.optJSONArray("versions")
            val versions = (0 until (va?.length() ?: 0)).mapNotNull { j ->
                val v = va!!.getJSONObject(j)
                val zip = str(v, "zipUrl")
                if (zip.isBlank()) null else ModuleVersion(str(v, "version"), v.optLong("versionCode"), zip, v.optDouble("timestamp", 0.0).toLong(), str(v, "changelog"))
            }.sortedByDescending { it.timestamp }
            if (versions.isEmpty()) continue
            out += ModuleInfo(
                id = o.optString("id"), name = o.optString("name").ifBlank { o.optString("id") }, author = str(o, "author"),
                description = str(o, "description").trim(), version = str(o, "version"), versionCode = o.optLong("versionCode"),
                sizeBytes = o.optLong("size"), stars = o.optInt("stars"), updated = o.optDouble("timestamp", 0.0).toLong(),
                added = o.optDouble("added", 0.0).toLong(), verified = o.optBoolean("verified"), license = str(o, "license"),
                minApi = o.optInt("minApi"), maxApi = o.optInt("maxApi"),
                features = (o.optJSONObject("features")?.keys()?.asSequence()?.filter { o.getJSONObject("features").optBoolean(it) }?.toList() ?: emptyList()),
                categories = strings(o.optJSONArray("categories")), readme = str(o, "readme"), support = str(o, "support"),
                donate = str(o, "donate"), homepage = str(o, "homepage"), versions = versions
            )
        }
        return out
    }

    fun allItems(mods: List<ModuleInfo>): List<DlItem> = mods.flatMap { m -> m.versions.map { m.item(it) } }

    enum class Sort(val label: String) { LATEST("Latest"), POPULAR("Popular"), NAME("A–Z") }

    fun search(mods: List<ModuleInfo>, query: String, sort: Sort, verifiedOnly: Boolean): List<ModuleInfo> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        val list = mods.filter { m ->
            (!verifiedOnly || m.verified) && words.all { w ->
                m.name.lowercase().contains(w) || m.id.lowercase().contains(w) || m.author.lowercase().contains(w) ||
                    m.description.lowercase().contains(w) || m.categories.any { it.lowercase().contains(w) }
            }
        }
        return when (sort) {
            Sort.LATEST -> list.sortedByDescending { it.updated }
            Sort.POPULAR -> list.sortedWith(compareByDescending<ModuleInfo> { it.stars }.thenByDescending { it.updated })
            Sort.NAME -> list.sortedBy { it.name.lowercase() }
        }
    }
}
