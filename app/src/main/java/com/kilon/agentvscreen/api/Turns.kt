package com.kilon.agentvscreen.api

import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.tr

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.kilon.agentvscreen.core.BackgroundOperation

/**
 * A caller's "turn" without a chat to tell us: a session is busy from its first command until it has been quiet for
 * [quietMs] (default 3 minutes, set in the app), or until it says `vscreen done`. Inside that window the screen stays
 * awake, the recording track runs (so the next 【这段时间】 covers the caller's thinking time) and a user takeover is
 * kept. After it the screen idles exactly as it did between Minis chat turns: paused to save power, released after the
 * idle TTL, and another session may take it over (page kept).
 */
object Turns {
    @Volatile var quietMs: Long = 180_000L
    private val main by lazy { Handler(Looper.getMainLooper()) }
    internal class Turn(val sid: String) { var running = 0 }
    private val active = HashMap<String, Turn>()
    private val enders = HashMap<String, Runnable>()
    private val quietSince = HashMap<String, Long>()
    private val doneAsked = HashSet<String>()
    private val turns = HashMap<String, Int>()

    init {
        BackgroundOperation.describeOwner = { sid -> describe(sid) }
        BackgroundOperation.ownerFreesInMs = { sid -> leftMs(sid) }
    }

    /** 2.0.0-beta3 (3.8): completed command turns in [sid] so far. */
    fun turnOf(sid: String): Int = synchronized(this) { turns[sid] ?: 0 }

    /** Increment and return the turn count for [sid] when a command returns. */
    fun bumpTurn(sid: String): Int = synchronized(this) {
        val next = (turns[sid] ?: 0) + 1
        turns[sid] = next
        next
    }

    fun resetTurn(sid: String) { synchronized(this) { turns.remove(sid) } }

    internal fun resetTurnsForTest() { synchronized(this) { turns.clear() } }

    /** True while [sid] has an active turn (in-flight command or within its quiet window). */
    fun isActive(sid: String): Boolean = synchronized(this) { sid in active }

    internal fun begin(sid: String) = beginCommand(sid, passive = false)

    /** Passive reads only join an existing turn. Keep its identity across asynchronous completion. */
    internal fun beginCommand(sid: String, passive: Boolean): Turn? {
        val start: Boolean
        val turn = synchronized(this) {
            start = sid !in active
            if (passive && start) return null
            enders.remove(sid)?.let { main.removeCallbacks(it) }
            quietSince.remove(sid)
            active.getOrPut(sid) { Turn(sid) }.also {
                it.running++
                BackgroundOperation.commandsInFlight++
            }
        }
        if (start || !BackgroundOperation.isTaskActive(sid)) BackgroundOperation.onTaskStarted(sid)
        return turn
    }

    internal fun endCommand(turn: Turn?) {
        val sid = turn?.sid ?: return
        val now = synchronized(this) {
            // A force-finished command cannot extend (or decrement) a new turn of the same session.
            if (active[sid] !== turn) return
            BackgroundOperation.commandsInFlight--
            if (--turn.running > 0) return
            quietSince[sid] = SystemClock.elapsedRealtime()
            if (doneAsked.remove(sid)) true else {
                val r = Runnable { finish(sid) }
                enders[sid] = r
                main.postDelayed(r, quietMs)
                false
            }
        }
        if (now) finish(sid)
    }

    /** `vscreen done`: end this session's turn as soon as the command that asked returns. */
    fun doneAfterThis(sid: String) { synchronized(this) { doneAsked.add(sid) } }

    /** End the turn now (the caller said it is done, or the app was told to stop). */
    fun finish(sid: String) {
        synchronized(this) {
            enders.remove(sid)?.let { main.removeCallbacks(it) }
            if ((active[sid]?.running ?: 0) > 0) return
            active.remove(sid)
            quietSince.remove(sid)
            turns.remove(sid)
        }
        com.kilon.agentvscreen.cmd.PageBook.clear(sid)
        com.kilon.agentvscreen.cmd.Loud.clear(sid)
        BackgroundOperation.onTaskFinished(sid)
    }

    /**
     * Force-end [sid]'s turn immediately even if a command is still marked in-flight (e.g. user clicked
     * "Prioritize another agent" or "Release screen" from the app UI).
     */
    fun forceFinish(sid: String) {
        if (sid.isEmpty()) return
        synchronized(this) {
            enders.remove(sid)?.let { main.removeCallbacks(it) }
            BackgroundOperation.commandsInFlight -= active.remove(sid)?.running ?: 0
            quietSince.remove(sid)
            doneAsked.remove(sid)
            turns.remove(sid)
        }
        com.kilon.agentvscreen.cmd.PageBook.clear(sid)
        com.kilon.agentvscreen.cmd.Loud.clear(sid)
        BackgroundOperation.onTaskFinished(sid)
    }

    /** End every active/in-flight turn immediately (service turned off / stopAndRelease). */
    fun finishAll() {
        val all = synchronized(this) {
            val sids = active.keys.toList()
            enders.values.forEach { main.removeCallbacks(it) }
            enders.clear()
            active.clear()
            quietSince.clear()
            doneAsked.clear()
            turns.clear()
            BackgroundOperation.commandsInFlight = 0
            sids
        }
        all.forEach { sid ->
            com.kilon.agentvscreen.cmd.PageBook.clear(sid)
            com.kilon.agentvscreen.cmd.Loud.clear(sid)
            BackgroundOperation.onTaskFinished(sid)
        }
    }

    /** For BUSY: is the owner running a command, or how long until its quiet window ends. */
    fun describe(sid: String): String = synchronized(this) {
        val running = active[sid]?.running ?: 0
        val since = quietSince[sid]
        when {
            running > 0 -> tr(S.turns_it_has_a_command_running, fmt(quietMs))
            since != null && sid in active -> {
                val quiet = SystemClock.elapsedRealtime() - since
                tr(S.turns_its_last_command_ended_ago, fmt(quiet), fmt((quietMs - quiet).coerceAtLeast(0)))
            }
            else -> ""
        }
    }

    /** Milliseconds left before [sid]'s turn ends by itself (null: no turn, or a command is running). */
    fun leftMs(sid: String): Long? = synchronized(this) {
        if (active[sid]?.running != 0) return null
        val since = quietSince[sid] ?: return null
        (quietMs - (SystemClock.elapsedRealtime() - since)).coerceAtLeast(0)
    }

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).toInt()
        return if (s >= 60) tr(S.turns_min_s, s / 60, s % 60) else tr(S.turns_s, s)
    }

    fun sessions(): Set<String> = synchronized(this) { active.keys.toSet() }
}
