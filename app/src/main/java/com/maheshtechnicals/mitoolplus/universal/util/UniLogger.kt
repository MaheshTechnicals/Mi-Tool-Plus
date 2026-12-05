/*
 * Portions Copyright 2026 sid_imp (Leaf Flasher)
 * Licensed under the Apache License, Version 2.0
 */
package com.maheshtechnicals.mitoolplus.universal.util

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.maheshtechnicals.mitoolplus.BuildConfig
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object UniLogger {
    private const val TAG = "UniLogger"
    private const val MAX_MEMORY_LINES = 10000

    private val logBuffer = mutableListOf<String>()
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val fileDateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    @Volatile
    private var logFileWriter: PrintWriter? = null

    @Volatile
    private var currentLogFile: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            if (currentLogFile != null) return
            try {
                val logDir = File(context.getExternalFilesDir(null) ?: context.cacheDir, "logs")
                if (!logDir.exists()) logDir.mkdirs()
                val file = File(logDir, "mitoolplus_latest.log")
                currentLogFile = file
                logFileWriter = PrintWriter(FileWriter(file, true), true)
                log("UniLogger initialized. Session started at ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
                log("Host Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) [Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT}]")
            } catch (e: Exception) {
                Log.e(TAG, "Failed initializing log file", e)
            }
        }
    }

    fun log(message: String) {
        val timestamp = timeFormat.format(Date())
        val entry = "[$timestamp] $message"
        Log.i(TAG, message)

        synchronized(lock) {
            if (logBuffer.size >= MAX_MEMORY_LINES) {
                logBuffer.removeAt(0)
            }
            logBuffer.add(entry)
            try {
                logFileWriter?.println(entry)
            } catch (_: Exception) {}
        }
    }

    fun logError(message: String, throwable: Throwable? = null) {
        val timestamp = timeFormat.format(Date())
        val entry = "[$timestamp] ERROR: $message" + (throwable?.let { "\n" + Log.getStackTraceString(it) } ?: "")
        Log.e(TAG, message, throwable)

        synchronized(lock) {
            if (logBuffer.size >= MAX_MEMORY_LINES) {
                logBuffer.removeAt(0)
            }
            logBuffer.add(entry)
            try {
                logFileWriter?.println(entry)
            } catch (_: Exception) {}
        }
    }

    fun getAllLogs(): List<String> {
        synchronized(lock) {
            return ArrayList(logBuffer)
        }
    }

    fun clear() {
        synchronized(lock) {
            logBuffer.clear()
            try {
                currentLogFile?.writeText("")
            } catch (_: Exception) {}
        }
    }

    fun shareLogFile(context: Context) {
        try {
            val timestamp = fileDateFormat.format(Date())
            val exportDir = File(context.cacheDir, "shared_logs").apply { if (!exists()) mkdirs() }
            val exportFile = File(exportDir, "mitoolplus_log_$timestamp.txt")

            val allLines = getAllLogs()
            val header = buildString {
                appendLine("================================================================================")
                appendLine("                    MI TOOL PLUS COMPREHENSIVE DIAGNOSTIC LOG                   ")
                appendLine("================================================================================")
                appendLine("Date: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())}")
                appendLine("Host Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
                appendLine("Android OS: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                appendLine("App Version: ${BuildConfig.VERSION_NAME}")
                appendLine("Total Log Entries: ${allLines.size}")
                appendLine("================================================================================")
                appendLine()
            }

            val fullText = header + allLines.joinToString("\n")
            exportFile.writeText(fullText)

            runCatching {
                @Suppress("DEPRECATION")
                val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (dl != null && dl.exists() && dl.isDirectory) {
                    File(dl, exportFile.name).writeText(fullText)
                }
            }

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                exportFile
            )

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Mi Tool Plus Log: ${exportFile.name}")
                putExtra(Intent.EXTRA_TEXT, "Mi Tool Plus diagnostic log attached.")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            val chooser = Intent.createChooser(shareIntent, "Share Mi Tool Plus Log").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to share log file", e)
            Toast.makeText(context, "Could not share log file: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
