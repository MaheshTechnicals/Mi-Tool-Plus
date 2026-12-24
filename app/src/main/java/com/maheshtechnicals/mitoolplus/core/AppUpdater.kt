package com.maheshtechnicals.mitoolplus.core

import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.maheshtechnicals.mitoolplus.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** A published GitHub release that is newer than the installed app. */
data class UpdateInfo(
    val version: String,
    val tag: String,
    val notes: String,
    val pageUrl: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val checksumUrl: String?
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val downloaded: Long, val total: Long) : UpdateState
    data class ReadyToInstall(val info: UpdateInfo, val file: File) : UpdateState
    data class Error(val message: String, val info: UpdateInfo? = null) : UpdateState
}

/**
 * In-app updater backed by the repository's latest GitHub release.
 * The release assets are named `MiToolPlus-v<version>-<abi>.apk` (see the Release workflow);
 * the APK that matches this device's ABI is downloaded, checked against SHA256SUMS.txt and
 * handed to the system package installer.
 */
object AppUpdater {
    private const val REPO = "MaheshTechnicals/Mi-Tool-Plus"
    private const val LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
    private const val TIMEOUT_MS = 15_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val opLock = Any()
    private var opGeneration = 0L

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** Set when the user closes the "update available" dialog; the Settings card still shows it. */
    private val _dialogDismissed = MutableStateFlow(false)
    val dialogDismissed: StateFlow<Boolean> = _dialogDismissed.asStateFlow()

    fun dismissDialog() { _dialogDismissed.value = true }

    fun check(silent: Boolean) {
        val current = _state.value
        if (current is UpdateState.Checking || current is UpdateState.Downloading) return
        if (silent && current !is UpdateState.Idle) return
        // A debug build is a separate app (".debug" package) and cannot be updated by the signed release APK:
        // installing it would add a second app next to it. Updates are for release builds only.
        if (BuildConfig.DEBUG) {
            if (!silent) _state.value = UpdateState.UpToDate
            return
        }
        val prev: Job?
        val gen: Long
        synchronized(opLock) {
            prev = job
            gen = ++opGeneration
            job = scope.launch {
                prev?.cancelAndJoin()
                if (gen != opGeneration) return@launch
                _state.value = UpdateState.Checking
                val next = try {
                    val info = fetchLatest()
                    if (info == null) UpdateState.UpToDate
                    else {
                        _dialogDismissed.value = false
                        UpdateState.Available(info)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (silent) UpdateState.Idle
                    else UpdateState.Error(describe(e))
                }
                if (gen == opGeneration) _state.value = next
            }
        }
    }

    fun download(context: Context) {
        val info = when (val s = _state.value) {
            is UpdateState.Available -> s.info
            is UpdateState.Error -> s.info ?: return
            else -> return
        }
        val appContext = context.applicationContext
        synchronized(opLock) {
            val prev = job
            val gen = ++opGeneration
            job = scope.launch {
                try {
                    prev?.cancelAndJoin()
                    if (gen != opGeneration) return@launch
                    val updatesRoot = File(appContext.cacheDir, "updates").apply { mkdirs() }
                    val attemptDir = File(updatesRoot, "attempt_$gen").apply {
                        deleteRecursively(); mkdirs()
                    }
                    // Clean up older attempt directories now that no previous writer is running.
                    updatesRoot.listFiles()?.forEach { child ->
                        if (child.name != attemptDir.name) child.deleteRecursively()
                    }
                    val target = File(attemptDir, info.apkName)
                    _state.value = UpdateState.Downloading(info, 0, info.apkSize)
                    downloadFile(info.apkUrl, target) { done, total ->
                        if (gen == opGeneration) {
                            _state.value = UpdateState.Downloading(info, done, if (total > 0) total else info.apkSize)
                        }
                    }
                    if (gen != opGeneration || !isActive) return@launch
                    // The checksum is mandatory for this channel: no manifest / no matching line = not ready.
                    val sumsUrl = info.checksumUrl ?: throw UpdateException(
                        "This release has no checksum file, so the download cannot be verified. Get it from the releases page instead.")
                    if (info.apkSize > 0 && target.length() != info.apkSize) {
                        target.delete(); throw UpdateException("Downloaded size does not match the release. Please try again.")
                    }
                    verifyChecksum(sumsUrl, info.apkName, target)
                    preflight(appContext, target)
                    if (gen != opGeneration || !isActive) return@launch
                    _state.value = UpdateState.ReadyToInstall(info, target)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (gen == opGeneration && isActive) {
                        _state.value = UpdateState.Error(describe(e), info)
                    }
                }
            }
        }
    }

    fun cancelDownload() {
        synchronized(opLock) {
            val s = _state.value
            val prev = job
            val gen = ++opGeneration
            if (s is UpdateState.Downloading) _state.value = UpdateState.Available(s.info)
            job = scope.launch {
                prev?.cancelAndJoin()
            }
        }
    }

    /** True when Android lets this app launch the package installer. */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun install(context: Context) {
        val s = _state.value as? UpdateState.ReadyToInstall ?: return
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", s.file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    // ---- internals ----

    private fun describe(e: Exception): String = when {
        e is UpdateException -> e.message ?: "Update failed"
        e is java.net.UnknownHostException || e is java.net.SocketTimeoutException ->
            "No internet connection. Check your network and try again."
        else -> e.message ?: "Update failed"
    }

    private class UpdateException(message: String) : Exception(message)

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "MiToolPlus/${BuildConfig.VERSION_NAME}")
        }

    private fun fetchLatest(): UpdateInfo? {
        val conn = open(LATEST_URL)
        try {
            when (val code = conn.responseCode) {
                200 -> Unit
                404 -> throw UpdateException("No release has been published yet.")
                403, 429 -> throw UpdateException("GitHub rate limit reached. Try again in a few minutes.")
                else -> throw UpdateException("GitHub returned HTTP $code.")
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
            val tag = json.getString("tag_name")
            val version = tag.removePrefix("v").removePrefix("V")
            if (compareVersions(version, BuildConfig.VERSION_NAME) <= 0) return null

            val assets = json.getJSONArray("assets")
            data class Asset(val name: String, val url: String, val size: Long)
            val list = (0 until assets.length()).map {
                val a = assets.getJSONObject(it)
                Asset(a.getString("name"), a.getString("browser_download_url"), a.optLong("size"))
            }
            val apks = list.filter { it.name.endsWith(".apk", ignoreCase = true) }
            val pick = Build.SUPPORTED_ABIS.firstNotNullOfOrNull { abi ->
                apks.firstOrNull { it.name.endsWith("-$abi.apk") }
            } ?: apks.firstOrNull { it.name.endsWith("-universal.apk") }
                ?: throw UpdateException("Release $tag has no APK for this device.")

            return UpdateInfo(
                version = version,
                tag = tag,
                notes = json.optString("body").trim(),
                pageUrl = json.optString("html_url"),
                apkName = pick.name,
                apkUrl = pick.url,
                apkSize = pick.size,
                checksumUrl = list.firstOrNull { it.name == "SHA256SUMS.txt" }?.url
            )
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadFile(url: String, target: File, onProgress: (Long, Long) -> Unit) =
        withContext(Dispatchers.IO) {
            val conn = open(url)
            try {
                if (conn.responseCode != 200) throw UpdateException("Download failed (HTTP ${conn.responseCode}).")
                val total = conn.contentLengthLong
                var done = 0L
                var lastReport = 0L
                conn.inputStream.use { input ->
                    target.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (!isActive) throw kotlinx.coroutines.CancellationException()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (done - lastReport >= 128 * 1024) {
                                lastReport = done
                                onProgress(done, total)
                            }
                        }
                    }
                }
                onProgress(done, total)
            } finally {
                conn.disconnect()
            }
        }

    private fun verifyChecksum(sumsUrl: String, apkName: String, file: File) {
        val text = try {
            val conn = open(sumsUrl)
            try {
                if (conn.responseCode != 200) throw UpdateException("Checksum file unavailable (HTTP ${conn.responseCode}).")
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally { conn.disconnect() }
        } catch (e: UpdateException) { file.delete(); throw e
        } catch (e: Exception) { file.delete(); throw UpdateException("Could not fetch the checksum file, so the update was not accepted.") }
        val expected = text.lineSequence()
            .map { it.trim().split(Regex("\\s+"), limit = 2) }
            .firstOrNull { it.size == 2 && it[1].trimStart('*') == apkName }
            ?.get(0)?.lowercase()
            ?: run { file.delete(); throw UpdateException("The checksum file has no entry for $apkName.") }
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        if (actual != expected) {
            file.delete()
            throw UpdateException("Downloaded file is corrupted (checksum mismatch). Please try again.")
        }
    }

    /**
     * Android 9 and 10 read the certificates of an APK file only when GET_SIGNATURES is set, even though
     * GET_SIGNING_CERTIFICATES is what fills `signingInfo`: without both every good update is rejected.
     */
    @Suppress("DEPRECATION")
    internal fun signatureFlags(sdk: Int): Int =
        if (sdk >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        else PackageManager.GET_SIGNATURES

    /** The file must be this app (same package, newer version, same signing certificate) before it reaches the installer. */
    @Suppress("DEPRECATION")
    private fun preflight(context: Context, file: File) {
        val pm = context.packageManager
        val flags = signatureFlags(Build.VERSION.SDK_INT)
        val archive = pm.getPackageArchiveInfo(file.path, flags)
        val own = pm.getPackageInfo(context.packageName, flags)
        fun fail(msg: String): Nothing { file.delete(); throw UpdateException(msg) }
        if (archive == null) fail("The downloaded file is not a valid app package.")
        // Debug builds carry a ".debug" suffix; releases must match the installed package exactly.
        if (archive.packageName != context.packageName) fail("The downloaded file belongs to a different app.")
        val newCode = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        val oldCode = if (Build.VERSION.SDK_INT >= 28) own.longVersionCode else own.versionCode.toLong()
        if (newCode <= oldCode) fail("The downloaded version is not newer than the installed one.")
        fun certs(i: android.content.pm.PackageInfo): Set<String> {
            val sigs = (if (Build.VERSION.SDK_INT >= 28) i.signingInfo?.apkContentsSigners else null) ?: i.signatures
            return sigs?.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }?.toSet() ?: emptySet()
        }
        val a = certs(archive); val o = certs(own)
        if (a.isEmpty() || o.isEmpty() || a.intersect(o).isEmpty()) fail("The downloaded file is signed by a different key.")
    }

    /** Compares dotted numeric versions; non-numeric suffixes (e.g. "-beta") are ignored. */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.substringBefore('-').substringBefore('+').split('.').map { it.toIntOrNull() ?: 0 }
        val pa = parts(a); val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val c = pa.getOrElse(i) { 0 }.compareTo(pb.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }
}
