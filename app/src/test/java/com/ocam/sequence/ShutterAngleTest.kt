package com.ocam.sequence

import org.junit.Assert.assertEquals
import org.junit.Test

class ShutterAngleTest {

    @Test
    fun halfATurnIsHalfTheFrame() {
        // The rule every film camera is set by: 24 frames a second at 180° is 1/48 s.
        assertEquals(1e9 / 48, angleExposureNs(180f, framePeriodNs(24)).toDouble(), 2.0)
        assertEquals(1e9 / 50, angleExposureNs(172.8f, framePeriodNs(24)).toDouble(), 1_000.0)
        assertEquals(framePeriodNs(30), angleExposureNs(360f, framePeriodNs(30)))
    }

    @Test
    fun theGateIsNeverOpenLongerThanTheFrame() {
        assertEquals(framePeriodNs(60), angleExposureNs(720f, framePeriodNs(60)))
        assertEquals(1L, angleExposureNs(0f, framePeriodNs(60)))
    }

    @Test
    fun aTimeGoesBackToItsAngle() {
        for (fps in VIDEO_RATES) {
            for (angle in SHUTTER_ANGLES) {
                val period = framePeriodNs(fps)
                assertEquals(angle, exposureAngle(angleExposureNs(angle, period), period), 0.01f)
            }
        }
        assertEquals(0f, exposureAngle(1_000L, 0L), 0f)
    }

    @Test
    fun anAngleOfATimelapseIsPartOfItsInterval() {
        // Two seconds between pictures at 180° gathers light for one of them.
        assertEquals(1_000_000_000L, angleExposureNs(180f, 2_000_000_000L))
    }

    @Test
    fun anglesAreWrittenWithoutIdleDecimals() {
        assertEquals("180°", formatAngle(180f))
        assertEquals("172.8°", formatAngle(172.8f))
        assertEquals("11.25°", formatAngle(11.25f))
        assertEquals("97°", formatAngle(97.004f))
    }
}
