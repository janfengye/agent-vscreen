package com.kilon.agentvscreen.cmd

import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.core.VScreenKnowledge
import com.kilon.agentvscreen.live.Live
import com.kilon.agentvscreen.live.LiveAccount
import com.kilon.agentvscreen.live.LiveErrand
import com.kilon.agentvscreen.live.LiveLog
import com.kilon.agentvscreen.live.LivePrefs
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

// [vscreen] `live`: an agent hands a whole task to the realtime model the user is signed in to ([Live.send]) and gets its
// closing words. The model does its own looking and tapping; the agent only waits, adds to the task or ends it.

/** Under the time most agents give one tool call; the task goes on, and `live --wait` picks it up. */
private const val LIVE_WAIT_MS = 50_000L
private const val LIVE_MAX_WAIT_MS = 300_000L
/** As a task (--async) nobody holds a connection. */
private const val LIVE_TASK_MS = 20 * 60_000L

/** Each agent's last task, by who it is and which session of its own. */
private val errands = VScreenOffloadHandler.recent<String, LiveErrand>()

internal fun VScreenOffloadHandler.liveCmd(sid: String?, args: OffloadArgs): NativeOffloadResult {
    val session = sid ?: VScreenOffloadHandler.DEFAULT_SESSION
    val call = Call.current() ?: Call(session)
    val key = "${call.tokenId}/${call.runOwner}/$session"
    val last = synchronized(errands) { errands[key] }
    val text = args.positional.joinToString(" ").trim()
    val inTask = call.taskId != null
    val wait = bounded("wait", parseDuration(args.get("wait"), if (inTask) LIVE_TASK_MS else LIVE_WAIT_MS), 0L, if (inTask) LIVE_TASK_MS else LIVE_MAX_WAIT_MS)
    val e = when {
        text.isEmpty() -> last ?: throw ActionError("TASK_NOT_FOUND", tr(S.live_cmd_none))
        text.equals("stop", true) -> { last?.let(Live::recall); return if (last == null) throw ActionError("TASK_NOT_FOUND", tr(S.live_cmd_none)) else reported(last) }
        else -> {
            liveReady(session)
            val more = args.hasFlag("more")
            if (more && last == null) throw ActionError("TASK_NOT_FOUND", tr(S.live_cmd_none))
            val on = args.get("app")?.let { VScreenKnowledge.resolveApp(it) ?: throw ActionError("APP_NOT_FOUND", tr(S.vscreen_act_not_found_apps_lists_installed, it)) }
            requireNotOwnPackage(on)
            Live.send(context, session, call, text, on, last.takeIf { more }).also { synchronized(errands) { errands[key] = it } }
        }
    }
    val w = Clock.Wait(wait)
    var heard = 0
    while (e.end == null && !call.cancelled) {
        val left = w.remainingMs(1_000L)
        if (left == 0L || e.await(left)) break
        val said = e.said()
        if (said.size > heard) call.report(said.last().text)
        heard = said.size
    }
    // `task cancel` calls the model off; an agent that only lost its connection finds the result later.
    if (inTask && call.cancelled) Live.recall(e)
    return reported(e)
}

/** Everything the user has a say in, before anything begins. */
private fun VScreenOffloadHandler.liveReady(session: String) {
    val p = LivePrefs.provider(context)
    if (!LivePrefs.enabled.value || !LivePrefs.agents.value) throw ActionError("LIVE_OFF", tr(S.live_cmd_off, p.title))
    LiveLog.load(context)
    p.account.load(context)
    runBlocking { withTimeoutOrNull(2_000L) { p.account.state.first { it is LiveAccount.State.In } } } ?: throw ActionError("LIVE_OFF", tr(S.live_cmd_signed_out, p.title))
    val s = BackgroundOperation.state.value
    if (s.userStopped) throw ActionError("USER_STOPPED", BackgroundOperation.userStoppedMessage())
    if (s.takeoverSessionId != null) throw ActionError("USER_TAKEOVER", tr(S.background_operation_the_user_is_controlling_the_3, s.ownerSessionId ?: "?"))
    s.ownerSessionId?.takeIf { it != session && !Live.isLive(it) && BackgroundOperation.isTaskActive(it) }?.let { throw BackgroundOperation.busyError(it) }
}

private fun VScreenOffloadHandler.reported(e: LiveErrand): NativeOffloadResult {
    val said = e.said()
    val answer = said.lastOrNull { it.who == Live.Who.MODEL }?.text
    val title = Live.providerTitle
    val data = JSONObject().put("seconds", e.seconds).put("answer", answer ?: JSONObject.NULL)
        .put("said", JSONArray(said.takeLast(12).map { JSONObject().put("who", if (it.who == Live.Who.MODEL) "model" else "phone").put("text", it.text) }))
    val way = said.filter { it.text != answer }.takeLast(8).joinToString("") { "\n- " + it.text }.let { if (it.isEmpty()) "" else "\n" + tr(S.live_cmd_on_the_way) + it }
    fun out(code: String, state: String, text: String) = NativeOffloadResult(0, text + way + "\n", code, data.put("state", state))
    return when (e.end) {
        null -> out("LIVE_RUNNING", "working", tr(S.live_cmd_running, title, e.seconds))
        LiveErrand.End.DONE -> out("OK", "done", if (answer != null) tr(S.live_cmd_done, title, e.seconds, answer) else tr(S.live_cmd_done_silent, title, e.seconds))
        LiveErrand.End.STOPPED -> err("LIVE_STOPPED", tr(S.live_cmd_stopped, title, e.seconds) + way, data = data.put("state", "stopped"))
        LiveErrand.End.FAILED -> err("LIVE_FAILED", tr(S.live_cmd_failed, title, e.fault?.text.orEmpty()) + way, data = data.put("state", "failed"))
    }
}
