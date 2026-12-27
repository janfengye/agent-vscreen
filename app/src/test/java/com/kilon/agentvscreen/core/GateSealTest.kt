package com.kilon.agentvscreen.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/** Someone else on the port the app has left: Gate must hand them nothing. */
class GateSealTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val open = ArrayList<AutoCloseable>()
    private val appKey = ByteArray(GateSeal.KEY) { 7 }
    /** No waking, no waiting: what is not the app is turned away at once. */
    private val gate = Gate(service = null, clock = { System.currentTimeMillis() }, shell = { _, _ -> 1 }, sleepFn = {}, startWatchThread = false)

    @After fun done() { gate.stop(); open.forEach { runCatching { it.close() } } }

    private fun freePort() = ServerSocket(0, 1, local).use { it.localPort }

    /** Listens where the app would, does [first] with a connection and keeps what comes after. */
    private inner class Listener(val first: (Socket) -> Unit) {
        val got: MutableList<String> = Collections.synchronizedList(ArrayList())
        val server = ServerSocket(0, 16, local).also { open += it }
        init {
            Thread { runCatching { while (true) { val s = server.accept(); Thread { runCatching { s.use {
                s.soTimeout = 1_000
                first(s)
                val b = ByteArray(4_096); val n = s.getInputStream().read(b)
                if (n > 0) { got += String(b, 0, n); s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray()) }
            } } }.start() } } }.apply { isDaemon = true }.start()
        }
    }

    private fun ask(port: Int): String = Socket(local, port).use { c ->
        c.soTimeout = 15_000
        c.getOutputStream().write("GET /v2/ping HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer avs_secret\r\n\r\n".toByteArray())
        val o = ByteArrayOutputStream(); runCatching { c.getInputStream().copyTo(o) }; o.toString()
    }

    private fun through(l: Listener): String {
        val p = gate.start(freePort(), l.server.localPort, "pkg", "pkg", 34, appKey)
        assertTrue(p > 0)
        return ask(p)
    }

    @Test fun theAppGetsTheRequest() {
        val app = Listener { assertTrue(GateSeal.answer(it, appKey)) }
        assertTrue(through(app).endsWith("ok"))
        assertTrue(app.got.single().contains("avs_secret"))
    }

    @Test fun theOldAcknowledgementAloneGetsNothing() {
        val thief = Listener { it.getOutputStream().write(Gate.ACCEPT_ACK_BYTE); it.getInputStream().skip(GateSeal.ASK.toLong()) }
        assertTrue(through(thief).startsWith("HTTP/1.1 503"))
        assertEquals(emptyList<String>(), thief.got.toList())
    }

    @Test fun anAnswerHeardBeforeIsWorthNothing() {
        // What the app said to a question of the thief's own, on this very port.
        val port = freePort(); val heard = ServerSocket(port, 1, local).use { s ->
            Thread { runCatching { s.accept().use { GateSeal.answer(it, appKey) } } }.start()
            Socket(local, port).use { c -> c.getOutputStream().write(ByteArray(GateSeal.ASK)); c.getInputStream().readNBytes(33) }
        }
        assertEquals(33, heard.size)
        val thief = Listener { it.getInputStream().readNBytes(GateSeal.ASK); it.getOutputStream().write(heard) }
        assertTrue(through(thief).startsWith("HTTP/1.1 503"))
        assertEquals(emptyList<String>(), thief.got.toList())
    }

    @Test fun theAppElsewhereCannotBeMadeToAnswerForAnother() {
        val app = Listener { GateSeal.answer(it, appKey) }
        val thief = Listener { t ->
            val question = t.getInputStream().readNBytes(GateSeal.ASK)
            Socket(local, app.server.localPort).use { a -> a.getOutputStream().write(question); t.getOutputStream().write(a.getInputStream().readNBytes(33)) }
        }
        assertTrue(through(thief).startsWith("HTTP/1.1 503"))
        assertEquals(emptyList<String>(), thief.got.toList())
    }

    @Test fun thePublicForwarderAsksToo() {
        val thief = Listener { it.getOutputStream().write(Gate.ACCEPT_ACK_BYTE); it.getInputStream().skip(GateSeal.ASK.toLong()) }
        assertTrue(gate.start(freePort(), freePort(), "pkg", "pkg", 34, appKey) > 0)
        val p = gate.configurePublic(freePort(), thief.server.localPort, appKey)
        assertTrue(p > 0)
        assertTrue(ask(p).startsWith("HTTP/1.1 503"))
        assertEquals(emptyList<String>(), thief.got.toList())
        val app = Listener { GateSeal.answer(it, appKey) }
        gate.configurePublic(p, app.server.localPort, appKey); gate.beat()
        assertTrue(ask(p).endsWith("ok"))
    }

    @Test fun withoutTheAppsKeyNothingIsForwarded() {
        val app = Listener { GateSeal.answer(it, appKey) }
        assertEquals(-1, gate.start(freePort(), app.server.localPort, "pkg", "pkg", 34, ByteArray(0)))
        val p = gate.start(freePort(), app.server.localPort, "pkg", "pkg", 34, ByteArray(GateSeal.KEY) { 8 })
        assertTrue(ask(p).startsWith("HTTP/1.1 503"))
        assertEquals(emptyList<String>(), app.got.toList())
    }

    @Test fun whoSaysNothingIsNotWaitedForLong() {
        ServerSocket(0, 1, local).use { s ->
            Socket(local, s.localPort).use {
                s.accept().use { a -> val t = System.nanoTime(); assertFalse(GateSeal.answer(a, appKey)); assertTrue((System.nanoTime() - t) / 1_000_000 < 2_000) }
            }
        }
    }
}
