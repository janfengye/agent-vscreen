package com.kilon.agentvscreen.host

import android.content.Context
import com.kilon.agentvscreen.cmd.ShotStore
import com.kilon.agentvscreen.core.DetectorModels
import com.kilon.agentvscreen.core.TaskLog
import com.kilon.agentvscreen.core.VScreenRecorder
import com.kilon.agentvscreen.live.LiveLog
import java.io.File

/**
 * 2.1.1-beta8: what the app keeps on the phone that the user may throw away, by kind, for Settings › Storage. Each kind
 * names its own files and is cleared by whoever writes them, so nothing in use is pulled away: the screen that is there
 * keeps its recording, a running task and a conversation going on keep theirs. Settings, tokens, app notes, routines and
 * network identities are never part of it.
 */
object Storage {
    enum class Kind { TEMPORARY, UPDATE, MODEL, TASKS, LIVE, LOGS }

    /** Made again when needed: clearing these costs the user nothing. */
    val CACHE = listOf(Kind.TEMPORARY, Kind.UPDATE)

    /** Pictures an agent's open question still shows; that folder clears itself. */
    private const val ASK = "ask"
    private val OTHERS = setOf("update", "vscreen-rec", ASK)

    internal fun files(ctx: Context, kind: Kind): List<File> = when (kind) {
        Kind.TEMPORARY -> ShotStore.dir(ctx).listFiles()?.filter { it.isFile }.orEmpty() + VScreenRecorder.leftFiles() +
            ctx.cacheDir.listFiles()?.filter { it.name !in OTHERS }?.flatMap { f -> f.walkTopDown().filter { it.isFile } }.orEmpty()
        Kind.UPDATE -> UpdateFile.files(ctx)
        Kind.MODEL -> DetectorModels.downloadFiles(ctx)
        Kind.TASKS -> TaskLog.finishedFiles()
        Kind.LIVE -> LiveLog.files(ctx)
        Kind.LOGS -> AppLogger.files() + Audit.files()
    }

    fun sizes(ctx: Context): Map<Kind, Long> = Kind.entries.associateWith { k -> files(ctx, k).sumOf { it.length() } }

    /** Off the main thread. */
    fun clear(ctx: Context, kind: Kind) {
        when (kind) {
            Kind.TEMPORARY -> files(ctx, kind).forEach { it.delete() }
            Kind.UPDATE -> UpdateFile.keepOnly(ctx, null)
            Kind.MODEL -> DetectorModels.remove(ctx)
            Kind.TASKS -> TaskLog.clear()
            Kind.LIVE -> { LiveLog.clear(ctx); LiveLog.disk.submit {}.get() }
            Kind.LOGS -> { AppLogger.clear(); Audit.clear() }
        }
        AppLogger.info("Storage", "cleared ${kind.name.lowercase()}")
    }
}
