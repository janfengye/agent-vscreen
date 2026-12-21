package com.kilon.agentvscreen.ui

import android.os.Build
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Desired window-protection mode for the single fullscreen host ([FullscreenActivity]).
 *
 * Separating [CAPTURE_NEUTRAL] from [REVIEW_SECURE] resolves MagicOS 11 / SDK 37 compositor suppression where any
 * visible FLAG_SECURE window on display 0 causes independent virtual-display ImageReaders to receive all-zero frames:
 * - [LIVE_OPEN]: ordinary live preview / takeover / "move there first" navigation (S=0, H=0).
 * - [CAPTURE_NEUTRAL]: opaque neutral dark veil (zero sensitive pixels) with S=0, H=0 so live capture & multi-step
 *   query execution receive real frames.
 * - [REVIEW_SECURE]: frozen snapshot, extracted values and Send/Run/Share consent controls under S=1, H=1 and
 *   obscured-touch filtering.
 */
internal enum class ProtectionDemand {
    LIVE_OPEN,
    CAPTURE_NEUTRAL,
    REVIEW_SECURE,
}

/** Concrete committed phase of [WindowProtectionMachine]. */
internal enum class ProtectionPhase {
    UNPROTECTED,
    HIDING_FOR_CAPTURE,
    NEUTRAL_CAPTURE,
    SECURING_FOR_REVIEW,
    PROTECTED_REVIEW,
    ;

    val showSensitiveContent: Boolean get() = this == PROTECTED_REVIEW
    val showLivePreview: Boolean get() = this == UNPROTECTED
    val captureReady: Boolean get() = this == NEUTRAL_CAPTURE
    val guardObscuredTouches: Boolean get() = this == PROTECTED_REVIEW
}

/**
 * Pure, cancellation-safe state machine coordinating transitions between protected presentation and neutral capture.
 *
 * Guarantees two security invariants across every transition (including arbitrary coroutine cancellation):
 * 1. Sensitive content is NEVER shown until FLAG_SECURE has been applied AND committed across [COMMIT_FRAMES] frames.
 * 2. FLAG_SECURE is NEVER cleared over a previously rendered sensitive front buffer: [HIDING_FOR_CAPTURE] replaces the
 *    front buffer with an opaque neutral backdrop for [COMMIT_FRAMES] frames before clearing FLAG_SECURE, and then
 *    waits [COMMIT_FRAMES] frames for SurfaceFlinger to commit S=0 before releasing [NEUTRAL_CAPTURE].
 */
internal class WindowProtectionMachine {
    var phase: ProtectionPhase = ProtectionPhase.UNPROTECTED
        private set
    private var flagsApplied: Boolean = false
    private var needsFrontBufferScrub: Boolean = false
    private var secureCommitPending: Boolean = false
    private var clearCommitPending: Boolean = false

    suspend fun transitionTo(
        demand: ProtectionDemand,
        setPhase: (ProtectionPhase) -> Unit,
        applyWindowFlags: (secure: Boolean) -> Unit,
        awaitCommitFrames: suspend (Int) -> Unit,
    ) {
        fun emit(next: ProtectionPhase) {
            phase = next
            setPhase(next)
        }

        when (demand) {
            ProtectionDemand.REVIEW_SECURE -> {
                if (phase == ProtectionPhase.PROTECTED_REVIEW && flagsApplied && !secureCommitPending) return
                emit(ProtectionPhase.SECURING_FOR_REVIEW)
                if (!flagsApplied) {
                    applyWindowFlags(true)
                    flagsApplied = true
                    clearCommitPending = false
                    secureCommitPending = true
                }
                if (secureCommitPending) {
                    awaitCommitFrames(COMMIT_FRAMES)
                    secureCommitPending = false
                }
                needsFrontBufferScrub = true
                emit(ProtectionPhase.PROTECTED_REVIEW)
            }

            ProtectionDemand.CAPTURE_NEUTRAL -> {
                if (phase == ProtectionPhase.NEUTRAL_CAPTURE && !flagsApplied && !clearCommitPending) return
                if (flagsApplied) {
                    if (needsFrontBufferScrub) {
                        emit(ProtectionPhase.HIDING_FOR_CAPTURE)
                        awaitCommitFrames(COMMIT_FRAMES)
                        needsFrontBufferScrub = false
                    }
                    applyWindowFlags(false)
                    flagsApplied = false
                    secureCommitPending = false
                    clearCommitPending = true
                }
                if (clearCommitPending) {
                    emit(ProtectionPhase.HIDING_FOR_CAPTURE)
                    awaitCommitFrames(COMMIT_FRAMES)
                    clearCommitPending = false
                }
                emit(ProtectionPhase.NEUTRAL_CAPTURE)
            }

            ProtectionDemand.LIVE_OPEN -> {
                if (phase == ProtectionPhase.UNPROTECTED && !flagsApplied && !clearCommitPending) return
                if (flagsApplied) {
                    if (needsFrontBufferScrub) {
                        emit(ProtectionPhase.HIDING_FOR_CAPTURE)
                        awaitCommitFrames(COMMIT_FRAMES)
                        needsFrontBufferScrub = false
                    }
                    applyWindowFlags(false)
                    flagsApplied = false
                    secureCommitPending = false
                    clearCommitPending = true
                }
                if (clearCommitPending) {
                    emit(ProtectionPhase.HIDING_FOR_CAPTURE)
                    awaitCommitFrames(COMMIT_FRAMES)
                    clearCommitPending = false
                }
                emit(ProtectionPhase.UNPROTECTED)
            }
        }
    }

    fun resetCleared() {
        phase = ProtectionPhase.UNPROTECTED
        flagsApplied = false
        needsFrontBufferScrub = false
        secureCommitPending = false
        clearCommitPending = false
    }

    companion object {
        const val COMMIT_FRAMES = 2
    }
}

/**
 * Pre-Compose obscured-touch guard covering both [MotionEvent.FLAG_WINDOW_IS_OBSCURED] and
 * [MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED]. Any contamination mid-gesture cancels the active gesture and
 * rejects remaining events until a fresh clean ACTION_DOWN arrives.
 */
internal class ObscuredTouchGuard {
    enum class Decision { ALLOW, REJECT, CANCEL_AND_REJECT }

    private var activeGesture = false
    private var poisoned = false

    fun reset() {
        activeGesture = false
        poisoned = false
    }

    fun evaluate(actionMasked: Int, obscured: Boolean): Decision {
        if (actionMasked == MotionEvent.ACTION_DOWN) {
            poisoned = obscured
            activeGesture = !obscured
            return if (obscured) Decision.REJECT else Decision.ALLOW
        }
        if (poisoned) {
            if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                poisoned = false
            }
            return Decision.REJECT
        }
        if (obscured) {
            val wasActive = activeGesture
            activeGesture = false
            poisoned = actionMasked != MotionEvent.ACTION_UP && actionMasked != MotionEvent.ACTION_CANCEL
            return if (wasActive) Decision.CANCEL_AND_REJECT else Decision.REJECT
        }
        if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
            activeGesture = false
        }
        return Decision.ALLOW
    }

    companion object {
        fun isObscured(ev: MotionEvent): Boolean =
            (ev.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)) != 0
    }
}

internal class WindowProtectionHandle(
    initialPhase: ProtectionPhase = ProtectionPhase.UNPROTECTED,
) {
    var phase by mutableStateOf(initialPhase)
        internal set
    private val _neutralCaptureReady = MutableStateFlow(initialPhase.captureReady)
    val neutralCaptureReady: StateFlow<Boolean> = _neutralCaptureReady.asStateFlow()

    internal fun update(next: ProtectionPhase) {
        phase = next
        _neutralCaptureReady.value = next.captureReady
    }
}

@Composable
internal fun rememberWindowProtection(
    window: Window,
    demand: ProtectionDemand,
    onPhaseChanged: (ProtectionPhase) -> Unit = {},
): WindowProtectionHandle {
    val handle = remember(window) { WindowProtectionHandle() }
    val machine = remember(window) { WindowProtectionMachine() }
    val beforeFilter = remember(window) { window.decorView.filterTouchesWhenObscured }

    fun applyFlags(secure: Boolean) {
        val hide = secure && Build.VERSION.SDK_INT >= 31
        if (secure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(false)
        }
        window.decorView.filterTouchesWhenObscured = if (secure) true else beforeFilter
        window.decorView.requestLayout()
        window.decorView.invalidate()
        Surface.reportProtection(secure = secure, hideOverlays = hide)
    }

    DisposableEffect(window) {
        onDispose {
            val keepWindowSecure = machine.phase == ProtectionPhase.PROTECTED_REVIEW ||
                machine.phase == ProtectionPhase.SECURING_FOR_REVIEW ||
                machine.phase == ProtectionPhase.HIDING_FOR_CAPTURE
            machine.resetCleared()
            if (!keepWindowSecure) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(false)
            }
            window.decorView.filterTouchesWhenObscured = beforeFilter
            Surface.reportProtection(secure = false, hideOverlays = false)
            handle.update(ProtectionPhase.UNPROTECTED)
            onPhaseChanged(ProtectionPhase.UNPROTECTED)
        }
    }

    LaunchedEffect(window, demand) {
        machine.transitionTo(
            demand = demand,
            setPhase = { next ->
                handle.update(next)
                onPhaseChanged(next)
            },
            applyWindowFlags = ::applyFlags,
            awaitCommitFrames = { count ->
                repeat(count) { withFrameNanos { } }
            },
        )
    }

    return handle
}
