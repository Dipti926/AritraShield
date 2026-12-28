package com.aritrashield.app.engine

import android.content.Context
import android.util.Log
import com.aritrashield.app.data.model.DiagLogItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * In-app crash and VPN exception logger so stack traces and startup errors are
 * visible directly inside the Diagnostics UI without needing ADB.
 */
object AppCrashLogger {
    private const val TAG = "AppCrashLogger"
    private const val CRASH_FILE_NAME = "last_crash.log"
    private const val MAX_EVENTS = 60
    private const val MAX_TRACE_CHARS = 12_000

    @Volatile
    private var crashFile: File? = null

    @Volatile
    private var installed = false

    private val eventIdSeq = AtomicLong(100_000L)

    private val _lastCrashTrace = MutableStateFlow<String?>(null)
    val lastCrashTrace: StateFlow<String?> = _lastCrashTrace.asStateFlow()

    private val _events = MutableStateFlow<List<DiagLogItem>>(emptyList())
    val events: StateFlow<List<DiagLogItem>> = _events.asStateFlow()

    fun init(context: Context) {
        val file = File(context.applicationContext.filesDir, CRASH_FILE_NAME)
        crashFile = file

        runCatching {
            if (file.exists()) {
                val saved = file.readText().take(MAX_TRACE_CHARS).trim()
                if (saved.isNotEmpty()) {
                    _lastCrashTrace.value = saved
                }
            }
        }

        if (!installed) {
            synchronized(this) {
                if (!installed) {
                    val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
                    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                        runCatching {
                            val trace = formatTrace("UNCAUGHT [${thread.name}]", throwable)
                            writeTraceSync(trace)
                            Log.e(TAG, trace)
                        }
                        previousHandler?.uncaughtException(thread, throwable)
                    }
                    installed = true
                }
            }
        }
    }

    fun recordEvent(level: String, tag: String, message: String) {
        val item = DiagLogItem(
            id = eventIdSeq.getAndIncrement(),
            level = level,
            tag = tag,
            message = message,
            timestamp = System.currentTimeMillis()
        )
        _events.update { cur -> (listOf(item) + cur).take(MAX_EVENTS) }
    }

    fun recordException(tag: String, message: String, throwable: Throwable) {
        Log.e(tag, message, throwable)
        val detail = throwable.message?.takeIf { it.isNotBlank() } ?: throwable::class.java.simpleName
        recordEvent("ERROR", tag, "$message: $detail")
        val trace = formatTrace("$tag: $message", throwable)
        _lastCrashTrace.value = trace
        writeTraceSync(trace)
    }

    fun clearCrashLog() {
        _lastCrashTrace.value = null
        runCatching { crashFile?.delete() }
    }

    private fun writeTraceSync(trace: String) {
        runCatching {
            crashFile?.writeText(trace.take(MAX_TRACE_CHARS))
        }
    }

    private fun formatTrace(header: String, throwable: Throwable): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val sw = StringWriter()
        sw.appendLine("[$ts] $header")
        throwable.printStackTrace(PrintWriter(sw))
        return sw.toString().take(MAX_TRACE_CHARS)
    }
}
