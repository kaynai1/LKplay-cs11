package com.shilapi.xcertplay.diagnostics

import android.content.Context
import java.io.RandomAccessFile

/**
 * Public entry points to the crash/audio diagnostics kept in `:shared` (the app module cannot see the
 * internal [DiagnosticLog]).
 */
object CrashGuard {
    fun install(context: Context) {
        runCatching { DiagnosticLog.installCrashHandler(context) }
    }

    /**
     * The tail of this session's diagnostic log, filtered to microphone / audio lines.
     *
     * Shown on the home page so a car-side call test can be screenshotted without adb or a file manager.
     */
    fun recentAudioDiagnostics(maxLines: Int = 14): String? = runCatching {
        val file = DiagnosticLog.currentFile()?.takeIf { it.isFile }
            ?: java.io.File("/sdcard/DiPlay/logs").listFiles()?.filter { it.isFile && it.name.endsWith(".log") }
                ?.maxByOrNull { it.lastModified() }
            ?: return@runCatching null
        val length = file.length()
        if (length <= 0L) return@runCatching null
        val start = (length - 64 * 1024L).coerceAtLeast(0L)
        val bytes = ByteArray((length - start).toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(bytes)
        }
        val lines = String(bytes, Charsets.UTF_8).lineSequence()
            .filter { line ->
                line.contains("Microphone") || line.contains("microphone") ||
                    line.contains("Audio:") || line.contains("audio mode") || line.contains("focus ") ||
                    line.contains("RouteGuidance") || line.contains("cluster artwork")
            }
            .toList()
        if (lines.isEmpty()) null else lines.takeLast(maxLines).joinToString("\n")
    }.getOrNull()
}
