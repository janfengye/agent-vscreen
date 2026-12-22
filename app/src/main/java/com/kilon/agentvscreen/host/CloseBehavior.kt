package com.kilon.agentvscreen.host

import android.app.ActivityManager
import android.content.Context
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single source of truth for Issue #145 (`excludeFromRecents`) and the three spatially distinct close entry points:
 * - Recents card swipe ([RecentsClose])
 * - Notification close button ([NotificationClose])
 * - Background-screen window `×` — unified across both floating window and fullscreen view ([WindowClose])
 *
 * Every entry point resolves cleanly against the active [ServiceControl.State] (`ON`, `HIDDEN`, `BLOCKED`) and
 * dispatches one of five well-defined lifecycle verbs ([EffectiveAction]). `END_RUN` and `SLEEP_ON_DEMAND` always
 * preserve local Gate wake and booked [Wake] alarms; only explicit `SHUTDOWN` turns everything off (`BLOCKED`).
 */
object CloseBehavior {
    /** Concrete lifecycle verb executed after resolving an entry point + current service mode. */
    enum class EffectiveAction {
        /** Leave background service and active screen untouched (Recents swipe only removes UI card). */
        KEEP_RUNNING,
        /** Hide only the floating preview while the AI keeps working in the background. */
        HIDE_WINDOW,
        /** Stop and release the current screen/run; in On-Demand mode also sleep immediately while keeping Gate & Wake alarms alive. */
        END_RUN,
        /** Stop current run and switch mode to On-Demand standby (clears persistent notification, keeps Gate & Wake alarms alive). */
        SLEEP_ON_DEMAND,
        /** Turn everything off (`BLOCKED`): stops service, Gate, Tailscale/public access, watches, and booked alarms until manually turned on. */
        SHUTDOWN,
    }

    enum class RecentsClose(val key: String) {
        /** Always-On -> KEEP_RUNNING; On-Demand -> END_RUN (stop current run & sleep while keeping wake/bookings). */
        AUTO("auto"),
        KEEP_RUNNING("keep"),
        END_RUN("end_run"),
        SHUTDOWN("shutdown");

        companion object {
            fun of(raw: String?): RecentsClose = entries.firstOrNull { it.key == raw } ?: AUTO
        }
    }

    enum class NotificationClose(val key: String) {
        /** On-Demand -> END_RUN; Always-On -> SLEEP_ON_DEMAND (clears notification without bricking wake/bookings). */
        AUTO("auto"),
        END_RUN("end_run"),
        SLEEP_ON_DEMAND("sleep"),
        SHUTDOWN("shutdown");

        companion object {
            fun of(raw: String?): NotificationClose = entries.firstOrNull { it.key == raw } ?: AUTO
        }
    }

    /** Unified behavior for closing the background-screen window (`×` on both floating window and fullscreen page). */
    enum class WindowClose(val key: String) {
        /** Default: stop current screen/run (and sleep immediately in On-Demand) without silently hiding or revoking permissions. */
        END_RUN("end_run"),
        /** Legacy tray-like behavior: hide floating preview while AI keeps working; releases screen when idle/manual. */
        HIDE_WINDOW("hide"),
        SHUTDOWN("shutdown");

        companion object {
            fun of(raw: String?): WindowClose = entries.firstOrNull { it.key == raw } ?: END_RUN
        }
    }

    data class Snapshot(
        val excludeFromRecents: Boolean = false,
        val recents: RecentsClose = RecentsClose.AUTO,
        val notification: NotificationClose = NotificationClose.AUTO,
        val window: WindowClose = WindowClose.END_RUN,
        val onDemandKeepTailnet: Boolean = false,
        val onDemandKeepPublicMcp: Boolean = false,
    )

    private const val PREF_FILE = "agent_vscreen"
    private const val K_EXCLUDE_RECENTS = "exclude_from_recents"
    private const val K_RECENTS = "close_recents"
    private const val K_NOTIFICATION = "close_notification"
    private const val K_WINDOW = "close_overlay"
    private const val K_ONDEMAND_TAILNET = "ondemand_keep_tailnet"
    private const val K_ONDEMAND_PUBLIC_MCP = "ondemand_keep_public_mcp"
    private const val MAIN_ACTIVITY_CLASS = "com.kilon.agentvscreen.ui.MainActivity"

    @Volatile private var internalRemovalUntilMs = 0L

    /** Mark that the app itself is calling `finishAndRemoveTask()` so async `onTaskRemoved` is not misread as a user swipe. */
    internal fun markInternalTaskRemoval() {
        internalRemovalUntilMs = android.os.SystemClock.uptimeMillis() + 1_500L
    }

    internal fun clearInternalTaskRemovalForTest() {
        internalRemovalUntilMs = 0L
    }

    private fun isInternalTaskRemoval(): Boolean =
        android.os.SystemClock.uptimeMillis() < internalRemovalUntilMs

    /**
     * Whether `HostService.onTaskRemoved` represents an actual user Recents-card swipe.
     * When [excludeFromRecents] is enabled, MainActivity has no Recents card for the user to swipe;
     * OEM Recents (e.g. Honor MagicOS) may prune the excluded task as soon as the user swipes up into Recents,
     * which MUST NEVER trigger [onRecentsSwiped] and kill an active/launching run.
     */
    internal fun shouldHandleTaskRemoved(excludeFromRecents: Boolean, internalRemoval: Boolean = false): Boolean =
        !excludeFromRecents && !internalRemoval

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    fun load(ctx: Context): Snapshot {
        val p = prefs(ctx)
        val snap = Snapshot(
            excludeFromRecents = p.getBoolean(K_EXCLUDE_RECENTS, false),
            recents = RecentsClose.of(p.getString(K_RECENTS, null)),
            notification = NotificationClose.of(p.getString(K_NOTIFICATION, null)),
            window = WindowClose.of(p.getString(K_WINDOW, null)),
            onDemandKeepTailnet = p.getBoolean(K_ONDEMAND_TAILNET, false),
            onDemandKeepPublicMcp = p.getBoolean(K_ONDEMAND_PUBLIC_MCP, false),
        )
        _snapshot.value = snap
        return snap
    }

    fun onDemandKeepTailnet(ctx: Context): Boolean = load(ctx).onDemandKeepTailnet
    fun onDemandKeepPublicMcp(ctx: Context): Boolean = load(ctx).onDemandKeepPublicMcp

    /**
     * System Tailscale wake via Gate has zero extra process or state-dir exposure; keep PR #144 default-ON unless
     * the user explicitly saved `ondemand_keep_tailnet = false`.
     */
    fun onDemandSystemTailnetAllowed(ctx: Context): Boolean {
        val p = prefs(ctx)
        return if (p.contains(K_ONDEMAND_TAILNET)) p.getBoolean(K_ONDEMAND_TAILNET, true) else true
    }

    /** True when built-in Tailscale (`libtsbridge.so`) should be hosted by Gate during On-Demand mode. */
    fun wantsGateBuiltinTailnet(ctx: Context): Boolean {
        val snap = load(ctx)
        if (com.kilon.agentvscreen.api.ApiConfig.tailnetMode != Tailnet.Mode.BUILTIN) return false
        if (snap.onDemandKeepTailnet) return true
        // Tailscale Funnel runs inside `libtsbridge.so`, so keeping Public MCP awake on Funnel implies Gate Tailnet.
        return snap.onDemandKeepPublicMcp && PublicAccess.enabled && PublicAccess.channel == PublicAccess.Channel.TAILSCALE
    }

    fun setOnDemandKeepTailnet(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean(K_ONDEMAND_TAILNET, on).apply()
        load(app)
        Thread({
            runCatching { Tailnet.sync(app) }
            runCatching { HostService.server?.onPrivilegeChanged() }
        }, "vscreen-ondemand-tailnet-sync").apply { isDaemon = true }.start()
    }

    fun setOnDemandKeepPublicMcp(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean(K_ONDEMAND_PUBLIC_MCP, on).apply()
        load(app)
        Thread({
            runCatching { PublicAccess.sync(app) }
            runCatching { Tailnet.sync(app) }
        }, "vscreen-ondemand-public-sync").apply { isDaemon = true }.start()
    }

    fun excludeFromRecents(ctx: Context): Boolean = load(ctx).excludeFromRecents

    fun setExcludeFromRecents(ctx: Context, exclude: Boolean) {
        prefs(ctx).edit().putBoolean(K_EXCLUDE_RECENTS, exclude).apply()
        load(ctx)
        applyExcludeFromRecents(ctx, exclude)
    }

    fun setRecentsClose(ctx: Context, v: RecentsClose) {
        prefs(ctx).edit().putString(K_RECENTS, v.key).apply()
        load(ctx)
    }

    fun setNotificationClose(ctx: Context, v: NotificationClose) {
        prefs(ctx).edit().putString(K_NOTIFICATION, v.key).apply()
        load(ctx)
        HostService.refreshNotification(ctx)
    }

    fun setWindowClose(ctx: Context, v: WindowClose) {
        prefs(ctx).edit().putString(K_WINDOW, v.key).apply()
        load(ctx)
    }

    /** Apply Issue #145 `excludeFromRecents` dynamically to MainActivity's task only (never touching secondary excluded pages). */
    fun applyExcludeFromRecents(ctx: Context, exclude: Boolean = excludeFromRecents(ctx)) {
        runCatching {
            val actTaskId = (ctx as? android.app.Activity)?.taskId
            ctx.getSystemService(ActivityManager::class.java)?.appTasks?.forEach { task ->
                runCatching {
                    val info = task.taskInfo
                    val base = info?.baseActivity?.className ?: info?.baseIntent?.component?.className
                    val isMain = base == MAIN_ACTIVITY_CLASS || (base == null && actTaskId != null && info?.taskId == actTaskId)
                    if (isMain) task.setExcludeFromRecents(exclude)
                }
            }
        }
    }

    // ── Pure resolution (mode × policy -> concrete verb) ──

    fun resolveRecents(mode: ServiceControl.State, pref: RecentsClose): EffectiveAction = when (pref) {
        RecentsClose.AUTO -> when (mode) {
            ServiceControl.State.ON -> EffectiveAction.KEEP_RUNNING
            ServiceControl.State.HIDDEN -> EffectiveAction.END_RUN
            ServiceControl.State.BLOCKED -> EffectiveAction.SHUTDOWN
        }
        RecentsClose.KEEP_RUNNING -> EffectiveAction.KEEP_RUNNING
        RecentsClose.END_RUN -> EffectiveAction.END_RUN
        RecentsClose.SHUTDOWN -> EffectiveAction.SHUTDOWN
    }

    fun resolveNotification(mode: ServiceControl.State, pref: NotificationClose): EffectiveAction = when (pref) {
        NotificationClose.AUTO -> when (mode) {
            ServiceControl.State.HIDDEN -> EffectiveAction.END_RUN
            ServiceControl.State.ON -> EffectiveAction.SLEEP_ON_DEMAND
            ServiceControl.State.BLOCKED -> EffectiveAction.SHUTDOWN
        }
        NotificationClose.END_RUN -> EffectiveAction.END_RUN
        NotificationClose.SLEEP_ON_DEMAND -> EffectiveAction.SLEEP_ON_DEMAND
        NotificationClose.SHUTDOWN -> EffectiveAction.SHUTDOWN
    }

    fun resolveWindow(pref: WindowClose): EffectiveAction = when (pref) {
        WindowClose.END_RUN -> EffectiveAction.END_RUN
        WindowClose.HIDE_WINDOW -> EffectiveAction.HIDE_WINDOW
        WindowClose.SHUTDOWN -> EffectiveAction.SHUTDOWN
    }

    // ── Unified executors ──

    fun onRecentsSwiped(ctx: Context) {
        val app = ctx.applicationContext
        val snap = load(app)
        if (!shouldHandleTaskRemoved(snap.excludeFromRecents, isInternalTaskRemoval())) {
            AppLogger.info("CloseBehavior", "ignoring onTaskRemoved (excludeFromRecents=${snap.excludeFromRecents})")
            return
        }
        val mode = ServiceControl.now(app)
        val action = resolveRecents(mode, snap.recents)
        AppLogger.info("CloseBehavior", "recents swiped (mode=$mode, pref=${snap.recents} -> $action)")
        when (action) {
            EffectiveAction.KEEP_RUNNING, EffectiveAction.HIDE_WINDOW -> Unit
            EffectiveAction.END_RUN -> ServiceControl.endRun(app, "recents swipe")
            EffectiveAction.SLEEP_ON_DEMAND -> ServiceControl.hide(app, "recents swipe")
            EffectiveAction.SHUTDOWN -> ServiceControl.block(app, "recents swipe")
        }
    }

    fun onNotificationClose(ctx: Context) {
        val app = ctx.applicationContext
        val mode = ServiceControl.now(app)
        val snap = load(app)
        val action = resolveNotification(mode, snap.notification)
        AppLogger.info("CloseBehavior", "notification close (mode=$mode, pref=${snap.notification} -> $action)")
        when (action) {
            EffectiveAction.END_RUN -> ServiceControl.endRun(app, "notification")
            EffectiveAction.SLEEP_ON_DEMAND -> ServiceControl.hide(app, "notification")
            EffectiveAction.SHUTDOWN -> ServiceControl.block(app, "notification")
            EffectiveAction.KEEP_RUNNING, EffectiveAction.HIDE_WINDOW -> Unit
        }
    }

    /** Execute background-screen window `×` tap (both floating overlay and fullscreen page) and return a short Toast. */
    fun onWindowClose(ctx: Context, session: String? = null, fromFullscreen: Boolean = false): String {
        val app = ctx.applicationContext
        val snap = load(app)
        val action = resolveWindow(snap.window)
        val src = if (fromFullscreen) "fullscreen close" else "overlay close"
        AppLogger.info("CloseBehavior", "$src (mode=${ServiceControl.now(app)}, pref=${snap.window} -> $action)")
        return when (action) {
            EffectiveAction.HIDE_WINDOW -> {
                if (fromFullscreen && session != null) {
                    BackgroundOperation.userRelease(session)
                    tr(S.background_operation_screen_closed)
                } else {
                    BackgroundOperation.closeWindow()
                }
            }
            EffectiveAction.END_RUN -> {
                val sleeping = ServiceControl.now(app) == ServiceControl.State.HIDDEN
                ServiceControl.endRun(app, src)
                tr(if (sleeping) S.close_behavior_toast_ended_and_sleeping else S.close_behavior_toast_run_ended)
            }
            EffectiveAction.SHUTDOWN -> {
                ServiceControl.block(app, src)
                tr(S.close_behavior_toast_service_off)
            }
            EffectiveAction.SLEEP_ON_DEMAND -> {
                ServiceControl.hide(app, src)
                tr(S.close_behavior_toast_ended_and_sleeping)
            }
            EffectiveAction.KEEP_RUNNING -> tr(S.background_operation_screen_closed)
        }
    }

    /** Localized label for the notification's close action button, matching what tapping it will actually do. */
    fun notificationActionLabel(ctx: Context, remoteBuiltin: Boolean): String {
        val mode = ServiceControl.now(ctx)
        val action = resolveNotification(mode, load(ctx).notification)
        return when (action) {
            EffectiveAction.END_RUN -> tr(S.close_behavior_note_btn_end_run)
            EffectiveAction.SLEEP_ON_DEMAND -> if (remoteBuiltin) tr(S.close_behavior_note_btn_sleep_remote) else tr(S.close_behavior_note_btn_sleep)
            EffectiveAction.SHUTDOWN -> if (remoteBuiltin) tr(S.host_service_off_remote_goes_offline) else tr(S.overview_off)
            EffectiveAction.KEEP_RUNNING, EffectiveAction.HIDE_WINDOW -> tr(S.overview_off)
        }
    }

    fun verbShortLabel(a: EffectiveAction): String = when (a) {
        EffectiveAction.KEEP_RUNNING -> tr(S.close_behavior_short_keep)
        EffectiveAction.HIDE_WINDOW -> tr(S.close_behavior_short_hide)
        EffectiveAction.END_RUN -> tr(S.close_behavior_short_end_run)
        EffectiveAction.SLEEP_ON_DEMAND -> tr(S.close_behavior_short_sleep)
        EffectiveAction.SHUTDOWN -> tr(S.close_behavior_short_shutdown)
    }

    fun recentsShortLabel(v: RecentsClose): String = when (v) {
        RecentsClose.AUTO -> tr(S.close_behavior_short_auto)
        RecentsClose.KEEP_RUNNING -> tr(S.close_behavior_short_keep)
        RecentsClose.END_RUN -> tr(S.close_behavior_short_end_run)
        RecentsClose.SHUTDOWN -> tr(S.close_behavior_short_shutdown)
    }

    fun notificationShortLabel(v: NotificationClose): String = when (v) {
        NotificationClose.AUTO -> tr(S.close_behavior_short_auto)
        NotificationClose.END_RUN -> tr(S.close_behavior_short_end_run)
        NotificationClose.SLEEP_ON_DEMAND -> tr(S.close_behavior_short_sleep)
        NotificationClose.SHUTDOWN -> tr(S.close_behavior_short_shutdown)
    }

    fun windowShortLabel(v: WindowClose): String = when (v) {
        WindowClose.END_RUN -> tr(S.close_behavior_short_end_run)
        WindowClose.HIDE_WINDOW -> tr(S.close_behavior_short_hide)
        WindowClose.SHUTDOWN -> tr(S.close_behavior_short_shutdown)
    }
}
