package com.ocam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToneCurveTest {

    @Test
    fun `the phone's own curve is no curve`() {
        assertNull(ToneCurve.points(ToneProfile.STANDARD, 64))
    }

    @Test
    fun `both curves run from black to white and never fall`() {
        for (profile in listOf(ToneProfile.WIDE, ToneProfile.LOG)) {
            val curve = ToneCurve.points(profile, 64)!!
            assertEquals(128, curve.size)
            assertEquals(0f, curve[0], 0f)
            assertEquals(0f, curve[1], 1e-6f)
            assertEquals(1f, curve[126], 0f)
            assertEquals(1f, curve[127], 1e-4f)
            for (i in 1 until 64) {
                assertTrue("$profile in at $i", curve[i * 2] > curve[i * 2 - 2])
                assertTrue("$profile out at $i", curve[i * 2 + 1] >= curve[i * 2 - 1])
            }
        }
    }

    @Test
    fun `a camera with few points gets few, and one with many gets no more than are useful`() {
        assertEquals(20, ToneCurve.points(ToneProfile.LOG, 10)!!.size)
        assertEquals(128, ToneCurve.points(ToneProfile.LOG, 1024)!!.size)
    }

    @Test
    fun `log comes back to the light it was made from`() {
        for (linear in listOf(0.0, 0.001, 0.09, 0.5, 1.0)) {
            assertEquals(linear, ToneCurve.logDecode(ToneCurve.logEncode(linear)), 1e-9)
        }
    }

    @Test
    fun `middle grey, exposed a stop under, sits four tenths up in log`() {
        assertEquals(0.41, ToneCurve.logEncode(0.09), 0.01)
    }

    @Test
    fun `wide shows the lower half as the ordinary picture does`() {
        // Scene grey of 0.18 arrives as 0.09 on the sensor; sRGB puts 0.18 at 0.461.
        assertEquals(0.461, ToneCurve.wideEncode(0.09), 0.002)
        // White paper is no longer the top: there is a stop above it still to show.
        assertTrue(ToneCurve.wideEncode(0.5) < 0.97)
        assertEquals(1.0, ToneCurve.wideEncode(1.0), 1e-9)
    }

    @Test
    fun `the meter is moved a stop in the camera's own steps`() {
        assertEquals(-3, ToneCurve.compensationSteps(1f / 3f, -12, 12))
        assertEquals(-6, ToneCurve.compensationSteps(1f / 6f, -24, 24))
        assertEquals(-2, ToneCurve.compensationSteps(1f / 3f, -2, 2))
        assertEquals(0, ToneCurve.compensationSteps(0f, -12, 12))
    }
}
