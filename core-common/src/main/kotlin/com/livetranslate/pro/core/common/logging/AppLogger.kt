package com.livetranslate.pro.core.common.logging

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

data class LogRecord(
    val timestamp: String,
    val level: String,
    val tag: String,
    val message: String
)

/**
 * Privacy-first rotating logger:
 * - Never writes spoken text / translations to disk or Logcat unless user explicitly enables `allowSpeechLogging`.
 * - Keeps an in-memory ring buffer (250 entries) for the Diagnostics screen and rotates 2 x 256 KB log files.
 */
@Singleton
class AppLogger @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val lock = Any()
    private val buffer = ArrayDeque<LogRecord>(MAX_RING_ENTRIES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val _recentLogs = MutableStateFlow<List<LogRecord>>(emptyList())
    val recentLogs: StateFlow<List<LogRecord>> = _recentLogs.asStateFlow()

    @Volatile
    var allowSpeechLogging: Boolean = false

    fun i(tag: String, message: String) = append("INFO", tag, message)
    fun w(tag: String, message: String) = append("WARN", tag, message)
    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val full = if (throwable != null) "$message (${throwable.javaClass.simpleName}: ${throwable.message})" else message
        append("ERROR", tag, full)
    }

    fun speechDebug(tag: String, redactedSummary: String, rawSpeechText: String) {
        if (allowSpeechLogging) {
            append("SPEECH", tag, "$redactedSummary | text=\"$rawSpeechText\"")
        } else {
            append("INFO", tag, redactedSummary)
        }
    }

    fun clearLogs() {
        synchronized(lock) {
            buffer.clear()
            _recentLogs.value = emptyList()
            runCatching {
                logFile(0).delete()
                logFile(1).delete()
            }
        }
    }

    private fun append(level: String, tag: String, message: String) {
        val ts = synchronized(timeFormat) { timeFormat.format(Date()) }
        val record = LogRecord(ts, level, tag, message)
        when (level) {
            "ERROR" -> Log.e("LTP/$tag", message)
            "WARN" -> Log.w("LTP/$tag", message)
            else -> Log.i("LTP/$tag", message)
        }
        synchronized(lock) {
            if (buffer.size >= MAX_RING_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(record)
            _recentLogs.value = buffer.toList()
            writeRotatingFile("$ts [$level] [$tag] $message\n")
        }
    }

    private fun writeRotatingFile(line: String) {
        runCatching {
            val active = logFile(0)
            active.parentFile?.mkdirs()
            if (active.exists() && active.length() > MAX_FILE_BYTES) {
                val archive = logFile(1)
                if (archive.exists()) archive.delete()
                active.renameTo(archive)
            }
            active.appendText(line)
        }
    }

    private fun logFile(index: Int): File =
        File(context.filesDir, "logs/livetranslate_$index.log")

    companion object {
        private const val MAX_RING_ENTRIES = 250
        private const val MAX_FILE_BYTES = 256L * 1024L
    }
}
