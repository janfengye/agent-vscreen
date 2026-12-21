package com.kilon.agentvscreen.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureThrottleTest {
    @Test fun pollingDoesNotSkipTheFullSizeFrameBudget() {
        val c = CaptureThrottle()
        assertEquals(0L, c.delayMs(0, 120))
        c.onConvert(0)
        assertEquals(104L, c.delayMs(16, 120))
        assertEquals(20L, c.delayMs(100, 120))
        assertEquals(0L, c.delayMs(120, 120))
    }

    @Test fun explicitRefreshBypassesTheLimitOnceAndCoalesces() {
        val c = CaptureThrottle()
        c.onConvert(100)
        assertFalse(c.isUrgent())
        c.request()
        c.request()
        assertTrue(c.isUrgent())
        assertEquals(0L, c.delayMs(110, 120))
        c.onConvert(110)
        assertFalse(c.isUrgent())
        assertEquals(119L, c.delayMs(111, 120))
        assertEquals(0L, c.delayMs(230, 120))
    }

    @Test fun anExplicitFastCaptureStillUsesItsRequestedInterval() {
        val c = CaptureThrottle()
        c.onConvert(100)
        assertEquals(17L, c.delayMs(116, 33))
        assertEquals(0L, c.delayMs(133, 33))
    }

    @Test fun idleScreenConvertsAboutOnceASecond() {
        val idle = VScreenDisplay.IDLE_FRAME_INTERVAL_MS
        assertEquals(idle, VScreenDisplay.frameIntervalFor(nowMs = 10_000, boostUntilMs = 0, minIntervalMs = 120, live = false))
        // A caller that set a slower rate keeps it.
        assertEquals(2_000L, VScreenDisplay.frameIntervalFor(nowMs = 10_000, boostUntilMs = 0, minIntervalMs = 2_000, live = false))
    }

    @Test fun liveWorkKeepsTheFullRateAndBoostWins() {
        assertEquals(120L, VScreenDisplay.frameIntervalFor(nowMs = 10_000, boostUntilMs = 0, minIntervalMs = 120, live = true))
        assertEquals(33L, VScreenDisplay.frameIntervalFor(nowMs = 10_000, boostUntilMs = 10_001, minIntervalMs = 120, live = false))
        assertEquals(33L, VScreenDisplay.frameIntervalFor(nowMs = 10_000, boostUntilMs = 10_001, minIntervalMs = 120, live = true))
        assertEquals(VScreenDisplay.IDLE_FRAME_INTERVAL_MS, VScreenDisplay.frameIntervalFor(nowMs = 10_001, boostUntilMs = 10_001, minIntervalMs = 120, live = false))
    }

    @Test fun aFrameHeldBackSinceBeforeARequestDoesNotAnswerIt() {
        // 2.0.4-beta7: between commands a frame can be held back for up to a second. Delivering it for a request made
        // after it arrived must not use the request up: the frame the action causes next is still taken at once.
        val c = CaptureThrottle()
        c.onConvert(0)
        c.request(500)
        c.onConvert(now = 505, capturedAt = 400)
        assertTrue(c.isUrgent())
        assertEquals(0L, c.delayMs(510, VScreenDisplay.IDLE_FRAME_INTERVAL_MS))
        c.onConvert(now = 520, capturedAt = 520)
        assertFalse(c.isUrgent())
        assertEquals(VScreenDisplay.IDLE_FRAME_INTERVAL_MS - 10L, c.delayMs(530, VScreenDisplay.IDLE_FRAME_INTERVAL_MS))
    }

    @Test fun theNewestRequestDecidesWhichFrameAnswersIt() {
        val c = CaptureThrottle()
        c.request(100)
        c.request(300)
        // A request that reaches the pump late does not move the bar back.
        c.request(200)
        c.onConvert(now = 310, capturedAt = 250)
        assertTrue(c.isUrgent())
        c.onConvert(now = 320, capturedAt = 300)
        assertFalse(c.isUrgent())
    }

    @Test fun anIdleRateStillTakesAnUrgentFrameAtOnce() {
        val c = CaptureThrottle()
        c.onConvert(0)
        val idle = VScreenDisplay.frameIntervalFor(nowMs = 200, boostUntilMs = 0, minIntervalMs = 120, live = false)
        assertTrue(c.delayMs(200, idle) > 0)
        c.request()
        assertEquals(0L, c.delayMs(200, idle))
    }

    @Test fun rawPlaneProbeDistinguishesOpaqueWhiteFromTransparentBlackAndRealContent() {
        // 1) Pure transparent black (0x00,0x00,0x00,0x00) — draws white on white canvas, must report alpha=0..0.
        val zero = java.nio.ByteBuffer.allocate(8 * 8 * 4)
        val sZero = VScreenDisplay.sampleRawPlane(zero, 8, 8, 8 * 4, 4)!!
        assertEquals("rgba(00,00,00,00)", sZero.centerHex)
        assertEquals(0, sZero.minAlpha)
        assertEquals(0, sZero.maxAlpha)
        assertTrue(sZero.uniform)

        // 2) Opaque white (0xFF,0xFF,0xFF,0xFF) — alpha=255..255, lum=255..255.
        val white = java.nio.ByteBuffer.allocate(8 * 8 * 4).apply {
            repeat(8 * 8 * 4) { put(0xFF.toByte()) }
            rewind()
        }
        val sWhite = VScreenDisplay.sampleRawPlane(white, 8, 8, 8 * 4, 4)!!
        assertEquals("rgba(FF,FF,FF,FF)", sWhite.centerHex)
        assertEquals(255, sWhite.minAlpha)
        assertEquals(255, sWhite.maxLum)
        assertTrue(sWhite.uniform)

        // 3) RGBX-like real content with alpha=0x00 (e.g. API 37 RGBX_8888): luminance varies, alpha is 0.
        val rgbx = java.nio.ByteBuffer.allocate(8 * 8 * 4)
        for (y in 0 until 8) for (x in 0 until 8) {
            val v = if (x < 4) 20 else 220
            rgbx.put(v.toByte()); rgbx.put(v.toByte()); rgbx.put(v.toByte()); rgbx.put(0.toByte())
        }
        rgbx.rewind()
        val sRgbx = VScreenDisplay.sampleRawPlane(rgbx, 8, 8, 8 * 4, 4)!!
        assertEquals(0, sRgbx.minAlpha)
        assertEquals(0, sRgbx.maxAlpha)
        assertFalse(sRgbx.uniform)
        assertEquals(20, sRgbx.minLum)
        assertEquals(220, sRgbx.maxLum)
        // Must not mutate buffer position.
        assertEquals(0, rgbx.position())

        assertTrue(VScreenDisplay.shouldForceOpaque(android.graphics.PixelFormat.RGBX_8888, -1))
        assertFalse(VScreenDisplay.shouldForceOpaque(android.graphics.PixelFormat.RGBA_8888, -1))
    }

    @Test fun allZeroRgbaCheckIgnoresRowPaddingAndNeverFlagsOpaqueBlackOrSingleNonZeroPixel() {
        val w = 16
        val h = 16
        val stride = 20 * 4 // 4 padding pixels per row

        // 1) All active pixels 0x00000000, non-zero row-stride padding -> true.
        val zeroWithPad = java.nio.ByteBuffer.allocate(h * stride)
        for (y in 0 until h) {
            for (x in w until 20) {
                val off = y * stride + x * 4
                zeroWithPad.put(off, 0xFF.toByte())
                zeroWithPad.put(off + 3, 0xFF.toByte())
            }
        }
        assertTrue(VScreenDisplay.isAllZeroRgba(zeroWithPad, w, h, stride, 4))
        assertEquals(0, zeroWithPad.position())

        // 2) Solid opaque black (0, 0, 0, 255) -> false (must never reject genuine black screens).
        val opaqueBlack = java.nio.ByteBuffer.allocate(h * stride)
        for (y in 0 until h) for (x in 0 until w) {
            opaqueBlack.put(y * stride + x * 4 + 3, 0xFF.toByte())
        }
        assertFalse(VScreenDisplay.isAllZeroRgba(opaqueBlack, w, h, stride, 4))

        // 3) Single non-zero active pixel strictly off the 5x5 probe grid -> false.
        val onePixel = java.nio.ByteBuffer.allocate(h * stride)
        onePixel.put(5 * stride + 6 * 4 + 1, 1.toByte())
        assertFalse(VScreenDisplay.isAllZeroRgba(onePixel, w, h, stride, 4))
    }
}
