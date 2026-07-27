package com.wifichat.data

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * FileLogger — writes server/mesh/hub logs to a file on disk.
 *
 * Usage:
 *   FileLogger.init(context)
 *   FileLogger.i("TAG", "message")   // info
 *   FileLogger.w("TAG", "message")   // warning
 *   FileLogger.e("TAG", "message")   // error
 *   FileLogger.d("TAG", "message")   // debug
 *
 * Logs are stored in: /data/data/com.wifichat/files/logs/server.log
 * The file is rotated when it exceeds MAX_FILE_SIZE bytes.
 *
 * How to access logs:
 *   1. Use "Share Logs" button in the sidebar to share via any app
 *   2. Use `adb pull /data/data/com.wifichat/files/logs/server.log .` from a computer
 *   3. Use the /logs slash command in chat to view recent entries inline
 */
object FileLogger {
    private const val TAG = "FileLogger"
    private const val LOG_DIR = "logs"
    private const val LOG_FILE = "server.log"
    private const val OLD_LOG_FILE = "server.old.log"
    private const val MAX_FILE_SIZE = 5 * 1024 * 1024L // 5 MB
    private const val MAX_IN_MEMORY_LINES = 500

    private var logFile: File? = null
    private var writer: PrintWriter? = null
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val queue = ConcurrentLinkedQueue<String>()
    private val running = AtomicBoolean(false)
    private var writerThread: Thread? = null

    // In-memory ring buffer for recent logs (viewable via /logs command)
    private val recentLogs = LinkedList<String>()
    private val recentLock = Any()

    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        val dir = File(context.filesDir, LOG_DIR)
        if (!dir.exists()) dir.mkdirs()

        logFile = File(dir, LOG_FILE)
        try {
            writer = PrintWriter(FileWriter(logFile, true), true)
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to open log file", e)
            return
        }

        running.set(true)
        writerThread = thread(name = "FileLogger-Writer", isDaemon = true) {
            while (running.get()) {
                val line = queue.poll()
                if (line != null) {
                    try {
                        writer?.println(line)
                        rotateIfNeeded()
                    } catch (e: Exception) {
                        // Silently skip
                    }
                } else {
                    Thread.sleep(50)
                }
            }
        }

        val startMsg = "=== WiFi Chat Server Log Started at ${dateFormat.format(Date())} ==="
        queue.add(startMsg)
        android.util.Log.i(TAG, "FileLogger initialized: ${logFile?.absolutePath}")
    }

    fun destroy() {
        running.set(false)
        writerThread?.join(2000)
        try {
            writer?.flush()
            writer?.close()
        } catch (_: Exception) {}
        writer = null
    }

    fun i(tag: String, msg: String) {
        log("I", tag, msg)
        android.util.Log.i(tag, msg)
    }

    fun w(tag: String, msg: String) {
        log("W", tag, msg)
        android.util.Log.w(tag, msg)
    }

    fun e(tag: String, msg: String, throwable: Throwable? = null) {
        log("E", tag, if (throwable != null) "$msg: ${throwable.message}" else msg)
        android.util.Log.e(tag, msg, throwable)
    }

    fun d(tag: String, msg: String) {
        log("D", tag, msg)
        android.util.Log.d(tag, msg)
    }

    private fun log(level: String, tag: String, msg: String) {
        val ts = dateFormat.format(Date())
        val line = "$ts $level/$tag: $msg"
        queue.add(line)

        synchronized(recentLock) {
            recentLogs.add(line)
            while (recentLogs.size > MAX_IN_MEMORY_LINES) {
                recentLogs.removeFirst()
            }
        }
    }

    private fun rotateIfNeeded() {
        val file = logFile ?: return
        if (file.length() > MAX_FILE_SIZE) {
            try {
                writer?.flush()
                writer?.close()
                val oldFile = File(file.parentFile, OLD_LOG_FILE)
                if (oldFile.exists()) oldFile.delete()
                file.renameTo(oldFile)
                logFile = File(file.parentFile, LOG_FILE)
                writer = PrintWriter(FileWriter(logFile, true), true)
                queue.add("=== Log rotated at ${dateFormat.format(Date())} ===")
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Log rotation failed", e)
            }
        }
    }

    /** Returns the last N log lines from the in-memory ring buffer */
    fun getRecentLogs(count: Int = 50): List<String> {
        synchronized(recentLock) {
            val n = minOf(count, recentLogs.size)
            return recentLogs.takeLast(n)
        }
    }

    /** Returns the full log file path for sharing */
    fun getLogFilePath(): String? = logFile?.absolutePath

    /** Returns log file content as a string (truncated to last 100KB for display) */
    fun readLogFile(): String {
        val file = logFile ?: return "(No log file)"
        if (!file.exists()) return "(Log file not found)"
        return try {
            val bytes = file.readBytes()
            if (bytes.size > 100 * 1024) {
                "... (truncated, showing last 100KB) ...\n" +
                    String(bytes, bytes.size - 100 * 1024, 100 * 1024)
            } else {
                String(bytes)
            }
        } catch (e: Exception) {
            "(Error reading log: ${e.message})"
        }
    }

    /** Create a share intent for the log file */
    fun createShareIntent(context: Context): Intent? {
        val file = logFile ?: return null
        if (!file.exists()) return null

        // Flush pending writes
        try { writer?.flush() } catch (_: Exception) {}

        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "WiFi Chat Server Logs")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (e: Exception) {
            // Fallback: share log content as text
            android.util.Log.w(TAG, "FileProvider failed, sharing as text", e)
            val content = readLogFile()
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, content)
                putExtra(Intent.EXTRA_SUBJECT, "WiFi Chat Server Logs")
            }
        }
    }

    /** Get log file size in human-readable format */
    fun getLogFileSize(): String {
        val file = logFile ?: return "0 B"
        if (!file.exists()) return "0 B"
        val size = file.length()
        return when {
            size < 1024 -> "$size B"
            size < 1024 * 1024 -> "${size / 1024} KB"
            else -> "${size / (1024 * 1024)} MB"
        }
    }
}
