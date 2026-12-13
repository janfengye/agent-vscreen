package com.kilon.agentvscreen.core

import java.io.File

/**
 * 2.0.4-beta7 (#124: after a force stop an older `:vscreen` helper still held 127.0.0.1:18765, so the restarted app
 * moved to 18766 while fixed client addresses kept reaching the old helper).
 *
 * Runs in the privileged helper. Each helper's [Gate] notes "pid port" in a small claim file for the Android user
 * whose app started it. When the wanted port is taken, the helper looks up who listens there. It stops that process
 * only when it is another copy of this same helper (same uid, same process name, not itself) that no other user's
 * claim file names, so a copy of the app in a work profile or a clone keeps its own helper.
 */
internal object StaleHelper {
    private const val DIR = "/data/local/tmp"
    private const val PREFIX = "avs-gate-u"

    fun claimFile(userId: Int, dir: String = DIR): File = File(dir, "$PREFIX$userId.txt")

    /** Pure: the inode of the socket that [uid] has listening (state 0A) on [port] in a /proc/net/tcp(6) text. */
    fun listenInode(table: String, port: Int, uid: Int): Long? {
        val hex = ":%04X".format(port)
        return table.lineSequence().map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { f -> f.size > 9 && f[1].uppercase().endsWith(hex) && f[3] == "0A" && f[7].toIntOrNull() == uid }
            ?.get(9)?.toLongOrNull()?.takeIf { it > 0L }
    }

    /** Pure: the pid in a claim file's text ("pid port"), or null. */
    fun claimedPid(text: String?): Int? = text?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()?.takeIf { it > 0 }

    /** Pure: the process name in a /proc/<pid>/cmdline text (up to the first NUL). */
    fun nameOf(cmdline: String?): String? = cmdline?.substringBefore('\u0000')?.trim()?.takeIf { it.isNotEmpty() }

    /** Pure: whether the process holding the port is a left-over copy of this helper that may be stopped. */
    fun shouldStop(holderPid: Int, myPid: Int, holderName: String?, myName: String?, claimedByOtherUsers: Set<Int>): Boolean =
        holderPid > 0 && holderPid != myPid && !myName.isNullOrBlank() && holderName == myName && holderPid !in claimedByOtherUsers

    /** Note that this helper serves [userId] and listens on [port]. */
    fun writeClaim(userId: Int, port: Int) {
        if (userId < 0) return
        runCatching { claimFile(userId).writeText("${android.os.Process.myPid()} $port\n") }
    }

    /**
     * Stop a left-over helper listening on [port], if there is one. True when one was stopped and the port is free to
     * try again. Never throws.
     */
    fun evict(port: Int, userId: Int): Boolean = runCatching {
        val myPid = android.os.Process.myPid()
        val myUid = android.os.Process.myUid()
        val table = listOf("/proc/net/tcp", "/proc/net/tcp6").joinToString("\n") { runCatching { File(it).readText() }.getOrDefault("") }
        val inode = listenInode(table, port, myUid) ?: return@runCatching false
        val target = "socket:[$inode]"
        val holder = File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().firstNotNullOfOrNull { p ->
            val fds = File(p, "fd").listFiles() ?: return@firstNotNullOfOrNull null
            if (fds.any { fd -> runCatching { android.system.Os.readlink(fd.path) }.getOrNull() == target }) p.name.toInt() else null
        } ?: return@runCatching false
        fun name(pid: Int) = nameOf(runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull())
        val myName = name(myPid)
        val others = File(DIR).listFiles { f -> f.name.startsWith(PREFIX) && f.name != claimFile(userId).name }.orEmpty()
            .mapNotNull { f -> claimedPid(runCatching { f.readText() }.getOrNull()) }
            .filter { pid -> File("/proc/$pid").exists() && name(pid) == myName }
            .toSet()
        val holderName = name(holder)
        if (!shouldStop(holder, myPid, holderName, myName, others)) {
            System.err.println("vscreen-gate: port $port is held by pid $holder ($holderName), not a left-over helper of this user")
            return@runCatching false
        }
        System.err.println("vscreen-gate: port $port is held by a left-over helper (pid $holder), stopping it")
        android.os.Process.sendSignal(holder, 15)
        if (!waitGone(holder, 1_500L)) {
            android.os.Process.sendSignal(holder, 9)
            waitGone(holder, 1_000L)
        }
        true // the caller's next bind says whether the port came free
    }.getOrDefault(false)

    private fun waitGone(pid: Int, ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (!File("/proc/$pid").exists()) return true
            Thread.sleep(50L)
        }
        return !File("/proc/$pid").exists()
    }
}
