package com.kilon.agentvscreen.host

import com.kilon.agentvscreen.S
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.kilon.agentvscreen.R
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.VScreenAwake
import com.kilon.agentvscreen.core.VScreenRules
import com.kilon.agentvscreen.tr
import com.kilon.agentvscreen.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Locale

internal object ThermalGuard {
    private const val PREF_NAME = "thermal_safety_v1"
    private const val K_LOCKED = "locked"
    private const val K_STRICT_UNLOCK = "strict_unlock"
    private const val K_LAST_RESUMED_WALL = "last_resumed_wall_ms"
    private const val K_HARD_STOP_ENABLED = "heat_stop_enabled" // legacy (≤ 2.0.2): false = auto-stop off
    private const val K_MODE = "heat_mode"
    private const val K_LAST_HOT_WALL = "last_hot_wall_ms"
    private const val TICK_MS = 10_000L
    private const val HEADROOM_FORECAST_S = 10
    private const val HEADROOM_MIN_INTERVAL_MS = 2_000L
    private const val NOTE_ID_LOCK = 7910
    private const val NOTE_ID_WARN = 7911

    @Volatile private var appOrNull: Context? = null
    private val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    @Volatile private var policy = HeatPolicy(false)
    @Volatile private var ready = false
    @Volatile private var cleaning = false
    @Volatile private var persisted = false
    @Volatile private var lastHotWrite = 0L
    @Volatile private var headroomAt = 0L
    @Volatile private var headroomCache: Float? = null
    @Volatile private var ticker: android.os.Handler? = null
    private val _mode = MutableStateFlow(HeatPolicy.DEFAULT_MODE)
    val mode: StateFlow<HeatPolicy.Mode> = _mode.asStateFlow()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    val locked get() = policy.locked
    val limited get() = policy.limited
    val ocrPaused get() = policy.ocrPaused

    /** For pure code paths run in unit tests, where the guard was never set up. */
    fun limitedOrFalse(): Boolean = runCatching { limited }.getOrDefault(false)
    fun ocrPausedOrFalse(): Boolean = runCatching { ocrPaused }.getOrDefault(false)

    private fun temperature(i: Intent?): Int? =
        i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it in -400..1500 }

    private fun battery(ctx: Context) = runCatching { ctx.registerReceiver(null, filter) }.getOrNull()
    private fun status(ctx: Context) = runCatching { ctx.getSystemService(PowerManager::class.java)?.currentThermalStatus }
        .getOrNull()?.takeIf { it in 0..6 }

    /**
     * The platform's normalized thermal forecast (1.0 = its own SEVERE point), calibrated by the vendor across all
     * sensors. NaN when unsupported or polled too often, so it is cached and rate-limited.
     */
    private fun headroom(ctx: Context): Float? {
        val now = SystemClock.elapsedRealtime()
        if (headroomAt != 0L && now - headroomAt < HEADROOM_MIN_INTERVAL_MS) return headroomCache
        headroomAt = now
        val v = runCatching { ctx.getSystemService(PowerManager::class.java)?.getThermalHeadroom(HEADROOM_FORECAST_S) }.getOrNull()
        if (v != null && v.isFinite() && v >= 0f) headroomCache = v
        else if (v != null && v.isNaN()) Unit // keep the last real value briefly; NaN also means "asked too soon"
        else headroomCache = null
        return headroomCache
    }

    private fun readMode(p: android.content.SharedPreferences): HeatPolicy.Mode =
        HeatPolicy.Mode.of(p.getString(K_MODE, null))
            ?: if (p.getBoolean(K_HARD_STOP_ENABLED, true)) HeatPolicy.DEFAULT_MODE else HeatPolicy.Mode.OFF

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appOrNull = app
        val p = prefs(app)
        val mode = readMode(p)
        _mode.value = mode
        val wasLocked = p.getBoolean(K_LOCKED, false) && mode != HeatPolicy.Mode.OFF
        val wasStrict = p.getBoolean(K_STRICT_UNLOCK, false) && wasLocked
        val lastResumedWall = p.getLong(K_LAST_RESUMED_WALL, 0L)
        val monoNow = SystemClock.elapsedRealtime()
        val wallNow = System.currentTimeMillis()
        val restoredResumedMono = if (lastResumedWall > 0L && wallNow >= lastResumedWall && (wallNow - lastResumedWall) < HeatPolicy.RECURRENCE_WINDOW_MS) {
            monoNow - (wallNow - lastResumedWall)
        } else null
        // A lock left over from an earlier process only counts the time since the phone was last seen hot, so an
        // app opened long after a trip is not shown as overheated (the first cool reading clears it).
        val lastHotWall = p.getLong(K_LAST_HOT_WALL, 0L)
        val credit = if (wasLocked && lastHotWall > 0L && wallNow >= lastHotWall) wallNow - lastHotWall else 0L
        persisted = wasLocked
        policy = HeatPolicy(
            initiallyLocked = wasLocked,
            mode = mode,
            lastResumedAt = restoredResumedMono,
            initiallyStrictUnlock = wasStrict,
            cooledCreditMs = credit,
        )
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { sample(temperature(i), status(app)) }
        }
        @Suppress("UnspecifiedRegisterReceiverFlag") // protected, system-only BATTERY_CHANGED
        val sticky = app.registerReceiver(rx, filter)
        sample(temperature(sticky), status(app))
        runCatching {
            app.getSystemService(PowerManager::class.java)?.addThermalStatusListener { s ->
                sample(temperature(battery(app)), s.takeIf { it in 0..6 })
            }
        }
        startTicker()
    }

    /** Dwell and recovery timers need time to pass between system callbacks: re-sample on a slow, non-waking tick. */
    private fun startTicker() {
        if (ticker != null) return
        val t = android.os.HandlerThread("vscreen-heat").apply { start() }
        val h = android.os.Handler(t.looper)
        ticker = h
        h.postDelayed(object : Runnable {
            override fun run() {
                quiet("heat-tick") { sampleNow() }
                h.postDelayed(this, TICK_MS)
            }
        }, TICK_MS)
    }

    /** Called only after the background-operation store and rule receiver are initialized. */
    @Synchronized fun runtimeReady() { ready = true; if (locked) stopWork() }

    /** Force an immediate sensor sample when initialized (safe no-op before [init]). */
    @Synchronized fun sampleNow() {
        val app = appOrNull ?: return
        sample(temperature(battery(app)), status(app))
    }

    @Synchronized private fun sample(t: Int?, s: Int?) {
        val wasLimited = limited
        val app = appOrNull
        val hr = app?.let { headroom(it) }
        val now = SystemClock.elapsedRealtime()
        val event = policy.observe(t, s, now, hr)
        if (locked && app != null) {
            if (!persisted) {
                persisted = prefs(app).edit()
                    .putBoolean(K_LOCKED, true)
                    .putBoolean(K_STRICT_UNLOCK, policy.strictUnlock)
                    .putLong(K_LAST_HOT_WALL, System.currentTimeMillis())
                    .commit()
                lastHotWrite = now
            } else if (policy.snapshot(now).phase == HeatPolicy.Phase.LOCKED_HOT && now - lastHotWrite >= 30_000L) {
                prefs(app).edit().putLong(K_LAST_HOT_WALL, System.currentTimeMillis()).apply()
                lastHotWrite = now
            }
        }
        if (ready && !wasLimited && limited) VScreenAwake.suspendForHeat()
        if (ready && event == HeatPolicy.Event.TRIPPED) stopWork()
        if (event == HeatPolicy.Event.RECOVERED && app != null) onRecovered(app)
        if (policy.consumeDangerAlert()) notifyDangerWarning()
    }

    /** The lock cleared (automatically or by the user): make it durable and let services come back. */
    private fun onRecovered(app: Context) {
        prefs(app).edit()
            .putBoolean(K_LOCKED, false)
            .putBoolean(K_STRICT_UNLOCK, false)
            .putLong(K_LAST_RESUMED_WALL, System.currentTimeMillis())
            .commit()
        persisted = false
        app.getSystemService(NotificationManager::class.java)?.cancel(NOTE_ID_LOCK)
        if (ready) {
            quiet("heat-rearm") { Wake.arm(app) }
            quiet("heat-service") { ServiceControl.now(app) }
            resumeWatches()
        }
    }

    /** 2.1.0-beta2: watches paused by a heat stop come back automatically once cool (off the caller's thread). */
    private fun resumeWatches() {
        Thread({ quiet("heat-watches") { VScreenRules.restore() } }, "vscreen-heat-watches").apply { isDaemon = true; start() }
    }

    @Synchronized fun setMode(next: HeatPolicy.Mode) {
        val app = appOrNull
        if (app != null) sample(temperature(battery(app)), status(app))
        _mode.value = next
        val res = policy.setMode(next, SystemClock.elapsedRealtime())
        if (app != null) {
            val ed = prefs(app).edit()
                .putString(K_MODE, next.key)
                .putBoolean(K_HARD_STOP_ENABLED, next != HeatPolicy.Mode.OFF)
            if (res.unlocked) {
                ed.putBoolean(K_LOCKED, false).putBoolean(K_STRICT_UNLOCK, false)
                persisted = false
            } else if (res.tripped) {
                ed.putBoolean(K_LOCKED, true).putBoolean(K_STRICT_UNLOCK, policy.strictUnlock)
                    .putLong(K_LAST_HOT_WALL, System.currentTimeMillis())
                persisted = true
            }
            ed.commit()
            if (res.unlocked) {
                app.getSystemService(NotificationManager::class.java)?.cancel(NOTE_ID_LOCK)
                quiet("heat-unlock-rearm") { Wake.arm(app) }
                ServiceControl.now(app)
                if (ready) resumeWatches()
            } else if (res.tripped && ready) {
                stopWork()
            }
        }
    }

    /** Legacy switch (tests, older callers): on = default mode, off = no app-side protection. */
    fun setHardStopEnabled(enabled: Boolean) = setMode(if (enabled) HeatPolicy.DEFAULT_MODE else HeatPolicy.Mode.OFF)

    internal fun modeName(m: HeatPolicy.Mode): String = when (m) {
        HeatPolicy.Mode.STANDARD -> tr(S.thermal_mode_standard)
        HeatPolicy.Mode.RELAXED -> tr(S.thermal_mode_relaxed)
        HeatPolicy.Mode.OFF -> tr(S.thermal_mode_off)
    }

    fun snapshot(): HeatPolicy.Snapshot {
        sampleNow()
        return policy.snapshot(SystemClock.elapsedRealtime())
    }

    internal fun thermalStatusName(code: Int?): String = when (code) {
        0 -> tr(S.thermal_guard_none)
        1 -> tr(S.thermal_guard_light)
        2 -> tr(S.thermal_guard_moderate)
        3 -> tr(S.thermal_guard_severe)
        4 -> tr(S.thermal_guard_critical)
        5 -> tr(S.thermal_guard_emergency)
        6 -> tr(S.thermal_guard_shutdown)
        else -> tr(S.thermal_guard_unknown)
    }

    private fun phaseLabel(phase: HeatPolicy.Phase): String = when (phase) {
        HeatPolicy.Phase.NORMAL -> tr(S.thermal_guard_normal)
        HeatPolicy.Phase.LOCKED_HOT -> tr(S.thermal_guard_locked_hot)
        HeatPolicy.Phase.COOLING -> tr(S.thermal_guard_cooling)
        HeatPolicy.Phase.READY -> tr(S.thermal_guard_ready_to_resume)
    }

    private fun fmtC(tenths: Int?): String =
        if (tenths == null) tr(S.thermal_guard_unknown) else String.format(Locale.ROOT, "%.1f°C", tenths / 10.0)

    internal fun formatReason(s: HeatPolicy.Snapshot): String {
        val tempStr = fmtC(s.tempTenths)
        val stStr = thermalStatusName(s.status)
        val unlockC = fmtC(s.unlockTempTenths)
        val statusLimit = thermalStatusName(s.unlockMaxStatusExclusive)
        val head = tr(S.thermal_guard_overheat_protection_battery_thermal_stat, phaseLabel(s.phase), tempStr, stStr)
        return when (s.phase) {
            HeatPolicy.Phase.READY -> head + tr(S.thermal_guard_cooling_met_auto_resume)
            HeatPolicy.Phase.LOCKED_HOT -> head + tr(S.thermal_guard_still_in_danger_zone_and, unlockC, statusLimit)
            HeatPolicy.Phase.COOLING -> {
                val missing = ArrayList<String>()
                if (s.tempTenths == null) missing += tr(S.thermal_guard_battery_temperature_reading)
                else if (s.tempTenths >= s.unlockTempTenths) missing += tr(S.thermal_guard_wait_for_battery_below, unlockC)
                if (s.status == null) missing += tr(S.thermal_guard_system_thermal_status_reading)
                else if (s.status >= s.unlockMaxStatusExclusive) missing += tr(S.thermal_guard_wait_for_thermal_status_below, statusLimit)
                val rem = s.retryAfterS
                when {
                    missing.isNotEmpty() -> head + tr(S.thermal_guard_not_ready_to_resume_then, missing.joinToString("，"), s.holdMs / 1000, missing.joinToString(", "))
                    rem != null && rem > 0 -> head + tr(S.thermal_guard_temperature_and_status_are_safe, rem)
                    else -> head + tr(S.thermal_guard_cooling_met_auto_resume)
                }
            }
            HeatPolicy.Phase.NORMAL -> tr(S.thermal_guard_thermal_protection_normal_battery_therma, tempStr, stStr)
        }
    }

    fun reason(): String = formatReason(snapshot())

    fun thermalJson(): JSONObject {
        val s = snapshot()
        return JSONObject()
            .put("battery_c", s.tempTenths?.let { it / 10.0 } ?: JSONObject.NULL)
            .put("status", s.status ?: JSONObject.NULL)
            .put("phase", s.phase.key)
            .put("hard_stop_enabled", s.hardStopEnabled)
            .put("mode", s.mode.key)
            .put("headroom", s.headroom?.let { Math.round(it * 100.0) / 100.0 } ?: JSONObject.NULL)
            .put("limited", s.limited)
            .put("ocr_paused", s.ocrPaused)
            .put("retry_after_s", s.retryAfterS ?: JSONObject.NULL)
    }

    fun thermalErrorData(): JSONObject = JSONObject().put("thermal", thermalJson())

    fun throwStopped(): Nothing = throw BackgroundOperation.ActionError("THERMAL_STOP", reason(), thermalErrorData())

    private fun ensureChannel(nm: NotificationManager) {
        nm.createNotificationChannel(
            NotificationChannel("heat_guard", tr(S.settings_thermal_protection), NotificationManager.IMPORTANCE_HIGH),
        )
    }

    private fun notifyDangerWarning() {
        val app = appOrNull ?: return
        quiet("heat-warn-note") {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return@quiet
            ensureChannel(nm)
            val s = policy.snapshot(SystemClock.elapsedRealtime())
            val msg = tr(S.thermal_guard_battery_thermal_status_auto_stop, fmtC(s.tempTenths), thermalStatusName(s.status))
            val open = PendingIntent.getActivity(app, NOTE_ID_WARN, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            nm.notify(
                NOTE_ID_WARN,
                NotificationCompat.Builder(app, "heat_guard")
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(tr(S.thermal_guard_high_phone_temperature_warning))
                    .setContentText(msg)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    private fun stopWork() {
        val app = appOrNull ?: return
        if (cleaning) return
        cleaning = true
        ServiceControl.now(app)
        val why = reason()
        quiet("heat-note") {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return@quiet
            ensureChannel(nm)
            val open = PendingIntent.getActivity(app, NOTE_ID_LOCK, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            nm.notify(
                NOTE_ID_LOCK,
                NotificationCompat.Builder(app, "heat_guard")
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(tr(S.thermal_guard_agent_vscreen_stopped_due_to))
                    .setContentText(why)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(why))
                    .setContentIntent(open)
                    .setOnlyAlertOnce(true)
                    .build(),
            )
        }
        val active = HostService.isAlive || BackgroundOperation.currentDisplay() != null
        // The main handler never waits for Binder, OCR or display teardown. If native work won't unwind,
        // kill only this app's process, only after the latch is durable (no hot crash/restart loop).
        if (active) Thread({
            Thread.sleep(15_000)
            if (locked && persisted && (cleaning || com.kilon.agentvscreen.core.VScreenPaddleOcr.busy() || com.kilon.agentvscreen.core.OnnxRuntime.computing() || com.kilon.agentvscreen.cmd.Tasks.running() > 0)) {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }, "vscreen-heat-deadline").apply { isDaemon = true; start() }
        Thread({
            try {
                quiet("heat-cancel") { com.kilon.agentvscreen.cmd.Tasks.cancelForHeat() }
                quiet("heat-awake") { VScreenAwake.suspendForHeat() }
                quiet("heat-rules") { VScreenRules.pauseForHeat(why) }
                quiet("heat-screen") { BackgroundOperation.stopAndRelease(why) }
                quiet("heat-server") { HostService.dropServer() }
                quiet("heat-host") { HostService.stop(app) }
                quiet("heat-alarms") { Wake.arm(app) }
            } finally { cleaning = false }
        }, "vscreen-thermal-stop").apply { isDaemon = true; start() }
    }

    /** Called exclusively by a deliberate local power-sheet selection. Never by boot/wake/HTTP. */
    @Synchronized fun resumeFromPowerSheet(): Boolean {
        if (!locked) return true
        val app = appOrNull ?: return false
        sample(temperature(battery(app)), status(app))
        if (!locked) return true // the sample above may have recovered it by itself
        if (cleaning || !policy.resume(SystemClock.elapsedRealtime())) return false
        val ok = prefs(app).edit()
            .putBoolean(K_LOCKED, false)
            .putBoolean(K_STRICT_UNLOCK, false)
            .putLong(K_LAST_RESUMED_WALL, System.currentTimeMillis())
            .commit()
        if (!ok) {
            policy = HeatPolicy(initiallyLocked = true, mode = _mode.value)
            persisted = false
            return false
        }
        persisted = false
        app.getSystemService(NotificationManager::class.java)?.cancel(NOTE_ID_LOCK)
        quiet("heat-rearm") { Wake.arm(app) }
        resumeWatches()
        return true
    }
}
