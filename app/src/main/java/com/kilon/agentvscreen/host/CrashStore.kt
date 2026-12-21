package com.kilon.agentvscreen.host

import android.content.Context
import com.kilon.agentvscreen.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Synchronous persistent store for the last fatal uncaught crash in this app process.
 *
 * `ExitInfo` only reports "crash (pid ...)" after restart, and `AppLogger` can roll off or miss a final flush right
 * before the JVM dies. Writing the scrubbed exception class, message, and top stack frames with `commit()` ensures
 * crash feedback reports always carry an actionable stack trace after restart.
 */
object CrashStore {
    private const val PREFS = "avs_last_crash"
    private const val K_AT = "at_ms"
    private const val K_VER = "version"
    private const val K_THREAD = "thread"
    private const val K_SUMMARY = "summary"
    private const val K_TRACE = "trace"
    const val RECENT_MS = 72L * 3_600_000L

    data class CrashRecord(
        val atMs: Long,
        val version: String,
        val thread: String,
        val summary: String,
        val trace: String,
    ) {
        fun ageRecent(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = RECENT_MS): Boolean =
            atMs > 0L && nowMs >= atMs && (nowMs - atMs) <= maxAgeMs

        fun oneLine(): String {
            val at = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date(atMs))
            return "$at [$version] thread=$thread $summary"
        }

        fun formatted(maxTraceLines: Int = 18): String = buildString {
            appendLine(oneLine())
            trace.lineSequence().take(maxTraceLines).forEach { appendLine("  $it") }
        }.trimEnd()
    }

    @Volatile private var app: Context? = null

    fun init(ctx: Context) {
        app = ctx.applicationContext
    }

    /** Persist a fatal crash synchronously (`commit`) right before the default handler terminates the process. */
    fun recordFatal(threadName: String, throwable: Throwable, ctx: Context? = app, nowMs: Long = System.currentTimeMillis()) {
        val c = ctx?.applicationContext ?: return
        val summary = LogDigest.scrub("${throwable.javaClass.name}: ${throwable.message?.take(220) ?: ""}").trim()
        val trace = throwable.stackTraceToString()
            .lineSequence()
            .take(18)
            .joinToString("\n") { LogDigest.scrub(it) }
            .take(1_800)
        runCatching {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_AT, nowMs)
                .putString(K_VER, BuildConfig.VERSION_NAME)
                .putString(K_THREAD, threadName.take(40))
                .putString(K_SUMMARY, summary)
                .putString(K_TRACE, trace)
                .commit()
        }
    }

    fun latest(ctx: Context? = app): CrashRecord? {
        val c = ctx?.applicationContext ?: return null
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = p.getLong(K_AT, 0L)
        val summary = p.getString(K_SUMMARY, null)?.takeIf { it.isNotBlank() } ?: return null
        return CrashRecord(
            atMs = at,
            version = p.getString(K_VER, "") ?: "",
            thread = p.getString(K_THREAD, "?") ?: "?",
            summary = summary,
            trace = p.getString(K_TRACE, "") ?: "",
        )
    }

    fun clear(ctx: Context? = app) {
        val c = ctx?.applicationContext ?: return
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }
}
