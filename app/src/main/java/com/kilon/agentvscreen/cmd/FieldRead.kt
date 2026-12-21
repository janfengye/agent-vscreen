package com.kilon.agentvscreen.cmd

import android.graphics.Bitmap
import android.graphics.Rect
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.Change
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.core.Guard
import com.kilon.agentvscreen.core.VScreenDisplay
import com.kilon.agentvscreen.core.VScreenShell
import com.kilon.agentvscreen.host.UserAsk
import com.kilon.agentvscreen.tr
import org.json.JSONObject

/** A borrowed, immutable display bitmap. Only the open picker holds it across interactions. */
internal class FieldCapture(
    val frame: Bitmap, val page: FieldPage, val generation: Long,
) {
    fun verify(sid: String, match: FieldMatch) {
        if (match.frameVersion != page.version) fieldChanged()
        verify(sid, match.anchors)
    }

    /**
     * The reviewed boxes ([anchors]) must be pixel-identical in the newest picture. The rest of the page only has to
     * remain the same page (leaving continuously animating regions out via [moving]), so a video or carousel elsewhere
     * on the screen does not spuriously fail a read.
     */
    fun verify(sid: String, anchors: List<Rect>) {
        val d = fieldDisplay(sid, generation)
        if (page.activity != checkedActivity(d, sid, checkSecure = false)) fieldChanged()
        if (!Change.identicalIn(frame, newestFrame(d), anchors, FIELD_REST, moving(d)) ||
            fieldDisplay(sid, generation) !== d) fieldChanged()
    }
}

private const val FIELD_REST = Change.PAGE_OVER_MOTION

/** Regions on [d] that keep animating on their own (video, carousel); excluded from rest-of-page checks, never anchors. */
private fun moving(d: VScreenDisplay): List<Rect> =
    runCatching { com.kilon.agentvscreen.core.VScreenPerception.mask(d.displayId)?.rects }.getOrNull().orEmpty()

/** Catch up up to twice so an animated page holding one pending frame does not immediately fail capture. */
private fun newestFrame(d: VScreenDisplay): Bitmap? {
    d.catchUp()
    if (d.hasPendingFrame) d.catchUp()
    if (d.needsUsableRecovery()) return null
    return d.latestUsableWithVersion()?.first
}

/** Inside a screen action: the screen was woken (and unparked) by the action itself. */
private fun fieldDisplay(sid: String, generation: Long): VScreenDisplay {
    val d = BackgroundOperation.previewDisplayFor(sid) ?: fieldChanged()
    val state = BackgroundOperation.state.value
    if (d.displayId <= 0 || d.generation != generation || state.displayId != d.displayId ||
        state.generation != generation) fieldChanged()
    if (state.userStopped) throw ActionError("USER_STOPPED", BackgroundOperation.userStoppedMessage())
    if (com.kilon.agentvscreen.host.ThermalGuard.ocrPaused)
        throw ActionError("OCR_DOWN", com.kilon.agentvscreen.core.VScreenOcr.thermalLine())
    if (d.parked || state.powerSaving) throw ActionError("APP_PARKED", tr(S.field_screen_asleep))
    return d
}

private fun checkedActivity(d: VScreenDisplay, sid: String, checkSecure: Boolean = true): String {
    val activity = VScreenShell.topActivity(d.displayId)?.takeIf { '/' in it } ?: fieldChanged()
    Guard.require(Guard.Act.READ, activity.substringBefore('/'), sid)
    if (checkSecure) {
        val secure = VScreenShell.secureWindowOn(d.displayId)
        if (secure == true) throw ActionError("NO_FRAME", tr(S.field_secure_screen))
        if (secure == null) com.kilon.agentvscreen.host.AppLogger.warning("FieldRead", "secureWindowOn unavailable on display ${d.displayId}")
    }
    return activity
}

internal fun VScreenOffloadHandler.captureField(sid: String, generation: Long): FieldCapture {
    val d = fieldDisplay(sid, generation)
    val before = checkedActivity(d, sid, checkSecure = true)
    d.catchUp()
    if (d.needsUsableRecovery() && d.awaitUsableFrame(700L) == null)
        throw ActionError("NO_FRAME", tr(S.field_unavailable))
    val snap = snapshot(d, fields = true)
    val frame = snap.frame ?: throw ActionError("NO_FRAME", tr(S.vscreen_ask_the_screen_has_no_picture))
    if (d.isAllZeroVersion(snap.version) || d.needsUsableRecovery())
        throw ActionError("NO_FRAME", tr(S.field_unavailable))
    if (snap.staleNote != null || before != snap.activity || before != checkedActivity(d, sid, checkSecure = false) ||
        fieldDisplay(sid, generation) !== d) fieldChanged()
    // The page has settled; the boxes a reading depends on are compared exactly once they are known.
    val latest = newestFrame(d) ?: fieldChanged()
    if (!Change.identicalIn(frame, latest, emptyList(), FIELD_REST, moving(d))) fieldChanged()
    return FieldCapture(frame, FieldPage(before, snap.els, snap.version, Clock.wallMs(), frame.width, frame.height), generation)
}

internal fun fieldKey(args: OffloadArgs): String {
    val key = args.getAll("field").singleOrNull()
    val pictureOptions = CommandSpec.of("look")!!.allOpts.any {
        it.name != "field" && (args.get(it.name) != null || args.hasFlag(it.name))
    }
    if (args.hasFlag("field") || key.isNullOrBlank() || args.positional.isNotEmpty() || pictureOptions)
        throw ActionError("INVALID_ARGS", tr(S.field_usage))
    return key
}

internal fun VScreenOffloadHandler.readField(sid: String?, args: OffloadArgs): NativeOffloadResult {
    val key = fieldKey(args)
    val id = key.removePrefix("f").substringBefore('-').toIntOrNull() ?: fieldChanged()
    val question = UserAsk.byId(id) ?: fieldChanged()
    val ticket = question.fieldTicket ?: fieldChanged()
    val call = Call.current() ?: fieldChanged()
    val session = sid ?: fieldChanged()
    val generation = question.fieldGeneration ?: fieldChanged()
    ticket.requireRule(key, call, session, generation)
    // An idle screen is parked: the action below wakes it, like any other look.
    return BackgroundOperation.agentAction(session, generation, isRead = true, describe = tr(S.field_read)) { d ->
        val rule = ticket.requireRule(key, call, session, d.generation)
        val captured = captureField(session, d.generation)
        val match = captured.page.resolve(rule)
        captured.verify(session, match)
        if (call.cancelled) throw ActionError("CANCELLED", tr(S.mcp_tasks_task_cancelled))
        if (question.fieldTicket !== ticket) fieldChanged()
        ticket.requireRule(key, call, session, d.generation)
        ok(args, JSONObject().put("field", match.result(key)))
    }
}
