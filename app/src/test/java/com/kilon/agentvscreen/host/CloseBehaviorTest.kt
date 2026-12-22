package com.kilon.agentvscreen.host

import android.content.Intent
import com.kilon.agentvscreen.host.CloseBehavior.EffectiveAction
import com.kilon.agentvscreen.host.CloseBehavior.NotificationClose
import com.kilon.agentvscreen.host.CloseBehavior.RecentsClose
import com.kilon.agentvscreen.host.CloseBehavior.WindowClose
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CloseBehaviorTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        AppLogger.init(app)
        com.kilon.agentvscreen.api.ApiConfig.init(app)
        com.kilon.agentvscreen.core.BackgroundOperation.init(app)
        CloseBehavior.clearInternalTaskRemovalForTest()
        Prefs.setBlocked(app, false)
        Prefs.setServiceOn(app, true)
        CloseBehavior.setExcludeFromRecents(app, false)
        CloseBehavior.setRecentsClose(app, RecentsClose.AUTO)
        CloseBehavior.setNotificationClose(app, NotificationClose.AUTO)
        CloseBehavior.setWindowClose(app, WindowClose.END_RUN)
    }

    @Test fun issue145ExcludeFromRecentsPersistsCleanly() {
        assertFalse(CloseBehavior.excludeFromRecents(app))
        CloseBehavior.setExcludeFromRecents(app, true)
        assertTrue(CloseBehavior.excludeFromRecents(app))
        assertTrue(CloseBehavior.snapshot.value.excludeFromRecents)
        CloseBehavior.setExcludeFromRecents(app, false)
        assertFalse(CloseBehavior.excludeFromRecents(app))
    }

    @Test fun modeAwareDefaultsMatchUserExpectationsAcrossAllThreeEntryPoints() {
        assertEquals(EffectiveAction.END_RUN, CloseBehavior.resolveRecents(ServiceControl.State.HIDDEN, RecentsClose.AUTO))
        assertEquals(EffectiveAction.END_RUN, CloseBehavior.resolveNotification(ServiceControl.State.HIDDEN, NotificationClose.AUTO))
        assertEquals(EffectiveAction.END_RUN, CloseBehavior.resolveWindow(WindowClose.END_RUN))

        assertEquals(EffectiveAction.KEEP_RUNNING, CloseBehavior.resolveRecents(ServiceControl.State.ON, RecentsClose.AUTO))
        assertEquals(EffectiveAction.SLEEP_ON_DEMAND, CloseBehavior.resolveNotification(ServiceControl.State.ON, NotificationClose.AUTO))
    }

    @Test fun onDemandCloseActionsPreserveWakeAndNeverBrickIntoBlocked() {
        Prefs.setServiceOn(app, false)
        Prefs.setBlocked(app, false)
        assertEquals(ServiceControl.State.HIDDEN, ServiceControl.now(app))

        CloseBehavior.onRecentsSwiped(app)
        assertEquals(ServiceControl.State.HIDDEN, ServiceControl.now(app))
        assertFalse(Prefs.blocked(app))
        assertTrue(ServiceControl.wake(app, "after recents swipe"))

        NoteActions().onReceive(app, Intent(app, NoteActions::class.java).setAction(HostService.ACTION_STOP))
        assertEquals(ServiceControl.State.HIDDEN, ServiceControl.now(app))
        assertFalse(Prefs.blocked(app))
        assertTrue(ServiceControl.wake(app, "after notification close"))

        val msg = CloseBehavior.onWindowClose(app)
        assertTrue(msg.isNotBlank())
        assertEquals(ServiceControl.State.HIDDEN, ServiceControl.now(app))
        assertFalse(Prefs.blocked(app))
        assertTrue(ServiceControl.wake(app, "after window close"))
    }

    @Test fun alwaysOnNotificationDefaultSleepsToOnDemandAndExplicitShutdownBlocks() {
        Prefs.setServiceOn(app, true)
        Prefs.setBlocked(app, false)
        assertEquals(ServiceControl.State.ON, ServiceControl.now(app))

        CloseBehavior.onNotificationClose(app)
        assertEquals(ServiceControl.State.HIDDEN, ServiceControl.now(app))
        assertFalse(Prefs.blocked(app))
        assertTrue(ServiceControl.wake(app, "after sleep on demand"))

        CloseBehavior.setNotificationClose(app, NotificationClose.SHUTDOWN)
        CloseBehavior.onNotificationClose(app)
        assertEquals(ServiceControl.State.BLOCKED, ServiceControl.now(app))
        assertTrue(Prefs.blocked(app))
        assertFalse(ServiceControl.wake(app, "blocked"))
    }

    @Test fun excludeFromRecentsIgnoresOsTaskRemovedAndNeverKillsActiveRun() {
        assertTrue(CloseBehavior.shouldHandleTaskRemoved(excludeFromRecents = false, internalRemoval = false))
        assertFalse(CloseBehavior.shouldHandleTaskRemoved(excludeFromRecents = true, internalRemoval = false))
        assertFalse(CloseBehavior.shouldHandleTaskRemoved(excludeFromRecents = false, internalRemoval = true))

        // Even with SHUTDOWN configured for Recents swipe, enabling excludeFromRecents means there is no Recents
        // card for the user to swipe; OS pruning of the excluded task on Recents entry must be ignored.
        Prefs.setServiceOn(app, true)
        Prefs.setBlocked(app, false)
        CloseBehavior.setRecentsClose(app, RecentsClose.SHUTDOWN)
        CloseBehavior.setExcludeFromRecents(app, true)

        CloseBehavior.onRecentsSwiped(app)
        assertEquals(ServiceControl.State.ON, ServiceControl.now(app))
        assertFalse(Prefs.blocked(app))

        // Once excludeFromRecents is turned off, actual Recents swipe applies the configured policy again.
        CloseBehavior.setExcludeFromRecents(app, false)
        CloseBehavior.onRecentsSwiped(app)
        assertEquals(ServiceControl.State.BLOCKED, ServiceControl.now(app))
    }

    @Test fun onDemandWakePreferencesPersistAndFollowFunnelDependency() {
        app.getSharedPreferences("agent_vscreen", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val initial = CloseBehavior.load(app)
        assertFalse(initial.onDemandKeepTailnet)
        assertFalse(initial.onDemandKeepPublicMcp)
        // System Tailscale keeps PR #144 default-ON until explicitly disabled.
        assertTrue(CloseBehavior.onDemandSystemTailnetAllowed(app))

        CloseBehavior.setOnDemandKeepTailnet(app, false)
        assertFalse(CloseBehavior.onDemandSystemTailnetAllowed(app))

        CloseBehavior.setOnDemandKeepTailnet(app, true)
        assertTrue(CloseBehavior.onDemandKeepTailnet(app))
        assertTrue(CloseBehavior.onDemandSystemTailnetAllowed(app))

        CloseBehavior.setOnDemandKeepPublicMcp(app, true)
        assertTrue(CloseBehavior.onDemandKeepPublicMcp(app))
    }
}
