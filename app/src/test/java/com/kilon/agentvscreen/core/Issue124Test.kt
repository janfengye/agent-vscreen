package com.kilon.agentvscreen.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/** 2.0.4-beta7 (#124): idle reading models are closed in any mode; a left-over helper gives the port back. */
@RunWith(RobolectricTestRunner::class)
class Issue124Test {
    @Test fun readingModelsCloseOnlyAfterTheIdleTime() {
        val idle = VScreenPaddleOcr.IDLE_RELEASE_MS
        assertFalse("never used", VScreenPaddleOcr.idleLongEnough(10 * idle, 0L))
        assertFalse(VScreenPaddleOcr.idleLongEnough(1_000L + idle - 1, 1_000L))
        assertTrue(VScreenPaddleOcr.idleLongEnough(1_000L + idle, 1_000L))
        assertEquals(idle - 60_000L, VScreenPaddleOcr.nextIdleCheckMs(61_000L, 1_000L))
        assertEquals("a busy engine is not polled", 10_000L, VScreenPaddleOcr.nextIdleCheckMs(1_000L + idle, 1_000L))
    }

    private val table = """
          sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
           0: 0100007F:494D 00000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 123456 1 0000000000000000 100 0 0 10 0
           1: 0100007F:4957 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10234        0 654321 1 0000000000000000 100 0 0 10 0
           2: 0100007F:494E 0100007F:8000 01 00000000:00000000 00:00000000 00000000  2000        0 777777 1 0000000000000000 100 0 0 10 0
    """.trimIndent()

    @Test fun findsTheListeningSocketOfTheSameUidOnly() {
        assertEquals(123456L, StaleHelper.listenInode(table, 18765, 2000))
        assertNull("another uid's socket is never ours", StaleHelper.listenInode(table, 18775, 2000))
        assertNull("not listening", StaleHelper.listenInode(table, 18766, 2000))
    }

    @Test fun stopsOnlyALeftOverCopyOfThisHelper() {
        val me = "com.kilon.agentvscreen:vscreen"
        assertEquals(me, StaleHelper.nameOf("$me\u0000\u0000"))
        assertEquals(4321, StaleHelper.claimedPid("4321 18765\n"))
        assertNull(StaleHelper.claimedPid(""))
        assertTrue(StaleHelper.shouldStop(4321, 1234, me, me, emptySet()))
        assertFalse("never itself", StaleHelper.shouldStop(1234, 1234, me, me, emptySet()))
        assertFalse("another program", StaleHelper.shouldStop(4321, 1234, "com.example:svc", me, emptySet()))
        assertFalse("the helper of a clone or work profile", StaleHelper.shouldStop(4321, 1234, me, me, setOf(4321)))
        assertFalse("own name unknown", StaleHelper.shouldStop(4321, 1234, me, null, emptySet()))
    }

    @Test fun gateTakesTheWantedPortBackFromALeftOverHelper() {
        val old = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1) }
        val want = old.localPort
        val evicted = ArrayList<Pair<Int, Int>>()
        val claims = ArrayList<Pair<Int, Int>>()
        val gate = Gate(
            service = null, clock = { 10_000L }, shell = { _, _ -> 0 }, startWatchThread = false,
            evictStale = { port, user -> evicted += port to user; old.close(); true },
            claim = { user, port -> claims += user to port },
        )
        try {
            assertEquals(want, gate.start(want, 18775, "com.kilon.agentvscreen", "com.kilon.agentvscreen", 34, userId = 0))
            assertEquals(listOf(want to 0), evicted)
            assertEquals(listOf(0 to want), claims)
        } finally {
            gate.stop(); runCatching { old.close() }
        }
    }

    @Test fun gateMovesOnWhenThePortHolderIsNotALeftOverHelper() {
        val other = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1) }
        val want = other.localPort
        var asked = 0
        val gate = Gate(
            service = null, clock = { 10_000L }, shell = { _, _ -> 0 }, startWatchThread = false,
            evictStale = { _, _ -> asked++; false },
        )
        try {
            val p = gate.start(want, 18775, "com.kilon.agentvscreen", "com.kilon.agentvscreen", 34, userId = 0)
            assertTrue("listens further up the span, got $p", p > want)
            assertEquals(1, asked)
        } finally {
            gate.stop(); other.close()
        }
    }
}
