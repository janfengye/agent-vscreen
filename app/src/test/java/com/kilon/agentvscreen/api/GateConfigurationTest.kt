package com.kilon.agentvscreen.api

import android.os.Binder
import android.os.DeadObjectException
import android.os.Parcel
import com.kilon.agentvscreen.core.VScreenDisplayService
import com.kilon.agentvscreen.host.Privileged
import com.kilon.agentvscreen.host.RootBackend
import com.kilon.agentvscreen.core.VScreenRemoteDisplay
import com.kilon.agentvscreen.core.VScreenRemoteDisplay.UnknownGateOp
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GateConfigurationTest {
    private val service = Binder()
    private val calls = mutableListOf<Int>()
    private fun configure(error: Throwable, tailError: Throwable? = null): ApiServer.GateConfigResult? {
        calls.clear()
        return ApiServer.configureGate(true,
            atomic = { calls += 7; Result.failure(error) },
            tail = { calls += 6; assertSame(service, it); if (tailError != null) Result.failure(tailError) else Result.success("100.64.0.1") },
            start = { calls += 0; assertSame(service, it); Result.success(18785) },
        )
    }

    @Test fun transportAndPermissionFailuresNeverSelectLegacyOperations() {
        for (failure in listOf(TimeoutException(), DeadObjectException(), SecurityException(),
                VScreenRemoteDisplay.notResponding(10), IllegalStateException("unknown gate op 7"))) {
            assertNull(configure(failure))
            assertEquals(listOf(7), calls)
            assertNull(configure(UnknownGateOp(7, service), failure))
            assertEquals(listOf(7, 6), calls)
        }
    }

    @Test fun legacyReplyFallsBackOnTheSameBinderWithoutAnotherBind() {
        val via = Privileged.via
        val old = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(VScreenDisplayService.DESCRIPTOR)
                val op = data.readInt()
                calls += op
                when (op) {
                    7 -> { reply!!.writeInt(1); reply.writeString("IllegalArgumentException: unknown gate op 7") }
                    6 -> { reply!!.writeInt(0); reply.writeString("100.64.0.1") }
                    0 -> { reply!!.writeInt(0); reply.writeInt(18785) }
                }
                return true
            }
        }
        try {
            RootBackend.onBinder(old, 2000, VScreenDisplayService.PROTOCOL)
            Privileged.setViaForTest(Privileged.Via.ROOT)
            val result = ApiServer.configureGate(true,
                { VScreenRemoteDisplay.gateConfigure(18785, 18786, "pkg", "pkg", 34, true, "secret") },
                { VScreenRemoteDisplay.gateSetTailnet(it, true, "secret") },
                { VScreenRemoteDisplay.gateStart(it, 18785, 18786, "pkg", "pkg", 34) })
            assertEquals("100.64.0.1", result?.gateTailAddress)
            assertEquals(listOf(7, 6, 0), calls)
        } finally {
            RootBackend.resetForTest()
            Privileged.setViaForTest(via)
        }
    }

    @Test fun onlyAnExplicitUnknownOperationAllowsTheNextLegacyStep() {
        assertTrue(configure(UnknownGateOp(7, service))!!.gateOwnsTail)
        assertEquals(listOf(7, 6, 0), calls)
        assertFalse(configure(UnknownGateOp(7, service), UnknownGateOp(6, service))!!.gateOwnsTail)
        assertEquals(listOf(7, 6, 0), calls)
    }
}
