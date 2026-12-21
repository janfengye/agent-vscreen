package com.kilon.agentvscreen.ui

import android.view.MotionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowProtectionTest {
    @Test fun protectedReviewCommitsSecureFlagBeforeRevealingSensitiveContent() = runBlocking {
        val m = WindowProtectionMachine()
        val log = mutableListOf<String>()

        m.transitionTo(
            demand = ProtectionDemand.REVIEW_SECURE,
            setPhase = {
                log += "phase:$it(show=${it.showSensitiveContent})"
            },
            applyWindowFlags = { secure ->
                log += "flag:secure=$secure"
            },
            awaitCommitFrames = { count ->
                log += "await:$count"
            },
        )

        assertEquals(
            listOf(
                "phase:SECURING_FOR_REVIEW(show=false)",
                "flag:secure=true",
                "await:2",
                "phase:PROTECTED_REVIEW(show=true)",
            ),
            log,
        )
        assertEquals(ProtectionPhase.PROTECTED_REVIEW, m.phase)
    }

    @Test fun clearingToCaptureScrubsFrontBufferUnderSecureBeforeClearingFlagsAndAwaitsCommit() = runBlocking {
        val m = WindowProtectionMachine()
        m.transitionTo(ProtectionDemand.REVIEW_SECURE, {}, {}, {})

        val log = mutableListOf<String>()
        var secureNow = true
        m.transitionTo(
            demand = ProtectionDemand.CAPTURE_NEUTRAL,
            setPhase = {
                assertFalse("sensitive content must be hidden during transition", it.showSensitiveContent)
                log += "phase:$it(secure=$secureNow,capture=${it.captureReady})"
            },
            applyWindowFlags = { secure ->
                secureNow = secure
                log += "flag:secure=$secure"
            },
            awaitCommitFrames = { count ->
                log += "await:$count(secure=$secureNow)"
            },
        )

        assertEquals(
            listOf(
                "phase:HIDING_FOR_CAPTURE(secure=true,capture=false)",
                "await:2(secure=true)",
                "flag:secure=false",
                "phase:HIDING_FOR_CAPTURE(secure=false,capture=false)",
                "await:2(secure=false)",
                "phase:NEUTRAL_CAPTURE(secure=false,capture=true)",
            ),
            log,
        )
        assertTrue(m.phase.captureReady)
    }

    @Test fun cancellationMidScrubNeverSkipsFrontBufferScrubBeforeClearingSecure() = runBlocking {
        val m = WindowProtectionMachine()
        m.transitionTo(ProtectionDemand.REVIEW_SECURE, {}, {}, {})

        val log = mutableListOf<String>()
        var secureNow = true
        try {
            m.transitionTo(
                demand = ProtectionDemand.CAPTURE_NEUTRAL,
                setPhase = { log += "phase:$it" },
                applyWindowFlags = { secure -> secureNow = secure; log += "flag:secure=$secure" },
                awaitCommitFrames = { throw CancellationException("cancelled mid-scrub") },
            )
        } catch (_: CancellationException) {
        }
        assertTrue("FLAG_SECURE must remain ON when scrub was cancelled", secureNow)

        m.transitionTo(
            demand = ProtectionDemand.LIVE_OPEN,
            setPhase = { log += "phase:$it" },
            applyWindowFlags = { secure -> secureNow = secure; log += "flag:secure=$secure" },
            awaitCommitFrames = { count -> log += "await:$count(secure=$secureNow)" },
        )

        assertEquals(
            listOf(
                "phase:HIDING_FOR_CAPTURE",
                "phase:HIDING_FOR_CAPTURE",
                "await:2(secure=true)",
                "flag:secure=false",
                "phase:HIDING_FOR_CAPTURE",
                "await:2(secure=false)",
                "phase:UNPROTECTED",
            ),
            log,
        )
        assertFalse(secureNow)
    }

    @Test fun cancellationMidSecureCommitNeverRevealsSensitiveContentBeforeCommitCompletes() = runBlocking {
        val m = WindowProtectionMachine()
        val log = mutableListOf<String>()
        try {
            m.transitionTo(
                demand = ProtectionDemand.REVIEW_SECURE,
                setPhase = { log += "phase:$it" },
                applyWindowFlags = { log += "flag:secure=$it" },
                awaitCommitFrames = { throw CancellationException("cancelled mid-secure") },
            )
        } catch (_: CancellationException) {
        }
        assertFalse(m.phase.showSensitiveContent)

        m.transitionTo(
            demand = ProtectionDemand.REVIEW_SECURE,
            setPhase = { log += "phase:$it" },
            applyWindowFlags = { log += "flag:secure=$it" },
            awaitCommitFrames = { count -> log += "await:$count" },
        )

        assertEquals(
            listOf(
                "phase:SECURING_FOR_REVIEW",
                "flag:secure=true",
                "phase:SECURING_FOR_REVIEW",
                "await:2",
                "phase:PROTECTED_REVIEW",
            ),
            log,
        )
    }

    @Test fun obscuredTouchGuardRejectsObscuredDownAndCancelsActiveGestureUntilCleanDown() {
        val g = ObscuredTouchGuard()

        // Obscured DOWN poisons the gesture until a fresh clean DOWN.
        assertEquals(ObscuredTouchGuard.Decision.REJECT, g.evaluate(MotionEvent.ACTION_DOWN, obscured = true))
        assertEquals(ObscuredTouchGuard.Decision.REJECT, g.evaluate(MotionEvent.ACTION_MOVE, obscured = false))
        assertEquals(ObscuredTouchGuard.Decision.REJECT, g.evaluate(MotionEvent.ACTION_UP, obscured = false))
        assertEquals(ObscuredTouchGuard.Decision.ALLOW, g.evaluate(MotionEvent.ACTION_DOWN, obscured = false))
        assertEquals(ObscuredTouchGuard.Decision.ALLOW, g.evaluate(MotionEvent.ACTION_MOVE, obscured = false))

        // Mid-gesture obscuration cancels the in-progress gesture and rejects remaining events until clean DOWN.
        assertEquals(ObscuredTouchGuard.Decision.CANCEL_AND_REJECT, g.evaluate(MotionEvent.ACTION_MOVE, obscured = true))
        assertEquals(ObscuredTouchGuard.Decision.REJECT, g.evaluate(MotionEvent.ACTION_MOVE, obscured = false))
        assertEquals(ObscuredTouchGuard.Decision.REJECT, g.evaluate(MotionEvent.ACTION_UP, obscured = false))
        assertEquals(ObscuredTouchGuard.Decision.ALLOW, g.evaluate(MotionEvent.ACTION_DOWN, obscured = false))
        assertEquals(ObscuredTouchGuard.Decision.ALLOW, g.evaluate(MotionEvent.ACTION_UP, obscured = false))
    }
}
