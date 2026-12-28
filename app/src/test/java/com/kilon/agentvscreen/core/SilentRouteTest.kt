package com.kilon.agentvscreen.core

import android.app.Application
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioManager
import org.robolectric.shadows.ShadowBinder
import org.robolectric.util.ReflectionHelpers

/** #154: the second way to silence an app is built from hidden framework classes; this runs it on the real ones. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 35], shadows = [SilentRouteTest.Audio::class, SilentRouteTest.Caller::class])
class SilentRouteTest {
    @Implements(value = AudioManager::class)
    class Audio : ShadowAudioManager() {
        @Implementation override fun registerAudioPolicy(p: Any): Int {
            askedAs = android.os.Binder.getCallingUid()
            if (refuse) return AudioManager.ERROR
            there += p; ReflectionHelpers.callInstanceMethod<Any?>(p, "setRegistration", ReflectionHelpers.ClassParameter.from(String::class.java, "7"))
            return 0
        }
        @Implementation override fun unregisterAudioPolicy(p: Any) { there -= p }
    }

    /** Robolectric's Binder knows a calling uid, but clearing it does nothing there. It is one for all threads: only [tested] may touch it. */
    @Implements(value = android.os.Binder::class)
    class Caller : ShadowBinder() {
        companion object {
            @JvmStatic @Implementation fun clearCallingIdentity(): Long =
                if (Thread.currentThread() !== tested) 0L else android.os.Binder.getCallingUid().toLong().also { setCallingUid(android.os.Process.myUid()) }
            @JvmStatic @Implementation fun restoreCallingIdentity(token: Long) { if (Thread.currentThread() === tested) setCallingUid(token.toInt()) }
        }
    }

    private companion object { val there = ArrayList<Any>(); var refuse = false; var askedAs = -1; @Volatile var tested: Thread? = null }

    private val route = SilentRoute { RuntimeEnvironment.getApplication() }

    @org.junit.Before fun clean() { there.clear(); refuse = false }

    @Test fun whatOneAppPlaysGoesToALoopbackAndNothingElseDoes() {
        assertTrue(route.take(10_123, SilentRoute.Why.SCREEN))
        val config = ReflectionHelpers.callInstanceMethod<Any>(there.single(), "getConfig")
        val mix = ReflectionHelpers.callInstanceMethod<List<Any>>(config, "getMixes").single()
        assertEquals("loopback only: not to the speaker as well", 2, ReflectionHelpers.callInstanceMethod<Int>(mix, "getRouteFlags"))
        val criterion = ReflectionHelpers.callInstanceMethod<List<Any>>(ReflectionHelpers.callInstanceMethod<Any>(mix, "getRule"), "getCriteria").single()
        assertEquals(4, ReflectionHelpers.callInstanceMethod<Int>(criterion, "getRule"))
        assertEquals(10_123, ReflectionHelpers.callInstanceMethod<Int>(criterion, "getIntProp"))
        assertEquals(mapOf(10_123 to false), route.state())
    }

    @Test fun aReasonThatEndsLeavesTheOther() {
        route.take(10_123, SilentRoute.Why.SCREEN); route.take(10_123, SilentRoute.Why.HAND)
        assertEquals("one route for both", 1, there.size)
        route.give(10_123, SilentRoute.Why.SCREEN)
        assertTrue(route.holds(10_123)); assertEquals(1, there.size)
        route.give(10_123, SilentRoute.Why.HAND)
        assertFalse(route.holds(10_123)); assertTrue(there.isEmpty())
    }

    /** As root the system believes whom we name: it must not be the app that called us. */
    @Test fun soundIsRoutedInOurOwnNameNotTheCallers() {
        ShadowBinder.setCallingUid(10_192); tested = Thread.currentThread()
        try {
            assertTrue(route.take(10_123, SilentRoute.Why.SCREEN))
            assertEquals(android.os.Process.myUid(), askedAs)
            assertEquals("the caller is the caller again", 10_192, android.os.Binder.getCallingUid())
        } finally { tested = null; ShadowBinder.reset() }
    }

    @Test fun aSystemThatRefusesIsReportedAndNothingStays() {
        refuse = true
        assertFalse(route.take(10_123, SilentRoute.Why.SCREEN))
        assertFalse(route.holds(10_123)); assertTrue(route.state().isEmpty())
    }
}
