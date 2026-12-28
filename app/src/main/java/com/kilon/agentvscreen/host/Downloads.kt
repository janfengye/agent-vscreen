package com.kilon.agentvscreen.host

import android.content.Context
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.live.LiveNet
import com.kilon.agentvscreen.live.LiveRoute
import com.kilon.agentvscreen.live.LiveWay
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the app downloads because the user asked: a new version ([UpdateFile]), the larger icon model
 * ([com.kilon.agentvscreen.core.DetectorModels.Large]). It goes on with the app in the background ([DownloadService]).
 *
 * Getting a connection is what takes long, not the file: over a proxy one TLS handshake was measured at 6 to 10 s, and
 * a release file needs two (GitHub, then the host it points to). So all addresses and both ways out of the phone
 * (ADR-013) race for the first byte, and a page that offers a download can [prepare] it: a first small piece is fetched
 * and kept, which leaves the connections open for the rest. Measured to GitHub: 17.9 s from the tap to the first byte
 * without that. Holding the whole answer back instead would be simpler, but a proxy on the way goes on filling its
 * buffers, several MB of a user's data for a look at the notes.
 */
object Downloads {
    /** One address by one [way] out, the [turn]th choice among the ways; [connect] makes the connection object, no more. */
    class Source(val name: String, val url: String, val way: LiveWay = LiveWay.DIRECT, val turn: Int = 0, val connect: (String) -> HttpURLConnection) {
        fun open(): HttpURLConnection = connect(url)
        /** Where this one led to, asked without the detour. */
        internal fun straight(to: String) = if (to == url) null else Source("$name, straight", to, way, turn, connect)
    }

    /** The same file from any of [sources]; [size] and [sha256] as its publisher states them (0 / null: not stated). */
    class Plan(val sources: List<Source>, val file: File, val size: Long, val sha256: String?)

    /** Told to the user as it is. */
    class Refused(why: String) : Exception(why)

    /** Something to download; the same [id] is the same download. */
    interface Item {
        val id: String
        val title: String
        /** The page its notification leads to ([com.kilon.agentvscreen.ui.MainActivity.EXTRA_PAGE]). */
        val page: String
        /** May ask the network. */
        fun plan(ctx: Context): Plan
        /** The whole file, with the right hash: judge it and put it to use. Throws [Refused]. */
        fun finish(ctx: Context, file: File)
        /** What the notification says when it is done. */
        val done: String
        /** What a tap on that does; null: [page]. */
        fun next(ctx: Context): android.content.Intent? = null
    }

    sealed interface State {
        data object Connecting : State
        data class Loading(val got: Long, val total: Long, val perSecond: Long) : State
        data object Checking : State
        data object Done : State
        data class Failed(val why: String) : State
        val running: Boolean get() = this is Connecting || this is Loading || this is Checking
    }

    private const val TAG = "Downloads"
    private const val TRIES = 4
    private const val HEAD_START_MS = 2_500L
    private const val HOLD_MS = 5 * 60_000L
    private const val PIECE = 256 * 1024L
    /** Servers close a connection nobody uses after a minute or so. */
    private const val KEEP_MS = 40_000L
    private const val TELL_MS = 100L

    private class Run(val item: Item) {
        @Volatile var on = true
        val asked = CountDownLatch(1)
        @Volatile var connection: HttpURLConnection? = null
        /** The address that last gave something, without the detour that led there. */
        @Volatile var straight: Source? = null
        val wasAsked get() = asked.count == 0L
    }

    private val _states = MutableStateFlow<Map<String, State>>(emptyMap())
    val states = _states.asStateFlow()
    private val runs = LinkedHashMap<String, Run>()

    /** What runs because the user asked, oldest first. */
    @Synchronized internal fun running(): List<Pair<Item, State>> =
        runs.values.mapNotNull { r -> _states.value[r.item.id]?.takeIf { it.running }?.let { r.item to it } }

    /** The user may ask for [item] any moment: have its connection stand. Shows nowhere. [letGo] when they no longer may. */
    @Synchronized fun prepare(ctx: Context, item: Item) { if (item.id !in runs && _states.value[item.id] == null) launch(ctx.applicationContext, item) }

    @Synchronized fun letGo(id: String) { runs[id]?.takeIf { !it.wasAsked }?.let(::stop) }

    @Synchronized fun start(ctx: Context, item: Item) {
        val here = runs[item.id]
        if (here?.wasAsked == true) return
        _states.update { it + (item.id to State.Connecting) }
        // Asked for before its thread runs: else that may take it for a preparation and begin with a small piece.
        if (here != null) here.asked.countDown() else launch(ctx.applicationContext, item, asked = true)
        DownloadService.start(ctx.applicationContext, item.id)
    }

    /** Stop; what is there already is kept for the next time. Also puts away how the last one ended. */
    @Synchronized fun cancel(id: String) { runs[id]?.let(::stop); _states.update { it - id } }

    private fun stop(run: Run) {
        run.on = false
        run.asked.countDown()
        runs.remove(run.item.id)
        // Closing may wait for the network, and ends a read that does.
        run.connection?.let { c -> thread("close") { c.disconnect() } }
    }

    private fun thread(name: String, block: () -> Unit) = Thread(block, "vscreen-download-$name").apply { isDaemon = true }.start()

    private fun launch(ctx: Context, item: Item, asked: Boolean = false): Run = Run(item).also { run ->
        if (asked) run.asked.countDown()
        runs[item.id] = run
        thread(item.id) { work(ctx, run) }
    }

    private fun work(ctx: Context, run: Run) {
        val item = run.item
        var end: State? = null
        fun say(s: State) = synchronized(this) { if (run.on && run.wasAsked) _states.update { it + (item.id to s) } }
        try {
            val t0 = System.nanoTime()
            val plan = item.plan(ctx)
            val part = File(plan.file.path + ".part")
            if (!plan.file.isFile) {
                plan.file.parentFile?.mkdirs()
                if (!run.wasAsked) warm(plan, part, run)
                if (!run.wasAsked || !run.on) return
                val speed = Speed(); val t1 = System.nanoTime(); val from = part.length()
                val whole = fetch(plan.sources, part, plan.size, { run.on }, run.straight, seen = { c, by ->
                    run.connection = c
                    AppLogger.info(TAG, "${item.id}: ${by.name} gives it, ${(System.nanoTime() - t1) / 1_000_000} ms after it was asked for${if (from > 0L) ", from $from" else ""}")
                }) { got, total -> say(State.Loading(got, total, speed.at(got))) }
                if (!whole) return
                say(State.Checking)
                if (plan.sha256 != null && sha256(part) != plan.sha256) { part.delete(); throw Refused(tr(S.update_bad_file)) }
                if (!part.renameTo(plan.file)) throw IOException("rename")
            }
            if (!run.asked.await(HOLD_MS, TimeUnit.MILLISECONDS) || !run.on) return
            say(State.Checking)
            item.finish(ctx, plan.file)
            AppLogger.info(TAG, "${item.id}: done after ${(System.nanoTime() - t0) / 1_000_000} ms")
            end = State.Done
        } catch (e: Exception) {
            AppLogger.warning(TAG, "${item.id}: ${e.javaClass.simpleName} ${e.message}")
            end = State.Failed(if (e is Refused) e.message!! else tr(S.update_broke_off, e.message?.takeIf { e is IOException && it.length < 60 } ?: e.javaClass.simpleName))
        } finally {
            val told = synchronized(this) {
                if (runs[item.id] === run) runs.remove(item.id)
                end?.let(::say)
                run.on && run.wasAsked
            }
            if (told) end?.let { DownloadService.ended(ctx, item, it) }
        }
    }

    /** A small piece now and one now and then, until the user asks or a good while has passed. Best effort. */
    private fun warm(plan: Plan, part: File, run: Run) {
        val t0 = System.nanoTime()
        try {
            while (run.on && !run.wasAsked && part.length() + 2 * PIECE < plan.size && (System.nanoTime() - t0) / 1_000_000 < HOLD_MS) {
                val from = part.length()
                val (s, c) = race(listOfNotNull(run.straight) + plan.sources, from, from + PIECE, HEAD_START_MS) { run.on }
                run.connection = c
                pour(c, part, from, from + PIECE, plan.size, { run.on }) { _, _ -> }
                if (from == 0L || run.straight == null) AppLogger.info(TAG, "${run.item.id}: ready after ${(System.nanoTime() - t0) / 1_000_000} ms by ${s.name}")
                run.straight = s.straight(c.url.toString()) ?: run.straight
                run.asked.await(KEEP_MS, TimeUnit.MILLISECONDS)
            }
        } catch (e: IOException) {
            if (e is Stale) part.delete()
            AppLogger.info(TAG, "${run.item.id}: not ready ahead: ${e.message}")
            run.asked.await(HOLD_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** Bytes per second over the last two seconds. */
    internal class Speed(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
        private val seen = ArrayDeque<Pair<Long, Long>>()
        fun at(got: Long): Long {
            val t = now()
            seen.addLast(t to got)
            while (seen.size > 2 && t - seen.first().first > 2_000L) seen.removeFirst()
            val (t0, g0) = seen.first()
            return if (t > t0) (got - g0) * 1_000L / (t - t0) else 0L
        }
    }

    /** [url] by each way out of this phone, the likely one first. */
    fun ways(ctx: Context, name: String, url: String, hosts: List<String>, accept: String = "*/*"): List<Source> = LiveNet.ways(LiveNet.vpn(ctx)).mapIndexed { i, w ->
        Source("$name $w", url, w, i) { LiveRoute(w, hosts).open(it).apply { setRequestProperty("Accept", accept) } }
    }

    /**
     * Bring [part] to its end from any of [sources]; true when it is whole, false when no longer [wanted]. [first] is
     * asked before the others. A connection that breaks is followed by a new race, begun by another source; only [TRIES]
     * in a row without a byte give up. [seen] gets each connection that is about to give something.
     */
    internal fun fetch(sources: List<Source>, part: File, size: Long, wanted: () -> Boolean, first: Source? = null,
        headStartMs: Long = HEAD_START_MS, pauseMs: Long = 1_000L, seen: (HttpURLConnection, Source) -> Unit = { _, _ -> }, on: (Long, Long) -> Unit): Boolean {
        var turn = 0; var idle = 0; var known = first
        while (wanted()) {
            if (size > 0L && part.length() > size) part.delete()
            val from = part.length()
            if (size > 0L && from == size) return true
            try {
                val (s, c) = race(listOfNotNull(known) + sources.drop(turn) + sources.take(turn), from, 0L, headStartMs, wanted)
                seen(c, s)
                known = s.straight(c.url.toString()) ?: known
                pour(c, part, from, 0L, size, wanted, on)
                if (wanted()) return true
            } catch (e: IOException) {
                if (!wanted()) return false
                if (e is Stale) part.delete()
                if (part.length() > from) idle = 0 else { idle++; known = null }
                if (idle >= TRIES) throw e
                turn = (turn + 1) % sources.size
                Thread.sleep(pauseMs * idle)
            }
        }
        return false
    }

    /** What is there does not fit the file any more. */
    private class Stale : IOException("HTTP 416")

    /**
     * The first of [sources] that answers with the file from byte [from] on, up to [to] unless that is 0. Each begins [headStartMs] after the one
     * before it, or as soon as one fails; the others are closed. Without any, the failure that came last.
     */
    internal fun race(sources: List<Source>, from: Long, to: Long, headStartMs: Long, wanted: () -> Boolean): Pair<Source, HttpURLConnection> {
        val answers = LinkedBlockingQueue<Pair<Source, Result<HttpURLConnection>>>()
        val made = Collections.synchronizedList(ArrayList<HttpURLConnection>())
        val over = AtomicBoolean()
        var next = 0; var open = 0; var last: Throwable? = null; var begun = 0L
        fun begin() {
            val s = sources[next++]; open++; begun = System.nanoTime()
            thread("race") {
                val r = runCatching {
                    val c = s.open().also { made += it }
                    c.connectTimeout = 10_000; c.readTimeout = 20_000
                    c.setRequestProperty("User-Agent", "Agent-VScreen")
                    c.setRequestProperty("Accept-Encoding", "identity")
                    if (from > 0L || to > 0L) c.setRequestProperty("Range", "bytes=$from-${if (to > 0L) "${to - 1}" else ""}")
                    val code = c.responseCode
                    if (code == 416) throw Stale()
                    if (code != 200 && code != 206) throw IOException("HTTP $code")
                    c
                }
                // Late: whoever closed the others may not have seen this one.
                if (over.get()) r.getOrNull()?.disconnect() else answers.put(s to r)
            }
        }
        var won: HttpURLConnection? = null
        try {
            begin()
            while (open > 0 && wanted()) {
                val (s, r) = answers.poll(100, TimeUnit.MILLISECONDS) ?: run {
                    if (next < sources.size && (System.nanoTime() - begun) / 1_000_000 >= headStartMs) begin()
                    null
                } ?: continue
                open--
                r.getOrNull()?.let { won = it; return s to it }
                last = r.exceptionOrNull()
                AppLogger.info(TAG, "${s.name}: ${last?.javaClass?.simpleName} ${last?.message}")
                if (next < sources.size) begin()
            }
            throw last as? IOException ?: IOException(last?.message ?: "stopped")
        } finally {
            over.set(true)
            val rest = synchronized(made) { made.filter { it !== won } }
            if (rest.isNotEmpty()) thread("close") { rest.forEach { runCatching { it.disconnect() } } }
        }
    }

    /**
     * Append what [c] gives to [part], or begin it anew when the server does; up to [to] unless that is 0. Throws when it
     * ends early. A connection read to its end is left open for the next request.
     */
    private fun pour(c: HttpURLConnection, part: File, from: Long, to: Long, size: Long, wanted: () -> Boolean, on: (Long, Long) -> Unit) {
        var over = false
        try {
            val more = c.responseCode == 206 && from > 0L
            var got = if (more) from else 0L
            val total = if (size > 0L) size else c.contentLengthLong.let { if (it > 0L) got + it else 0L }
            val end = if (to > 0L) to else total
            var told = System.nanoTime()
            on(got, total)
            val i = c.inputStream
            FileOutputStream(part, more).use { o ->
                val b = ByteArray(64 * 1024)
                while (wanted()) {
                    val n = i.read(b)
                    if (n < 0) { over = true; break }
                    if (size > 0L && got + n > size) throw Stale()
                    o.write(b, 0, n); got += n
                    val t = System.nanoTime()
                    if ((t - told) / 1_000_000 >= TELL_MS) { told = t; on(got, total) }
                    // The server gives all of it although a piece was asked for.
                    if (to > 0L && got > to) break
                }
            }
            if (wanted() && got < end) throw IOException("$got / $end")
        } finally { if (!over) c.disconnect() }
    }

    /** A small text from the first of [sources] that has it, and which one that was. */
    internal fun text(sources: List<Source>, limit: Int): Pair<Source, String> {
        val (s, c) = race(sources, 0L, 0L, HEAD_START_MS) { true }
        try {
            val b = c.inputStream.use { i -> val o = java.io.ByteArrayOutputStream(); val k = ByteArray(16 * 1024)
                while (true) { val n = i.read(k); if (n < 0) break; o.write(k, 0, n); if (o.size() > limit) throw IOException("too large") }; o.toByteArray() }
            return s to b.toString(Charsets.UTF_8)
        } finally { c.disconnect() }
    }

    internal fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(64 * 1024); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }
}
