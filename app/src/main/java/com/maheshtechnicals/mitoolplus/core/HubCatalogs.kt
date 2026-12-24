package com.maheshtechnicals.mitoolplus.core

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

private const val API_BASE = "https://mi-tool-plus-api.netlify.app"
/** The APIs are regenerated daily, so a few hours of caching is plenty. */
private const val TTL_MS = 3 * 60 * 60 * 1000L

private fun fetchJson(context: Context, name: String, forceRefresh: Boolean, valid: (String) -> Boolean): String =
    fetchJsonFrom(context, name, listOf("$API_BASE/$name"), forceRefresh, valid)

/** `optString` that reads JSON `null` as empty: Android's org.json would otherwise return the text "null". */
private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key)

/** Tries each URL in turn, caches the first valid answer and falls back to the cached copy when offline. */
private fun fetchJsonFrom(context: Context, name: String, urls: List<String>, forceRefresh: Boolean, valid: (String) -> Boolean): String {
    val cache = File(context.cacheDir, name)
    val fresh = cache.exists() && System.currentTimeMillis() - cache.lastModified() < TTL_MS
    // A cache that cannot be read or no longer parses into a usable catalog is treated as absent.
    val cached = runCatching { cache.readText() }.getOrNull()?.takeIf { runCatching { valid(it) }.getOrDefault(false) }
    if (fresh && !forceRefresh && cached != null) return cached
    var error: Exception? = null
    for (u in urls) {
        try {
            val conn = URL(u).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000; conn.readTimeout = 40_000
            conn.setRequestProperty("User-Agent", "MiToolPlus")
            try {
                if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                // The schema must produce real content before it may replace the last good copy.
                if (text.length > 64L * 1024 * 1024 || !valid(text)) throw IllegalStateException("Unexpected catalog content")
                val tmp = File(cache.parentFile, cache.name + ".tmp")
                tmp.writeText(text)
                java.nio.file.Files.move(tmp.toPath(), cache.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                return text
            } finally { conn.disconnect() }
        } catch (e: Exception) { error = e }
    }
    if (cached != null) return cached // offline: use the last good copy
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
        val devices = parse(fetchJson(context, "recoveries.json", forceRefresh) { parse(it).isNotEmpty() })
        // Best effort: without the ROM list the recoveries still work, only some devices lack a name.
        val roms = try {
            RomCatalog.load(context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        fillNames(devices, roms).also { if (roms.isNotEmpty()) memory = it }
    }

    /**
     * OrangeFox records carry no name or brand and PBRP ones no name: take them from the Xiaomi ROM feed, so those
     * phones show under the Xiaomi filter and can be found by their marketing name.
     */
    internal fun fillNames(devices: List<RecoveryDevice>, roms: List<MiRom>): List<RecoveryDevice> {
        // "lmi_eea_global" is a regional build of "lmi"; "sweet_k6a_global" is a different phone from "sweet".
        val names = HashMap<String, LinkedHashSet<String>>()
        for (r in roms.distinctBy { it.codename }.sortedBy { it.codename }) {
            val name = r.name.replace(REGION_NAME, "").trim()
            if (name.isNotEmpty()) names.getOrPut(r.codename.lowercase().replace(REGION_CODENAME, "")) { LinkedHashSet() }.add(name)
        }
        return devices.map { d ->
            val known = names[d.codename.lowercase()]
            if (known == null || d.name.isNotBlank() || (d.brand.isNotBlank() && !d.isXiaomi)) d
            else d.copy(name = known.take(3).joinToString(" / "), brand = d.brand.ifBlank { "Xiaomi" })
        }.sortedWith(ORDER)
    }

    private val REGION_NAME = Regex(" (China|Global|EEA|Russia|Taiwan|Indonesia|Turkey|India|Japan|Singapore|Korea)$")
    private val REGION_CODENAME = Regex("(_(in_rf|in_fk|eea|ru|tw|id|tr|in|jp|sg|kr|india|lte_ct))?_global$")
    private val ORDER = compareByDescending<RecoveryDevice> { it.isXiaomi }.thenBy { it.codename }

    fun parse(text: String): List<RecoveryDevice> {
        val devices = JSONObject(text).optJSONObject("devices") ?: return emptyList()
        val out = ArrayList<RecoveryDevice>(devices.length())
        for (code in devices.keys()) {
            val d = devices.getJSONObject(code)
            val builds = ArrayList<RecoveryBuild>()
            var name = ""; var brand = ""

            d.optJSONObject("twrp")?.let { t ->
                name = t.str("name"); brand = t.str("brand")
                val file = t.str("filename")
                if (file.isNotBlank()) {
                    val page = t.str("page")
                    builds += RecoveryBuild(
                        source = "TWRP", version = t.str("version"), channel = "Official", fileName = file,
                        sizeBytes = t.optLong("size", 0), md5 = "", date = t.str("date").take(10),
                        // dl.twrp.me serves the file directly when the release page is the Referer.
                        link = "https://dl.twrp.me/$code/$file", referer = page.ifBlank { "https://dl.twrp.me/$code/" },
                        infoPage = t.str("info").ifBlank { null }
                    )
                }
            }
            d.optJSONObject("orangefox")?.let { o ->
                for (ch in listOf("stable", "beta")) {
                    val b = o.optJSONObject(ch) ?: continue
                    val mirror = b.optJSONObject("mirrors")?.let { m -> m.keys().asSequence().firstOrNull()?.let { m.str(it) } }
                    val link = mirror?.takeIf { it.isNotBlank() } ?: b.str("download")
                    if (b.str("filename").isBlank() || link.isBlank()) continue
                    val variant = b.str("variant").takeIf { it.isNotBlank() && it != "default" }
                    builds += RecoveryBuild(
                        source = "OrangeFox", version = b.str("version") + (variant?.let { " ($it)" } ?: ""),
                        channel = if (ch == "stable") "Stable" else "Beta", fileName = b.str("filename"),
                        sizeBytes = b.optLong("size", 0), md5 = b.str("md5").lowercase(),
                        date = b.str("date").take(10), link = link, archived = b.optBoolean("archived"),
                        infoPage = b.str("page").ifBlank { null }
                    )
                }
            }
            d.optJSONObject("pbrp")?.let { p ->
                if (name.isBlank()) brand = p.str("vendor").replaceFirstChar { it.uppercase() }
                val file = p.str("filename")
                if (file.isNotBlank() && p.str("download").isNotBlank()) {
                    builds += RecoveryBuild(
                        source = "PBRP", version = p.str("version").takeIf { it.isNotBlank() && it != "null" }
                            ?: Regex("PBRP-[^-]+-([\\d.]+)").find(file)?.groupValues?.get(1).orEmpty(),
                        channel = if (file.contains("BETA", true)) "Beta" else "Official", fileName = file,
                        sizeBytes = p.optLong("size", 0), md5 = p.str("md5").lowercase(),
                        date = p.str("date").take(10), link = p.str("download")
                    )
                }
            }
            if (builds.isNotEmpty()) out += RecoveryDevice(code, name, brand, builds.sortedBy { sourceRank(it.source) })
        }
        return out.sortedWith(ORDER)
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
        parse(fetchJson(context, "root_managers.json", forceRefresh) { parse(it).isNotEmpty() }).also { memory = it }
    }

    private fun release(o: JSONObject?): RootRelease? {
        o ?: return null
        val arr = o.optJSONArray("assets")
        val assets = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
            val a = arr!!.getJSONObject(i)
            val name = a.str("name"); val url = a.str("download")
            if (name.isBlank() || url.isBlank() || !name.endsWith(".apk", true)) null
            else RootAsset(name, a.optLong("size"), url, a.optLong("downloads"), a.str("sha256"))
        }
        if (assets.isEmpty()) return null
        return RootRelease(
            o.str("tag"), o.str("version").ifBlank { o.str("tag") }, o.optBoolean("prerelease"),
            o.str("published"), o.str("page"), o.str("changelog"), assets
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
            out += RootManager(key, o.str("name").ifBlank { key }, o.str("kind"), o.str("repo"), o.str("homepage"), stable, pre)
        }
        // Magisk first (most popular), then the rest alphabetically.
        return out.sortedWith(compareBy({ if (it.key == "magisk") 0 else 1 }, { it.name.lowercase() }))
    }

    fun allItems(managers: List<RootManager>): List<DlItem> = managers.flatMap { m ->
        listOfNotNull(m.stable, m.prerelease).flatMap { r -> r.assets.map { m.item(r, it) } }
    }

    private val WEAR_TOKEN = Regex("(?<![a-z0-9])wear(os)?(?![a-z0-9])", RegexOption.IGNORE_CASE)

    /** ABI tokens an asset name declares (exact tokens, so "x86" never matches "x86_64"). */
    internal fun abisOf(name: String): Set<String> {
        val n = name.lowercase()
        val out = HashSet<String>()
        Regex("""(?<![a-z0-9])(arm64-v8a|arm64|aarch64|armeabi-v7a|armv7a?|arm32|riscv64|x86_64|x86-64|amd64|x64|x86|i686)(?![a-z0-9])""").findAll(n).forEach {
            out += when (it.value) {
                "arm64-v8a", "arm64", "aarch64" -> "arm64-v8a"
                "armeabi-v7a", "armv7", "armv7a", "arm32" -> "armeabi-v7a"
                "x86_64", "x86-64", "amd64", "x64" -> "x86_64"
                "riscv64" -> "riscv64"
                else -> "x86"
            }
        }
        return out
    }

    /**
     * Picks the APK for the given CPU ABIs (most preferred first). Only a build that explicitly names an ABI the phone
     * supports, or is declared universal, is chosen; anything ambiguous returns null so the user picks manually.
     */
    fun bestAsset(assets: List<RootAsset>, supported: List<String> = Build.SUPPORTED_ABIS.toList()): RootAsset? {
        // Spoofed and Wear OS builds are never the recommended one for a phone.
        val usable = assets.filter { !it.name.contains("spoofed", true) && !WEAR_TOKEN.containsMatchIn(it.name) }
        for (abi in supported) usable.firstOrNull { abi in abisOf(it.name) }?.let { return it }
        usable.firstOrNull { it.name.contains("universal", true) }?.let { return it }
        // A single APK with no ABI token at all is not ambiguous.
        return usable.singleOrNull { abisOf(it.name).isEmpty() }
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
        source = "Magisk Alt Repo", date = if (v.timestamp > 0) java.time.Instant.ofEpochSecond(v.timestamp).toString().take(10) else "",
        sizeBytes = if (v == latest) sizeBytes else 0L, link = v.zipUrl,
        // Keep the file's real name; the module id is the folder so equal names never collide.
        fileName = urlFileName(v.zipUrl, "module-${v.versionCode}.zip"),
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
        parse(fetchJsonFrom(context, "modules.json", listOf(JSDELIVR, PAGES), forceRefresh) { parse(it).isNotEmpty() }).also { memory = it }
    }

    /** Epoch seconds within a sane range (up to year 2100), else 0 = unknown. */
    internal fun safeTime(d: Double): Long = d.takeIf { !it.isNaN() && it in 0.0..4_102_444_800.0 }?.toLong() ?: 0L

    private fun strings(a: org.json.JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.getString(it) }

    fun parse(text: String): List<ModuleInfo> {
        val arr = JSONObject(text).optJSONArray("modules") ?: return emptyList()
        val out = ArrayList<ModuleInfo>(arr.length())
        for (i in 0 until arr.length()) {
          try {
            val o = arr.getJSONObject(i)
            val va = o.optJSONArray("versions")
            val versions = (0 until (va?.length() ?: 0)).mapNotNull { j ->
                val v = va!!.getJSONObject(j)
                val zip = v.str("zipUrl")
                if (!zip.startsWith("https://", true)) null else ModuleVersion(v.str("version"), v.optLong("versionCode"), zip, safeTime(v.optDouble("timestamp", 0.0)), v.str("changelog"))
            }.sortedByDescending { it.timestamp }
            if (versions.isEmpty()) continue
            out += ModuleInfo(
                id = o.str("id"), name = o.str("name").ifBlank { o.str("id") }, author = o.str("author"),
                description = o.str("description").trim(), version = o.str("version"), versionCode = o.optLong("versionCode"),
                sizeBytes = o.optLong("size"), stars = o.optInt("stars"), updated = safeTime(o.optDouble("timestamp", 0.0)),
                added = safeTime(o.optDouble("added", 0.0)), verified = o.optBoolean("verified"), license = o.str("license"),
                minApi = o.optInt("minApi"), maxApi = o.optInt("maxApi"),
                features = (o.optJSONObject("features")?.keys()?.asSequence()?.filter { o.getJSONObject("features").optBoolean(it) }?.toList() ?: emptyList()),
                categories = strings(o.optJSONArray("categories")), readme = o.str("readme"), support = o.str("support"),
                donate = o.str("donate"), homepage = o.str("homepage"), versions = versions
            )
          } catch (e: Exception) { /* one malformed record must not hide the rest of the catalog */ }
        }
        // The id is the list key, so it must be present and unique.
        return out.filter { it.id.isNotBlank() }.distinctBy { it.id }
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

private val RAW_GITHUB = Regex("""https://raw\.githubusercontent\.com/([^/]+)/([^/]+)/(.+)""", RegexOption.IGNORE_CASE)

/** The GitHub page that renders a raw.githubusercontent.com file (any branch or tag); other links are unchanged. */
internal fun readmePageUrl(url: String): String {
    val (owner, repo, path) = RAW_GITHUB.matchEntire(url.trim())?.destructured ?: return url
    return "https://github.com/$owner/$repo/blob/${path.removePrefix("refs/heads/").removePrefix("refs/tags/")}"
}

/** Last path segment of a URL, percent-decoded (a literal '+' stays a '+'), never throwing, always a single safe component. */
internal fun urlFileName(url: String, fallback: String): String {
    val raw = url.substringBefore('#').substringBefore('?').trimEnd('/').substringAfterLast('/')
    val decoded = runCatching {
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length + 0 && raw.length - i >= 3) { bytes.write(raw.substring(i + 1, i + 3).toInt(16)); i += 3 }
            else { bytes.write(c.toString().toByteArray()); i++ }
        }
        bytes.toString("UTF-8")
    }.getOrDefault(raw)
    return RomDownloader.safeName(decoded, fallback)
}
