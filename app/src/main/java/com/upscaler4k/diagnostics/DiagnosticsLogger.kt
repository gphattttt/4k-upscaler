package com.upscaler4k.diagnostics

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-memory ring buffer logger for technical diagnostics (keeps last [MAX_LINES] lines).
 *
 * Privacy guarantee: never log image filenames, file paths, URIs, or personal data.
 */
object DiagnosticsLogger {

    const val MAX_LINES = 50

    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private var lastErrorSummary: String? = null

    private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    private val uriOrPathRegex = Regex(
        pattern = """(content://\S+|file://\S+|document:\S+|msf:\S+|/[A-Za-z0-9._\-/]+(?:/[A-Za-z0-9._\-]+)+|[A-Za-z]:\\[^\s]+)""",
        option = RegexOption.IGNORE_CASE
    )

    fun logEvent(
        event: String,
        model: String? = null,
        tileSize: Int? = null,
        backendMode: String? = null,
        ret: Int? = null,
        detail: String? = null
    ) {
        val parts = ArrayList<String>(6)
        parts.add(sanitize(event))
        if (!model.isNullOrBlank()) {
            parts.add("model=${sanitize(model)}")
        }
        if (tileSize != null) {
            parts.add("tileSize=$tileSize")
        }
        if (!backendMode.isNullOrBlank()) {
            parts.add("mode=${sanitize(backendMode)}")
        }
        if (ret != null) {
            parts.add("ret=$ret")
        }
        if (!detail.isNullOrBlank()) {
            parts.add(sanitize(detail))
        }
        appendLine(parts.joinToString(" | "))
    }

    fun logNativeLine(nativeLine: String) {
        val cleaned = sanitize(nativeLine)
        if (cleaned.isNotEmpty()) {
            appendLine("[native] $cleaned")
        }
    }

    fun logError(
        event: String,
        model: String? = null,
        tileSize: Int? = null,
        backendMode: String? = null,
        ret: Int? = null,
        throwable: Throwable? = null,
        detail: String? = null
    ) {
        val errorText = buildString {
            if (throwable != null) {
                append(throwable.javaClass.simpleName)
                val safeMsg = throwable.message?.let { sanitize(it) }.orEmpty()
                if (safeMsg.isNotEmpty()) {
                    append(": ")
                    append(safeMsg.take(180))
                }
            }
            if (!detail.isNullOrBlank()) {
                if (isNotEmpty()) append(" | ")
                append(sanitize(detail).take(180))
            }
        }.ifEmpty { "unknown error" }

        val parts = ArrayList<String>(6)
        parts.add("ERROR:${sanitize(event)}")
        if (!model.isNullOrBlank()) {
            parts.add("model=${sanitize(model)}")
        }
        if (tileSize != null) {
            parts.add("tileSize=$tileSize")
        }
        if (!backendMode.isNullOrBlank()) {
            parts.add("mode=${sanitize(backendMode)}")
        }
        if (ret != null) {
            parts.add("ret=$ret")
        }
        parts.add(errorText)

        val line = parts.joinToString(" | ")
        synchronized(lock) {
            lastErrorSummary = "[${nowTimestamp()}] $line"
            appendLocked(line)
        }
    }

    fun getRecentLines(): List<String> = synchronized(lock) {
        buffer.toList()
    }

    fun getLastError(): String? = synchronized(lock) {
        lastErrorSummary
    }

    fun normalizeBackendMode(rawBackendInfo: String?): String {
        val value = rawBackendInfo.orEmpty()
        return when {
            value.contains("CPU", ignoreCase = true) -> "CPU fallback"
            value.contains("FP32", ignoreCase = true) -> "Vulkan FP32"
            value.contains("FP16", ignoreCase = true) -> "Vulkan FP16"
            value.contains("Vulkan", ignoreCase = true) -> "Vulkan FP16"
            else -> value.ifBlank { "unknown" }
        }
    }

    private fun appendLine(content: String) {
        synchronized(lock) {
            appendLocked(content)
        }
    }

    private fun appendLocked(content: String) {
        if (buffer.size >= MAX_LINES) {
            buffer.removeFirst()
        }
        buffer.addLast("[${nowTimestamp()}] $content")
    }

    private fun nowTimestamp(): String {
        return timeFormat.get()?.format(Date()) ?: "00:00:00.000"
    }

    private fun sanitize(input: String): String {
        val singleLine = input
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
        return uriOrPathRegex.replace(singleLine, "<redacted>")
    }
}
