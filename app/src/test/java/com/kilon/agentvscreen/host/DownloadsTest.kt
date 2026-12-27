package com.kilon.agentvscreen.host

import android.content.Context
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class DownloadsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val body = ByteArray(900_000) { (it * 31 + it / 7).toByte() }
    /** One host. [gives]: what its next connections do: bytes until they break off, an HTTP code from 400, or null for all. */
    private inner class Host(val delayMs: Long = 0L, val resumes: Boolean = true, vararg gives: Int?) : AutoCloseable {
        val asked: MutableList<String?> = Collections.synchronizedList(ArrayList())
        private val script = Collections.synchronizedList(gives.toMutableList())
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        init { hosts += this; Thread { runCatching { while (true) { val c = server.accept(); Thread { runCatching { c.use(::serve) } }.start() } } }.apply { isDaemon = true }.start() }
        private fun serve(c: java.net.Socket) {
            val r = c.getInputStream().bufferedReader()
            val head = generateSequence { r.readLine()?.takeIf { it.isNotEmpty() } }.toList()
            if (head.isEmpty()) return
            val range = head.firstOrNull { it.startsWith("Range:", true) }?.substringAfter("bytes=")?.trim()
            asked += range
            Thread.sleep(delayMs)
            val now = synchronized(script) { if (script.isEmpty()) null else script.removeAt(0) }
            val o = c.getOutputStream()
            if (now != null && now in 400..599) { o.write("HTTP/1.1 $now X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
            val part = range?.takeIf { resumes }
            val from = part?.substringBefore('-')?.toInt() ?: 0
            val to = part?.substringAfter('-')?.toIntOrNull()?.plus(1) ?: body.size
            o.write("HTTP/1.1 ${if (part != null) "206 Partial" else "200 OK"}\r\nContent-Length: ${to - from}\r\nConnection: close\r\n\r\n".toByteArray())
            o.write(body, from, minOf(to - from, now ?: Int.MAX_VALUE)); o.flush()
        }
        val source = Downloads.Source("h", "http://127.0.0.1:${server.localPort}/a") { URL(it).openConnection() as HttpURLConnection }
        override fun close() = server.close()
    }
    private val hosts = ArrayList<Host>()
    private val part by lazy { File(tmp.root, "a.part") }

    @After fun done() { Downloads.cancel("t"); hosts.toList().forEach { it.close() } }

    private fun get(vararg from: Host, size: Long = body.size.toLong(), headStartMs: Long = 60_000L, wanted: () -> Boolean = { true }, on: (Long, Long) -> Unit = { _, _ -> }) =
        Downloads.fetch(from.map { it.source }, part, size, wanted, null, headStartMs, 1L, on = on)

    @Test fun aBrokenDownloadGoesOnWhereItStoppedFromTheNextSource() {
        val a = Host(gives = arrayOf(200_000)); val b = Host(gives = arrayOf(700))
        var last = 0L to 0L
        assertTrue(get(a, b) { got, total -> last = got to total })
        assertArrayEquals(body, part.readBytes())
        assertEquals(listOf(null, "200700-"), a.asked.toList()); assertEquals(listOf("200000-"), b.asked.toList())
        assertEquals(body.size.toLong(), last.second)
        assertTrue(get(a, b)); assertEquals("a whole file needs no connection", 3, a.asked.size + b.asked.size)
    }

    @Test fun aServerThatStartsOverIsNotAppendedTo() {
        part.writeBytes(ByteArray(5_000) { 9 })
        assertTrue(get(Host(resumes = false)))
        assertArrayEquals(body, part.readBytes())
    }

    @Test fun givesUpOnlyWhenNothingComesAnyMore() {
        val a = Host(gives = arrayOf(503, 503, 503, 503))
        assertEquals("HTTP 503", assertThrows(IOException::class.java) { get(a) }.message)
        assertEquals(4, a.asked.size)
    }

    @Test fun whatNoLongerFitsIsBegunAnew() {
        part.writeBytes(ByteArray(5_000))
        val a = Host(gives = arrayOf(416))
        assertTrue(get(a))
        assertEquals(listOf("5000-", null), a.asked.toList()); assertArrayEquals(body, part.readBytes())
    }

    @Test fun stopsWhenNoLongerWantedAndKeepsWhatIsThere() {
        var seen = false
        assertFalse(get(Host(gives = arrayOf(300_000)), wanted = { !seen }) { _, _ -> seen = part.length() > 0L || seen; if (!seen) seen = true })
        assertTrue(part.length() < body.size)
    }

    @Test fun aSlowSourceIsOvertakenAndAFailedOneNotWaitedFor() {
        val slow = Host(delayMs = 8_000); val quick = Host()
        val t0 = System.nanoTime()
        assertTrue(get(slow, quick, headStartMs = 200L))
        assertTrue("overtaken", (System.nanoTime() - t0) / 1_000_000 < 6_000)
        assertArrayEquals(body, part.readBytes())
        part.delete()
        val t1 = System.nanoTime()
        assertTrue(get(Host(gives = arrayOf(404)), quick, headStartMs = 60_000L))
        assertTrue("the next begins at once", (System.nanoTime() - t1) / 1_000_000 < 6_000)
    }

    private inner class Thing(val host: Host, val hash: String?) : Downloads.Item {
        override val id = "t"; override val title = "Thing"; override val page = "SETTINGS"; override val done = "done"
        val file = File(tmp.root, "thing"); var used = 0
        override fun plan(ctx: Context) = Downloads.Plan(listOf(host.source), file, body.size.toLong(), hash)
        override fun finish(ctx: Context, file: File) { used++; if (hash == null) throw Downloads.Refused("not this one") }
    }
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun until(what: String, ok: () -> Boolean) { val t = System.nanoTime(); while (!ok()) { assertTrue(what, (System.nanoTime() - t) / 1_000_000 < 10_000); Thread.sleep(10) } }
    private val state get() = Downloads.states.value["t"]
    private val hash by lazy { File(tmp.root, "whole").apply { writeBytes(body) }.let(Downloads::sha256) }

    @Test fun aPreparedDownloadTakesASmallPieceUnseenAndGoesOnFromIt() {
        val h = Host(); val thing = Thing(h, hash); val piece = File(thing.file.path + ".part")
        Downloads.prepare(ctx, thing)
        until("a piece") { piece.length() == 262_144L }
        Thread.sleep(200)
        assertEquals("no more than that", 262_144L, piece.length())
        assertEquals(null, state); assertEquals(0, Downloads.running().size)
        Downloads.start(ctx, thing); Downloads.start(ctx, thing)
        until("done") { state is Downloads.State.Done }
        assertEquals(listOf("0-262143", "262144-"), h.asked.toList()); assertEquals(1, thing.used)
        assertArrayEquals(body, thing.file.readBytes())
    }

    @Test fun aServerThatGivesItAllIsStoppedAfterThePiece() {
        val thing = Thing(Host(resumes = false), hash); val piece = File(thing.file.path + ".part")
        Downloads.prepare(ctx, thing); until("a piece") { piece.length() >= 262_144L }
        Thread.sleep(200)
        assertTrue(piece.length() < 400_000L)
        Downloads.start(ctx, thing); until("done") { state is Downloads.State.Done }
        assertArrayEquals(body, thing.file.readBytes())
    }

    @Test fun lettingGoEndsOnlyWhatNobodyAskedFor() {
        val h = Host(); val thing = Thing(h, hash)
        Downloads.prepare(ctx, thing); until("a piece") { File(thing.file.path + ".part").length() == 262_144L }
        Downloads.letGo("t"); Thread.sleep(200)
        assertFalse(thing.file.exists()); assertEquals(1, h.asked.size)
        Downloads.start(ctx, thing); Downloads.letGo("t")
        until("done") { state is Downloads.State.Done }
        assertEquals("the piece is not fetched twice", listOf("0-262143", "262144-"), h.asked.toList())
    }

    @Test fun aFailedPreparationDoesNotSpoilTheDownload() {
        val h = Host(gives = arrayOf(503)); val thing = Thing(h, hash)
        Downloads.prepare(ctx, thing); until("asked") { h.asked.size == 1 }; Thread.sleep(200)
        Downloads.start(ctx, thing); until("done") { state is Downloads.State.Done }
        assertArrayEquals(body, thing.file.readBytes())
    }

    @Test fun aWrongFileIsDeletedAndARefusalTold() {
        val bad = Thing(Host(), "00")
        Downloads.start(ctx, bad); until("failed") { state is Downloads.State.Failed }
        assertFalse(bad.file.exists()); assertFalse(File(bad.file.path + ".part").exists()); assertEquals(0, bad.used)
        val refused = Thing(Host(), null)
        Downloads.start(ctx, refused); until("refused") { (state as? Downloads.State.Failed)?.why == "not this one" }
        Downloads.cancel("t"); assertEquals(null, state)
    }

    @Test fun theSpeedIsThatOfTheLastSeconds() {
        var now = 0L; val s = Downloads.Speed { now }
        assertEquals(0L, s.at(0)); now = 1_000; assertEquals(500L, s.at(500))
        for (i in 2..6) { now = i * 1_000L; s.at(500L + (i - 1) * 4_000L) }
        assertEquals(4_000L, s.at(20_500L))
    }
}
