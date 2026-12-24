package com.kilon.agentvscreen.core

import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import com.kilon.agentvscreen.core.VScreenRemoteDisplay.Binding
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DisplayBindingTest {
    private val workers = Executors.newFixedThreadPool(4)
    private val callbacks = LinkedBlockingQueue<ServiceConnection>()
    private val binds = AtomicInteger()
    private val pings = AtomicInteger()
    private val losses = AtomicInteger()
    private fun binding(timeout: Long = 10_000) = Binding(
        bind = { conn, _ -> binds.incrementAndGet(); callbacks.add(conn) },
        ping = { pings.incrementAndGet() }, lost = { losses.incrementAndGet() }, timeoutMs = timeout,
    )
    private fun callback() = checkNotNull(callbacks.poll(3, SECONDS))
    @After fun close() { workers.shutdownNow() }

    @Test fun concurrentCallsShareOneRegistrationAndOneVerifiedResult() {
        val binding = binding()
        val ready = CountDownLatch(4)
        val calls = List(4) { i -> workers.submit<IBinder> {
            ready.countDown(); ready.await()
            binding.service("caller$i").getOrThrow()
        } }
        val b = Binder()
        callback().onServiceConnected(null, b)
        calls.forEach { assertSame(b, it.get(3, SECONDS)) }
        assertEquals(1, binds.get())
        assertEquals(1, pings.get())
    }

    @Test fun timeoutIsSharedUntilForceAndStaleDisconnectCannotClearReplacement() {
        val b = Binder()
        val binding = Binding(bind = { conn, _ ->
            if (binds.incrementAndGet() == 1) callbacks.add(conn) else conn.onServiceConnected(null, b)
        }, ping = {}, lost = { losses.incrementAndGet() }, timeoutMs = 10)
        val failure = binding.service("list").exceptionOrNull()!!
        val old = callback()
        assertTrue(failure.techMessage().contains("Timed out"))
        repeat(4) { assertSame(failure, binding.service("passive").exceptionOrNull()) }
        assertEquals(1, binds.get())
        assertSame(b, binding.service("fix", force = true).getOrThrow())
        old.onServiceConnected(null, Binder())
        old.onServiceDisconnected(null)
        assertSame(b, binding.live)
        assertEquals(0, losses.get())
        assertEquals(2, binds.get())
    }

    @Test fun lateBinderIsNotPublishedUntilVerifiedAndNeedsNoRebind() {
        val binding = binding(10)
        assertTrue(binding.service("gate").isFailure)
        val b = Binder()
        callback().onServiceConnected(null, b)
        assertNull(binding.live)
        assertEquals(0, pings.get())
        assertSame(b, binding.service("list").getOrThrow())
        assertNull(binding.error)
        assertEquals(1, binds.get())
    }

    @Test fun failedRecheckInvalidatesLiveBinderAndSharesTheFailure() {
        val b = Binder()
        val binding = Binding(bind = { conn, _ -> binds.incrementAndGet(); conn.onServiceConnected(null, b) },
            ping = { if (pings.incrementAndGet() == 2) error("PING failed") }, lost = {})
        assertSame(b, binding.service("gate").getOrThrow())
        val failure = binding.service("fix", force = true, verify = true).exceptionOrNull()!!
        assertNull(binding.live)
        assertSame(failure, binding.service("list").exceptionOrNull())
        assertEquals(1, binds.get())
        assertSame(b, binding.service("fix", force = true, verify = true).getOrThrow())
        assertEquals(2, binds.get())
    }

    @Test fun disconnectAndShutdownWakePendingWaitsAndInvalidateCallbacks() {
        val binding = binding()
        val pending = workers.submit<Boolean> { binding.service("list").isFailure }
        callback().onServiceDisconnected(null)
        assertTrue(pending.get(2, SECONDS))
        val retry = workers.submit<Boolean> { binding.service("fix", force = true).isFailure }
        val old = callback()
        binding.shutdown { _, _ -> fail("no verified service to destroy") }
        assertTrue(retry.get(2, SECONDS))
        old.onServiceConnected(null, Binder())
        assertNull(binding.live)
    }
}
