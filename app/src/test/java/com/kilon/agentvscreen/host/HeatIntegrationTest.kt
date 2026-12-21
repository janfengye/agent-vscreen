package com.kilon.agentvscreen.host

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Looper
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.VScreenRules
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class HeatIntegrationTest {
    private fun battery(app: Application, tenths: Int) {
        app.sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_TEMPERATURE, tenths))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun existingLatchWhileStillHotBlocksServiceWakeAndDisplayAndWatchRestore() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("thermal_safety_v1", Context.MODE_PRIVATE)
        prefs.edit().clear().putBoolean("locked", true).putLong("last_hot_wall_ms", System.currentTimeMillis()).commit()
        battery(app, 560)
        ThermalGuard.init(app)
        assertTrue(ThermalGuard.locked); assertFalse(ThermalGuard.resumeFromPowerSheet())
        assertEquals(ServiceControl.State.BLOCKED, ServiceControl.now(app))
        assertFalse(ServiceControl.wake(app, "booked window"))
        HostService.start(app); assertNull(shadowOf(app).nextStartedService)
        try {
            BackgroundOperation.acquire("agent", true)
            fail("display created while hot")
        } catch (e: BackgroundOperation.ActionError) {
            assertEquals("THERMAL_STOP", e.code)
            val th = e.data?.optJSONObject("thermal")
            assertNotNull("THERMAL_STOP must carry structured thermal payload", th)
            assertTrue(th!!.getBoolean("hard_stop_enabled"))
            assertEquals("relaxed", th.getString("mode"))
        }
        assertEquals(0, VScreenRules.restore()); assertFalse(HostService.isAlive)

        // Turning protection off while locked unlocks immediately and clears the persisted lock.
        ThermalGuard.setMode(HeatPolicy.Mode.OFF)
        assertFalse(ThermalGuard.locked)
        assertFalse(prefs.getBoolean("locked", true))
        assertEquals("off", prefs.getString("heat_mode", null))
        ThermalGuard.setMode(HeatPolicy.DEFAULT_MODE)
        battery(app, 300)
    }

    @Test fun staleLatchFromAnEarlierRunClearsOnOpenWhenCool() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("thermal_safety_v1", Context.MODE_PRIVATE)
        prefs.edit().clear().putBoolean("locked", true)
            .putLong("last_hot_wall_ms", System.currentTimeMillis() - 30 * 60_000L).commit()
        battery(app, 360)
        ThermalGuard.init(app)
        assertFalse("a cool phone must not open as overheated", ThermalGuard.locked)
        assertFalse(prefs.getBoolean("locked", true))
    }

    @Test fun legacyAutoStopOffMigratesToOff() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("thermal_safety_v1", Context.MODE_PRIVATE).edit().clear()
            .putBoolean("heat_stop_enabled", false).commit()
        ThermalGuard.init(app)
        assertEquals(HeatPolicy.Mode.OFF, ThermalGuard.mode.value)
        ThermalGuard.setMode(HeatPolicy.DEFAULT_MODE)
        assertEquals(HeatPolicy.Mode.RELAXED, ThermalGuard.mode.value)
    }

    @Test fun oneHotBatteryBroadcastNoLongerTrips() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("thermal_safety_v1", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs.setServiceOn(app, true); battery(app, 300); ThermalGuard.init(app)
        // 47.1°C used to latch a hard stop at once; now a single warm reading does nothing.
        battery(app, 471)
        assertFalse(ThermalGuard.locked); assertFalse(ThermalGuard.limited)
        assertTrue(Prefs.serviceOn(app))
        // An extreme reading still stops at once, without touching the user's service preference.
        battery(app, 590)
        assertTrue(ThermalGuard.locked)
        assertTrue(app.getSharedPreferences("thermal_safety_v1", Context.MODE_PRIVATE).getBoolean("locked", false))
        assertTrue(Prefs.serviceOn(app)); assertEquals(ServiceControl.State.BLOCKED, ServiceControl.now(app))
        battery(app, 300)
    }

    @Test fun pauseForHeatPreservesSavedWatchUntilRestoreAndStopAllClearsIt() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("thermal_safety_v1", Context.MODE_PRIVATE).edit().clear().commit()
        battery(app, 300)
        ThermalGuard.init(app)
        VScreenRules.init(app)
        VScreenRules.resetForTest()
        val noop = object : VScreenRules.Host {
            override fun check(l: VScreenRules.Live, d: com.kilon.agentvscreen.core.VScreenDisplay): String? = null
        }
        VScreenRules.hostFactory = { noop }
        try {
            val spec = VScreenRules.Spec("heat-watch", "default", "text:ready", null, 1_000L, 600_000L, wake = false, notify = true)
            VScreenRules.start(spec, noop)
            assertEquals(1, VScreenRules.running().size)

            VScreenRules.pauseForHeat("hot")
            assertTrue(VScreenRules.running().isEmpty())
            assertTrue(VScreenRules.cards.value.single().stopped)

            assertEquals(1, VScreenRules.restore())
            assertEquals(1, VScreenRules.running().size)
            assertEquals(1, VScreenRules.cards.value.size)
            assertFalse(VScreenRules.cards.value.single().stopped)

            // Pause again, then stopAll() must clear the saved paused watch too.
            VScreenRules.pauseForHeat("hot")
            assertTrue(VScreenRules.running().isEmpty())
            VScreenRules.stopAll()
            assertEquals(0, VScreenRules.restore())
        } finally {
            VScreenRules.resetForTest()
        }
    }
}
