package com.ocam.sequence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class RadianceTest {

    private val width = 16
    private val height = 8

    /** What a camera makes of light: gathered for [exposure], cut off at white, and encoded. */
    private fun frame(exposure: Float, light: (Int) -> FloatArray): BracketFrame {
        val luma = ByteArray(width * height)
        val chroma = ByteArray(width * height / 2)
        val yuv = IntArray(3)
        for (block in 0 until width * height / 4) {
            val column = block % (width / 2) * 2
            val row = block / (width / 2) * 2
            val colour = light(block)
            val bytes = IntArray(3) { (linearToSrgb((colour[it] * exposure).coerceIn(0f, 1f)) * 255f).roundToInt() }
            rgbToYuv(bytes[0], bytes[1], bytes[2], yuv)
            for (down in 0..1) for (across in 0..1) luma[(row + down) * width + column + across] = yuv[0].toByte()
            chroma[row / 2 * width + column] = yuv[2].toByte()
            chroma[row / 2 * width + column + 1] = yuv[1].toByte()
        }
        return BracketFrame(luma, chroma, exposure)
    }

    @Test
    fun theCurveAndItsUndoingAgree() {
        for (step in 0..100) {
            val linear = step / 100f
            assertEquals(linear, srgbToLinear(linearToSrgb(linear)), 1e-4f)
        }
        assertEquals(0f, srgbToLinear(0f), 0f)
        assertEquals(1f, srgbToLinear(1f), 1e-6f)
        // Middle grey on a screen is far less than half the light.
        assertEquals(0.2140f, srgbToLinear(0.5f), 1e-3f)
        assertEquals(0.2140f, LINEAR_OF_BYTE[128], 3e-3f)
    }

    @Test
    fun aBracketGivesBackTheLightThatMadeIt() {
        // From deep shadow to sixteen times what the middle frame can hold, a stop and a half apart.
        val blocks = width * height / 4
        val scene = FloatArray(blocks) { 0.004f * Math.pow(1.3, it.toDouble()).toFloat() }
        val grey = { block: Int -> FloatArray(3) { scene[block] } }
        val frames = listOf(1f, 0.25f, 4f, 1f / 16f, 16f).map { frame(it, grey) }
        val out = FloatArray(width * height * 3)
        mergeRadiance(frames, width, height, out)
        for (block in 0 until blocks) {
            val at = (block / (width / 2) * 2 * width + block % (width / 2) * 2) * 3
            val wanted = scene[block]
            if (wanted > 15f) continue
            for (channel in 0 until 3) {
                assertEquals("block $block", wanted, out[at + channel], wanted * 0.06f + 2e-4f)
            }
        }
        assertTrue(scene.max() < 15f && scene.max() > 10f)
    }

    @Test
    fun oneFrameAloneCannotSeePastWhite() {
        val grey = { block: Int -> FloatArray(3) { 0.05f + block * 0.2f } }
        val out = FloatArray(width * height * 3)
        mergeRadiance(listOf(frame(1f, grey)), width, height, out)
        assertEquals(0.05f, out[0], 0.01f)
        assertTrue(out[out.size - 1] <= 1f)
    }

    @Test
    fun whatIsWhiteInEveryFrameTakesTheShortestOnesWord() {
        val bright = { _: Int -> FloatArray(3) { 500f } }
        val out = FloatArray(width * height * 3)
        mergeRadiance(listOf(1f, 0.25f, 4f).map { frame(it, bright) }, width, height, out)
        // At least four times white: the most that a frame gathering a quarter as long can say.
        for (value in out) assertEquals(4f, value, 0.05f)
    }

    @Test
    fun colourComesThroughTheMerge() {
        val colour = floatArrayOf(0.6f, 0.15f, 0.03f)
        val out = FloatArray(width * height * 3)
        mergeRadiance(listOf(1f, 0.25f, 4f).map { frame(it) { colour } }, width, height, out)
        for (channel in 0 until 3) {
            assertEquals(colour[channel], out[channel], colour[channel] * 0.12f + 0.004f)
        }
        assertTrue(out[0] > out[1] && out[1] > out[2])
    }

    @Test
    fun aColourSurvivesTheTripToYuvAndBack() {
        val yuv = IntArray(3)
        for (colour in listOf(intArrayOf(0, 0, 0), intArrayOf(255, 255, 255), intArrayOf(200, 40, 90), intArrayOf(10, 180, 250))) {
            rgbToYuv(colour[0], colour[1], colour[2], yuv)
            val back = yuvToArgb(yuv[0], yuv[1], yuv[2])
            assertTrue(abs((back shr 16 and 0xFF) - colour[0]) <= 2)
            assertTrue(abs((back shr 8 and 0xFF) - colour[1]) <= 2)
            assertTrue(abs((back and 0xFF) - colour[2]) <= 2)
        }
    }

    @Test
    fun theToneCurveKeepsOrderAndFitsAScreen() {
        val curve = ToneCurve(key = 0.5f, brightest = 400f)
        val out = FloatArray(3)
        var last = -1f
        for (step in 0..60) {
            val light = 0.001f * Math.pow(1.25, step.toDouble()).toFloat()
            curve.map(light, light, light, out)
            assertTrue(out[0] in 0f..1f)
            assertTrue("$light", out[0] >= last)
            last = out[0]
        }
        // The typical brightness comes out as middle grey, give or take the squeeze; the brightest as white.
        curve.map(0.5f, 0.5f, 0.5f, out)
        assertEquals(linearToSrgb(0.18f / 1.18f), out[0], 0.02f)
        curve.map(400f, 400f, 400f, out)
        assertEquals(1f, out[0], 0.01f)
        curve.map(0f, 0f, 0f, out)
        assertEquals(0f, out[0], 0f)
    }

    @Test
    fun theToneCurveIsFoundFromTheLightItself() {
        val rgb = FloatArray(300) { if (it < 150) 0.1f else 10f }
        val out = FloatArray(3)
        val curve = ToneCurve.over(rgb)
        // The geometric mean of a tenth and ten is one, which is what lands on middle grey.
        curve.map(1f, 1f, 1f, out)
        assertEquals(linearToSrgb(0.18f / 1.18f), out[0], 0.03f)
        // Points no frame reached hold nothing and do not drag the mean down.
        val holed = rgb + FloatArray(300)
        ToneCurve.over(holed).map(1f, 1f, 1f, out)
        assertEquals(linearToSrgb(0.18f / 1.18f), out[0], 0.03f)
    }

    @Test
    fun shrinkingAveragesWhatEachPointStandsFor() {
        val wide = 12
        val high = 8
        val y = ByteArray(wide * high) { ((it % wide) * 10).toByte() }
        val vu = ByteArray(wide * high / 2) { if (it % 2 == 0) 100 else (it % wide * 4).toByte() }
        assertEquals(6, shrunkSide(wide, 2))
        assertEquals(4, shrunkSide(high, 2))
        assertEquals(4, shrunkSide(14, 3))
        val outY = ByteArray(6 * 4)
        val outVu = ByteArray(6 * 4 / 2)
        shrinkNv21(y, vu, wide, high, 2, outY, outVu)
        for (row in 0 until 4) for (column in 0 until 6) {
            assertEquals(column * 20 + 5, outY[row * 6 + column].toInt() and 0xFF)
        }
        for (row in 0 until 2) for (column in 0 until 3) {
            assertEquals(100, outVu[row * 6 + column * 2].toInt() and 0xFF)
            // The second of each pair was four times its place in the row: 4 and 12, 20 and 28, 36 and 44.
            assertEquals(column * 16 + 8, outVu[row * 6 + column * 2 + 1].toInt() and 0xFF)
        }
    }
}
