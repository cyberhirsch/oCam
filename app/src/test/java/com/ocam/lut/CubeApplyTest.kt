package com.ocam.lut

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CubeApplyTest {

    private val colours = intArrayOf(
        0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF336699.toInt(), 0x80C0FFEE.toInt(), 0xFF010203.toInt(),
        0xFFFE0180.toInt(),
    )

    @Test
    fun aCubeThatChangesNothingChangesNothing() {
        for (size in listOf(2, 17, 33)) {
            val pixels = colours.copyOf()
            identityCube(size).applyTo(pixels)
            for (i in pixels.indices) assertEquals("size $size", colours[i], pixels[i])
        }
    }

    @Test
    fun entriesAreReadRedFirst() {
        // A cube that swaps red and blue: an entry found on the wrong axis would show at once.
        val size = 5
        val swapped = identityCube(size)
        val values = swapped.values
        for (i in 0 until values.size / 3) {
            val red = values[i * 3]
            values[i * 3] = values[i * 3 + 2]
            values[i * 3 + 2] = red
        }
        val pixels = intArrayOf(0xFF102030.toInt(), 0xFFFF0000.toInt())
        swapped.applyTo(pixels)
        assertEquals(0xFF302010.toInt(), pixels[0])
        assertEquals(0xFF0000FF.toInt(), pixels[1])
    }

    @Test
    fun betweenEntriesIsBetweenTheirColours() {
        // Two entries an axis, every output the mean of its input: mid grey stays, colour goes.
        val cube = identityCube(2)
        for (i in 0 until 8) {
            val mean = (cube.values[i * 3] + cube.values[i * 3 + 1] + cube.values[i * 3 + 2]) / 3f
            for (c in 0 until 3) cube.values[i * 3 + c] = mean
        }
        val pixels = intArrayOf(0xFF808080.toInt(), 0xFFFF0000.toInt(), 0x40FFFF00)
        cube.applyTo(pixels)
        assertEquals(0xFF808080.toInt(), pixels[0])
        assertEquals(0xFF555555.toInt(), pixels[1])
        assertEquals(0x40AAAAAA, pixels[2])
    }

    @Test
    fun aPictureOfACubeIsThatCube() {
        val size = 3
        val exact = identityCube(size)
        val argb = IntArray(32) { i ->
            if (i >= 27) 0 else {
                val r = (exact.values[i * 3] * 255f).toInt()
                val g = (exact.values[i * 3 + 1] * 255f).toInt()
                val b = (exact.values[i * 3 + 2] * 255f).toInt()
                0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
            }
        }
        val cube = cubeFromAtlas("atlas", size, argb)
        assertEquals(size, cube.size)
        val pixels = colours.copyOf()
        cube.applyTo(pixels)
        for (i in pixels.indices) {
            for (shift in listOf(16, 8, 0)) {
                assertEquals((colours[i] shr shift and 0xFF).toFloat(), (pixels[i] shr shift and 0xFF).toFloat(), 1f)
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun aPictureTooSmallIsRefused() {
        cubeFromAtlas("short", 33, IntArray(100))
    }

    @Test
    fun onlyLooksMadeForAFinishedPictureAreOffered() {
        assertTrue(usableOnAPhone("film-emulation", "3D", "rec709", "srgb"))
        assertTrue(usableOnAPhone("creative-look", "3D", "rec709", "rec709"))
        assertFalse(usableOnAPhone("creative-look", "3D", "sony-s-gamut3", "sony-s-log3"))
        assertFalse(usableOnAPhone("camera-transform", "3D", "rec709", "srgb"))
        assertFalse(usableOnAPhone("film-emulation", "1D", "rec709", "srgb"))
    }

    @Test
    fun aTitleBecomesAFileName() {
        assertEquals("Kodak Portra 400 (VC).cube", lookFileName("Kodak Portra 400 (VC)"))
        assertEquals("Action - Magenta 01.cube", lookFileName("Action - Magenta 01"))
        assertEquals("a b c.cube", lookFileName("a/b\\c:"))
        assertEquals("look.cube", lookFileName("///"))
        assertTrue(lookFileName("x".repeat(200)).length <= 65)
    }
}
