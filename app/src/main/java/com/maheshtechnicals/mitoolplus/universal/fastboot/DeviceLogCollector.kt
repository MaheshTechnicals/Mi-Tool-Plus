/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.fastboot

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class LogCollectionResult(
    val success: Boolean,
    val message: String,
    val fileName: String = "",
    val shareUri: Uri? = null,
    val capturedCount: Int = 0
)

object DeviceLogCollector {
    private enum class RootLogCommand(val command: String) {
        DMESG("dmesg"),
        LAST_KMSG("cat /proc/last_kmsg"),
        PSTORE("cat /sys/fs/pstore/*"),
        LSOF("lsof"),
        LSMOD("lsmod"),
        BLKID("blkid"),
        TOMBSTONES("""for f in /data/tombstones/tombstone_*; do if [ -f "${'$'}f" ]; then echo "=== ${'$'}f ==="; cat "${'$'}f"; fi; done | head -n 3500""")
    }

    private val credentialLine = Regex(
        """(?i)\b(authorization|cookie|password|passwd|access[_-]?token|refresh[_-]?token|auth[_-]?token|client[_-]?secret|api[_-]?key|serviceToken)\b\s*\]?[\s:="']"""
    )

    private fun cleanLog(text: String): String = text.lineSequence()
        .filterNot { it.contains("inaccessible or not found", true) || credentialLine.containsMatchIn(it) }
        // The bundle is shared with other people: mask serials, IMEI-like numbers and MAC addresses (audit A20).
        .map { com.maheshtechnicals.mitoolplus.universal.util.LogRedactor.redact(it) }
        .joinToString("\n").trim()


    suspend fun collectAndPackageLogs(
        context: Context,
        mode: FastbootMode,
        adbDevice: AdbUsbDevice?,
        fastbootDevice: FastbootDevice?,
        sessionLogs: List<String>,
        isCancelled: () -> Boolean,
        tryRoot: Boolean = false,
        onProgress: (label: String, percent: Int) -> Unit
    ): LogCollectionResult = withContext(Dispatchers.IO) {
        if (mode == FastbootMode.DISCONNECTED || mode == FastbootMode.RECONNECTING) {
            return@withContext LogCollectionResult(
                success = false,
                message = "No phone connected in OS ADB, Recovery ADB, Bootloader, or FastbootD."
            )
        }
        if (mode == FastbootMode.ADB_SIDELOAD) {
            return@withContext LogCollectionResult(
                success = false,
                message = "Device is in ADB Sideload mode (shell unavailable). Switch to Recovery ADB, OS ADB, Bootloader, or FastbootD."
            )
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val modeTag = mode.name.lowercase(Locale.US)
        val bundleName = "MiToolPlus_Logs_${modeTag}_$timestamp"
        val entries = linkedMapOf<String, String>()
        val capturedNames = mutableListOf<String>()
        var capturedOk = 0

        fun checkCancelled(): Boolean = isCancelled()

        suspend fun runAdbShell(
            fileName: String,
            cmd: String,
            progressLabel: String,
            percent: Int,
            timeoutMs: Long = 12000L
        ): String? {
            if (checkCancelled()) return null
            val adb = adbDevice ?: return null
            onProgress(progressLabel, percent)
            val (ok, out) = adb.executeCommand("shell:$cmd", timeoutMs = timeoutMs)
            val clean = cleanLog(out)
            val statusOnly = clean == "Command completed" || (!ok && clean.startsWith("Command "))
            if (clean.isNotEmpty() && !statusOnly) {
                entries[fileName] = clean + "\n"
                capturedNames.add(fileName)
                capturedOk++
                return clean
            }
            return null
        }

        suspend fun runFastbootQuery(
            fileName: String,
            command: String,
            progressLabel: String,
            percent: Int
        ) {
            if (checkCancelled()) return
            val fb = fastbootDevice ?: return
            onProgress(progressLabel, percent)
            val lines = mutableListOf<String>()
            val resp = fb.sendCommand(command, timeoutMs = 14000) { info ->
                if (info.isNotBlank()) lines.add(info)
            }
            if (resp.payload.isNotBlank()) {
                lines.add("${resp.type.name}: ${resp.payload}")
            } else {
                lines.add(resp.type.name)
            }
            val body = cleanLog(lines.joinToString("\n"))
            if (body.isNotEmpty()) {
                entries[fileName] = body + "\n"
                capturedNames.add(fileName)
                if (resp.isSuccess || lines.size > 1) capturedOk++
            }
        }

        if (mode == FastbootMode.ADB || mode == FastbootMode.ADB_RECOVERY) {
            val adb = adbDevice
            if (adb == null || !adb.isConnected) {
                return@withContext LogCollectionResult(
                    success = false,
                    message = "ADB connection lost before log capture."
                )
            }

            suspend fun probeSuBinary(): Boolean {
                if (!tryRoot || checkCancelled()) return false
                onProgress("Checking root access…", 5)
                val (ok, output) = adb.executeCommand("shell:su -c id 2>/dev/null", timeoutMs = 8000L)
                return ok && Regex("""\buid=0\b""").containsMatchIn(output)
            }

            val rootAvailable = probeSuBinary()
            fun withRootFallback(command: RootLogCommand): String {
                val normal = command.command
                val quoted = normal.replace("'", "'\"'\"'")
                return if (rootAvailable) "($normal 2>/dev/null || su -c '$quoted' 2>/dev/null)" else "($normal 2>/dev/null)"
            }

            runAdbShell(
                "recovery.log",
                "for p in /tmp/recovery.log /cache/recovery/last_log /cache/recovery/last_kmsg; do " +
                    "if [ -r \"\$p\" ]; then echo \"=== \$p ===\"; cat \"\$p\"; fi; done",
                "Pulling recovery.log & last_log...",
                10,
                timeoutMs = 14000L
            )

            val logcatText = runAdbShell(
                "logcat.log",
                "logcat -b main,system,crash,events,kernel -d -v threadtime -t 3000 2>/dev/null || " +
                    "logcat -b main,system,crash -d -v threadtime -t 2500 2>/dev/null || logcat -d -v threadtime -t 2500 2>&1",
                "Capturing logcat...",
                18,
                timeoutMs = 18000L
            ) ?: ""

            val dmesgText = runAdbShell(
                "dmesg.log",
                withRootFallback(RootLogCommand.DMESG) + " || logcat -b kernel -d -v threadtime -t 2500 2>/dev/null",
                "Capturing kernel dmesg...",
                28,
                timeoutMs = 16000L
            ) ?: ""

            if (dmesgText.isNotEmpty()) {
                val fsRx = Regex("ext4|f2fs|vfat|fat|erofs", RegexOption.IGNORE_CASE)
                val fsLines = dmesgText.lines().filter { fsRx.containsMatchIn(it) }
                entries["fs_errors.log"] = (if (fsLines.isEmpty()) "(no ext4/f2fs/fat lines in dmesg)" else fsLines.joinToString("\n")) + "\n"
                capturedNames.add("fs_errors.log")

                val issueRx = Regex("panic|error|fail|oops|bug:", RegexOption.IGNORE_CASE)
                val issueLines = dmesgText.lines().filter { issueRx.containsMatchIn(it) }
                entries["kernel_issues.log"] = (if (issueLines.isEmpty()) "(no panic/error/fail lines in dmesg)" else issueLines.joinToString("\n")) + "\n"
                capturedNames.add("kernel_issues.log")
            }

            runAdbShell(
                "last_boot.log",
                withRootFallback(RootLogCommand.LAST_KMSG) + "; echo '--- PSTORE ---'; " +
                    withRootFallback(RootLogCommand.PSTORE),
                "Capturing last_boot & pstore...",
                36,
                timeoutMs = 14000L
            )

            val adbSteps = listOf(
                Triple("props.log", "getprop", 42),
                Triple("ps.log", "ps -A 2>/dev/null || ps -ef 2>/dev/null || ps", 47),
                Triple("mount.log", "mount", 52),
                Triple("df.log", "df -h", 56),
                Triple("lsof.log", withRootFallback(RootLogCommand.LSOF), 61),
                Triple("lsmod.log", withRootFallback(RootLogCommand.LSMOD), 65),
                Triple("selinux.log", "getenforce 2>/dev/null || cat /sys/fs/selinux/enforce 2>/dev/null", 68),
                Triple("block_devices.log", "ls -la /dev/block/ 2>&1; echo '--- by-name ---'; ls -la /dev/block/by-name/ /dev/block/bootdevice/by-name/ 2>&1", 72),
                Triple("blkid.log", withRootFallback(RootLogCommand.BLKID), 75),
                Triple("init_status.log", "(ps -A 2>/dev/null || ps) | grep -i init", 78),
                Triple("crashdumps.log", "(ps -A 2>/dev/null || ps) | grep -i crash_dump", 81),
                Triple("zygote_pid.log", "pidof zygote zygote64 2>&1", 84),
                Triple("dumpsys_summary.log", "dumpsys -l 2>/dev/null; echo '--- BATTERY ---'; dumpsys battery 2>/dev/null", 85)
            )
            for ((fname, shCmd, pct) in adbSteps) {
                if (checkCancelled()) break
                runAdbShell(fname, shCmd, "Collecting $fname...", pct, timeoutMs = 11000L)
            }

            val sfPidRaw = runAdbShell(
                "surfaceflinger_pid.log",
                "pidof surfaceflinger 2>&1",
                "Checking surfaceflinger PID...",
                86,
                timeoutMs = 8000L
            ).orEmpty()

            runAdbShell(
                "tombstones.log",
                if (rootAvailable) "su -c '${RootLogCommand.TOMBSTONES.command}' 2>/dev/null"
                    else RootLogCommand.TOMBSTONES.command + " 2>/dev/null",
                "Checking tombstones (/data/tombstones)...",
                90,
                timeoutMs = 16000L
            )

            val pidMatch = Regex("\\b(\\d+)\\b").find(sfPidRaw)
            if (pidMatch != null && mode == FastbootMode.ADB && !checkCancelled()) {
                val sfPid = pidMatch.groupValues[1]
                runAdbShell(
                    "debuggerd_surfaceflinger.log",
                    "debuggerd $sfPid 2>/dev/null",
                    "Capturing debuggerd ($sfPid)...",
                    93,
                    timeoutMs = 12000L
                )

            }
            if (logcatText.isEmpty() && dmesgText.isEmpty() && capturedOk == 0) {
                UniLogger.log("Grab logs: device returned no output in ${mode.name}")
            }
        } else if (mode.isBootloaderOrFastbootd) {
            val fb = fastbootDevice
            if (fb == null || !fb.isConnected) {
                return@withContext LogCollectionResult(
                    success = false,
                    message = "Fastboot connection lost before log capture."
                )
            }
            runFastbootQuery("fastboot_getvar_all.log", "getvar:all", "Reading fastboot getvar:all...", 25)
            runFastbootQuery("fastboot_userspace_snapshot.log", "getvar:is-userspace", "Checking FastbootD state...", 45)
            runFastbootQuery("fastboot_snapshot_status.log", "getvar:snapshot-update-status", "Checking snapshot status...", 60)
            runFastbootQuery("fastboot_oem_device_info.log", "oem device-info", "Reading OEM device-info...", 75)
            runFastbootQuery("fastboot_oem_dmesg.log", "oem dmesg", "Reading OEM dmesg...", 88)
            runFastbootQuery("fastboot_oem_last_dmesg.log", "oem last_dmesg", "Reading OEM last_dmesg...", 94)
        }

        if (checkCancelled()) {
            return@withContext LogCollectionResult(success = false, message = "Log capture cancelled.")
        }

        onProgress("Packing ZIP bundle...", 97)
        entries["00_summary.txt"] = buildString {
            appendLine("Mi Tool Plus — Diagnostic Log Bundle")
            appendLine("Timestamp: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())}")
            appendLine("Host Phone: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
            appendLine("Target Mode: ${mode.name}")
            appendLine("Collected Sections: $capturedOk")
            appendLine()
            appendLine("Files:")
            capturedNames.forEach { appendLine("- $it") }
        }
        if (sessionLogs.isNotEmpty()) {
            entries["session.log"] = cleanLog(sessionLogs.joinToString("\n")) + "\n"
        }

        val zipFileName = "$bundleName.zip"
        val shareDir = File(context.cacheDir, "shared_logs").apply { if (!exists()) mkdirs() }
        val shareZipFile = File(shareDir, zipFileName)
        ZipOutputStream(BufferedOutputStream(FileOutputStream(shareZipFile))).use { zos ->
            for ((name, text) in entries) {
                zos.putNextEntry(ZipEntry("$bundleName/$name"))
                zos.write(text.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }

        // Export copy to Downloads/MiToolPlus/logs/
        var exportedDesc = "Downloads/MiToolPlus/logs/$zipFileName"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, zipFileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MiToolPlus/logs")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (itemUri != null) {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        shareZipFile.inputStream().use { inp -> inp.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(itemUri, values, null, null)
                }
            } else {
                @Suppress("DEPRECATION")
                val pubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MiToolPlus/logs")
                pubDir.mkdirs()
                shareZipFile.copyTo(File(pubDir, zipFileName), overwrite = true)
            }
        } catch (e: Exception) {
            exportedDesc = shareZipFile.name
            UniLogger.logError("Public Downloads mirror skipped, cached copy ready", e)
        }

        val shareUri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareZipFile)
        } catch (_: Exception) {
            null
        }

        onProgress("Log bundle ready", 100)
        if (capturedOk == 0) {
            return@withContext LogCollectionResult(
                success = false,
                message = "Target blocked all log queries. Saved host log -> $exportedDesc",
                fileName = zipFileName,
                shareUri = shareUri,
                capturedCount = 0
            )
        }

        LogCollectionResult(
            success = true,
            message = "Saved $capturedOk logs -> $exportedDesc",
            fileName = zipFileName,
            shareUri = shareUri,
            capturedCount = capturedOk
        )
    }
}
