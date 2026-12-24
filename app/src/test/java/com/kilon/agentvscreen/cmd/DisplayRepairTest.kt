package com.kilon.agentvscreen.cmd

import android.os.Binder
import android.os.Parcel
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.VScreenDisplayService
import com.kilon.agentvscreen.core.VScreenRemoteDisplay
import com.kilon.agentvscreen.core.VScreenShell
import com.kilon.agentvscreen.host.Privileged
import com.kilon.agentvscreen.host.RootBackend
import com.kilon.agentvscreen.host.ShizukuManager.ProcessResult
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DisplayRepairTest {
    private val runner = VScreenShell.runner
    private val state = BackgroundOperation.state.value
    private val via = Privileged.via
    private val calls = mutableListOf<Int>()

    @After fun restore() {
        VScreenShell.runner = runner
        BackgroundOperation.updateStateForTest { state }
        RootBackend.resetForTest()
        Privileged.setViaForTest(via)
    }

    // Use the local backend to exercise the real Parcel and deadline path without a Shizuku installation.
    private fun install(uid: Int = 2000, protocol: Int = VScreenDisplayService.PROTOCOL, failure: String? = null) {
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(VScreenDisplayService.DESCRIPTOR)
                calls += code
                if (failure != null) { reply!!.writeInt(1); reply.writeString(failure) }
                else { reply!!.writeInt(0); reply.writeInt(uid); reply.writeInt(protocol) }
                return true
            }
        }
        RootBackend.onBinder(binder, 2000, VScreenDisplayService.PROTOCOL)
        Privileged.setViaForTest(Privileged.Via.ROOT)
        BackgroundOperation.updateStateForTest { it.copy(enabled = true, privilege = BackgroundOperation.Privilege.READY) }
        VScreenShell.runner = { _, _ -> ProcessResult(0, "uid=2000(shell)", "") }
    }

    @Test fun shellSuccessDoesNotRepairEitherProblemWhenPingFails() {
        install(failure = "PING refused")
        val handler = VScreenOffloadHandler(RuntimeEnvironment.getApplication())
        for (code in listOf("reconnect", "app_owned_display")) {
            val data = handler.fix("session", OffloadArgs(listOf(code))).data!!.getJSONObject("result")
            assertTrue(data.getBoolean("shell_exec_ready"))
            assertFalse(data.getBoolean("display_service_ready"))
            val result = data.getJSONArray("results").getJSONObject(0)
            assertFalse(result.getBoolean("fixed"))
            assertTrue(result.toString(), result.getString("message").contains("PING refused"))
            assertEquals(BackgroundOperation.Connection.ERROR, BackgroundOperation.state.value.connection)
        }
        assertEquals(listOf(VScreenDisplayService.PING, VScreenDisplayService.PING), calls)
    }

    @Test fun pingChecksUidAndProtocolAndFenceFailureIsNotWrappedAsSuccess() {
        install(uid = 12345)
        assertTrue(VScreenRemoteDisplay.verifyService().isFailure)
        install(protocol = -1)
        assertTrue(VScreenRemoteDisplay.verifyService().isFailure)
        install()
        assertTrue(VScreenRemoteDisplay.verifyService().isSuccess)
        install(failure = "fence refused")
        assertEquals("fence refused", BackgroundOperation.fenceNow(7).exceptionOrNull()?.message)
    }

    @Test fun userControlPreventsDestructiveRepair() {
        val handler = VScreenOffloadHandler(RuntimeEnvironment.getApplication())
        for (stopped in listOf(true, false)) {
            BackgroundOperation.updateStateForTest { it.copy(userStopped = stopped, takeoverSessionId = if (stopped) null else "session") }
            val result = handler.fixOne("session", "app_owned_display", OffloadArgs(emptyList())) { error("must not reconnect") }
            assertFalse(result.first)
        }
    }

    @Test fun onlyAnEmptyReadableTaskListMeansNoApp() {
        fun codes(count: Int?) = Notes().apply { addTaskNote(count) }.list.map { it.code }
        assertEquals(listOf("NOT_CONNECTED"), codes(null))
        assertEquals(listOf("NO_APP"), codes(0))
        assertTrue(codes(1).isEmpty())
    }
}
