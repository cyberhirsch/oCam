package com.ocam.edit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoEditTest {

    private fun red(c: Int) = c shr 16 and 0xFF
    private fun green(c: Int) = c shr 8 and 0xFF
    private fun blue(c: Int) = c and 0xFF

    @Test
    fun nothingChosenChangesNothing() {
        val matrix = colorMatrix(PhotoEdit())
        for (colour in intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF336699.toInt(), 0x80C0FFEE.toInt())) {
            assertEquals(colour, applyMatrix(matrix, colour))
        }
        assertArrayEquals(IntArray(256) { it }, toneCurve(0f, 0f))
        assertTrue(PhotoEdit().isIdentity)
    }

    @Test
    fun exposureBrightensAndDarkens() {
        val grey = 0xFF606060.toInt()
        assertTrue(red(applyMatrix(colorMatrix(PhotoEdit(exposure = 0.5f)), grey)) > 0x60)
        assertTrue(red(applyMatrix(colorMatrix(PhotoEdit(exposure = -0.5f)), grey)) < 0x60)
    }

    @Test
    fun contrastLeavesMiddleGreyAndSpreadsTheRest() {
        val matrix = colorMatrix(PhotoEdit(contrast = 1f))
        assertEquals(128f, red(applyMatrix(matrix, 0xFF808080.toInt())).toFloat(), 1f)
        assertTrue(red(applyMatrix(matrix, 0xFF404040.toInt())) < 0x40)
        assertTrue(red(applyMatrix(matrix, 0xFFC0C0C0.toInt())) > 0xC0)
    }

    @Test
    fun noSaturationIsGrey() {
        val out = applyMatrix(colorMatrix(PhotoEdit(saturation = -1f)), 0xFF2060E0.toInt())
        assertEquals(red(out), green(out))
        assertEquals(green(out), blue(out))
    }

    @Test
    fun warmthMovesRedAndBlueApart() {
        val out = applyMatrix(colorMatrix(PhotoEdit(warmth = 1f)), 0xFF808080.toInt())
        assertTrue(red(out) > 0x80)
        assertTrue(blue(out) < 0x80)
        assertEquals(0x80, green(out))
    }

    @Test
    fun monoLookIsGreyWhateverTheSlidersSay() {
        val out = applyMatrix(colorMatrix(PhotoEdit(saturation = 1f, warmth = 1f, look = Look.MONO)), 0xFF2060E0.toInt())
        assertEquals(red(out), green(out))
        assertEquals(green(out), blue(out))
    }

    @Test
    fun alphaIsKept() {
        val out = applyMatrix(colorMatrix(PhotoEdit(exposure = 1f, look = Look.FADE)), 0x40102030)
        assertEquals(0x40, out ushr 24)
    }

    @Test
    fun toneCurveKeepsTheEndsAndNeverTurnsBack() {
        for (highlights in listOf(-1f, 0f, 1f)) {
            for (shadows in listOf(-1f, 0f, 1f)) {
                val curve = toneCurve(highlights, shadows)
                assertEquals(0, curve[0])
                assertEquals(255, curve[255])
                for (i in 1..255) assertTrue("h=$highlights s=$shadows at $i", curve[i] >= curve[i - 1])
            }
        }
    }

    @Test
    fun shadowsLiftTheDarkAndHighlightsTheBright() {
        val lifted = toneCurve(0f, 1f)
        assertTrue(lifted[64] > 64)
        assertTrue(lifted[64] - 64 > lifted[230] - 230)
        val pulled = toneCurve(-1f, 0f)
        assertTrue(pulled[192] < 192)
        assertTrue(192 - pulled[192] > 30 - pulled[30])
    }

    @Test
    fun curveIsAppliedToEveryChannel() {
        val pixels = intArrayOf(0xFF102030.toInt())
        applyCurve(pixels, IntArray(256) { 255 - it })
        assertEquals(0xFFEFDFCF.toInt(), pixels[0])
    }

    @Test
    fun straighteningNeedsNoZoomWhenLevel() {
        assertEquals(1f, straightenZoom(4000f, 3000f, 0f), 1e-5f)
        assertTrue(straightenZoom(4000f, 3000f, 5f) > 1f)
        assertEquals(straightenZoom(4000f, 3000f, 5f), straightenZoom(4000f, 3000f, -5f), 1e-5f)
        // A square turned an eighth of a turn needs the square root of two.
        assertEquals(1.41421f, straightenZoom(100f, 100f, 45f), 1e-4f)
    }

    @Test
    fun ratioCropIsCentredAndTheRightShape() {
        val frame = 4f / 3f
        val square = cropToRatio(1f, frame)
        assertEquals(1f, square.width * frame / square.height, 1e-4f)
        assertEquals(0f, square.top, 1e-6f)
        assertEquals(1f - square.right, square.left, 1e-6f)

        val wide = cropToRatio(16f / 9f, frame)
        assertEquals(0f, wide.left, 1e-6f)
        assertEquals(16f / 9f, wide.width * frame / wide.height, 1e-4f)
    }

    @Test
    fun movingACropStopsAtTheEdge() {
        val crop = CropRect(0.2f, 0.2f, 0.6f, 0.6f)
        val moved = dragCrop(crop, CropGrip.MOVE, 0.9f, -0.9f, 0f, 1f)
        assertEquals(1f, moved.right, 1e-6f)
        assertEquals(0f, moved.top, 1e-6f)
        assertEquals(crop.width, moved.width, 1e-6f)
        assertEquals(crop.height, moved.height, 1e-6f)
    }

    @Test
    fun draggingACornerKeepsTheOppositeOne() {
        val crop = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
        val out = dragCrop(crop, CropGrip.TOP_LEFT, 0.1f, 0.05f, 0f, 1f)
        assertEquals(0.3f, out.left, 1e-6f)
        assertEquals(0.25f, out.top, 1e-6f)
        assertEquals(0.8f, out.right, 1e-6f)
        assertEquals(0.8f, out.bottom, 1e-6f)
    }

    @Test
    fun aCropCannotBeDraggedToNothingOrOutOfTheFrame() {
        val crop = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
        val tiny = dragCrop(crop, CropGrip.BOTTOM_RIGHT, -5f, -5f, 0f, 1f)
        assertEquals(SMALLEST_CROP, tiny.width, 1e-6f)
        assertEquals(SMALLEST_CROP, tiny.height, 1e-6f)
        val huge = dragCrop(crop, CropGrip.BOTTOM_RIGHT, 5f, 5f, 0f, 1f)
        assertEquals(1f, huge.right, 1e-6f)
        assertEquals(1f, huge.bottom, 1e-6f)
    }

    @Test
    fun aLockedShapeSurvivesADrag() {
        val frame = 3f / 2f
        val start = cropToRatio(1f, frame)
        for (grip in listOf(CropGrip.TOP_LEFT, CropGrip.TOP_RIGHT, CropGrip.BOTTOM_LEFT, CropGrip.BOTTOM_RIGHT)) {
            for (move in listOf(-0.2f, 0.07f, 3f)) {
                val out = dragCrop(start, grip, move, -move, 1f, frame)
                assertEquals("$grip $move", 1f, out.width * frame / out.height, 1e-3f)
                assertTrue(out.left >= -1e-6f && out.top >= -1e-6f && out.right <= 1f + 1e-6f && out.bottom <= 1f + 1e-6f)
            }
        }
    }

    @Test
    fun trimStaysInsideTheClipAndInOrder() {
        assertEquals(0L to 10_000L, clampTrim(-5, 99_000, 10_000))
        assertEquals(4_000L to 4_500L, clampTrim(4_000, 3_000, 10_000))
        assertEquals(9_500L to 10_000L, clampTrim(9_900, 10_000, 10_000))
        assertEquals(0L to 200L, clampTrim(0, 100, 200))
    }
}
