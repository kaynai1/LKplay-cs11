package com.shilapi.xcertplay.diagnostics

import android.content.Context

/**
 * Public entry point for installing the uncaught-exception recorder before a CarPlay session exists.
 *
 * [DiagnosticLog] is internal to `:shared`; the app module calls this from `DiPlayActivity.onCreate` so a
 * crash on a screen reached without a session (settings / diagnostics) still leaves a crash-last.txt.
 */
object CrashGuard {
    fun install(context: Context) {
        runCatching { DiagnosticLog.installCrashHandler(context) }
    }
}
