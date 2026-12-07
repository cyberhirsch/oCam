package com.ocam.sequence

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class RgbeTest {

    @Test
    fun aColourComesBackToWithinAPercentOfItsBrightest() {
        val bytes = ByteArray(4)
        val back = FloatArray(3)
        val colours = listOf(
            floatArrayOf(1f, 1f, 1f), floatArrayOf(0.18f, 0.18f, 0.18f), floatArrayOf(5000f, 3000f, 10f),
            floatArrayOf(0.0003f, 0.0001f, 0.0002f), floatArrayOf(0.7f, 0.01f, 0.3f), floatArrayOf(0.5f, 0.25f, 2f),
        )
        for (colour in colours) {
            Rgbe.encode(colour[0], colour[1], colour[2], bytes, 0)
            Rgbe.decode(bytes, 0, back, 0)
            val most = colour.max()
            for (channel in 0 until 3) assertEquals(colour[channel], back[channel], most * 0.008f)
        }
    }

    @Test
    fun theBytesAreTheOnesTheFormatSays() {
        val bytes = ByteArray(4)
        // One is a half times two: mantissa 128, exponent one above the 128 that stands for nought.
        Rgbe.encode(1f, 0.5f, 0.25f, bytes, 0)
        assertArrayEquals(byteArrayOf(128.toByte(), 64, 32, 129.toByte()), bytes)
        Rgbe.encode(0f, 0f, 0f, bytes, 0)
        assertArrayEquals(ByteArray(4), bytes)
        val back = floatArrayOf(9f, 9f, 9f)
        Rgbe.decode(bytes, 0, back, 0)
        assertArrayEquals(FloatArray(3), back, 0f)
    }

    @Test
    fun theHeaderIsOneAReaderKnows() {
        val text = String(Rgbe.header(4096, 2048), Charsets.US_ASCII)
        assertTrue(text.startsWith("#?RADIANCE\n"))
        assertTrue(text.contains("\nFORMAT=32-bit_rle_rgbe\n"))
        assertTrue(text.endsWith("\n\n-Y 2048 +X 4096\n"))
    }

    /** A reader written from the format's description, not from the writer. */
    private fun readRow(input: ByteArrayInputStream, width: Int): ByteArray {
        val out = ByteArray(width * 4)
        assertEquals(2, input.read())
        assertEquals(2, input.read())
        assertEquals(width, (input.read() shl 8) or input.read())
        for (channel in 0 until 4) {
            var at = 0
            while (at < width) {
                val count = input.read()
                if (count > 128) {
                    val value = input.read().toByte()
                    repeat(count - 128) { out[at++ * 4 + channel] = value }
                } else {
                    assertTrue(count > 0)
                    repeat(count) { out[at++ * 4 + channel] = input.read().toByte() }
                }
            }
            assertEquals(width, at)
        }
        return out
    }

    @Test
    fun rowsSurviveBeingRunLengthEncoded() {
        val width = 700
        val rows = listOf(
            // Flat, which is one long run and has to be said in pieces.
            ByteArray(width * 4) { 77 },
            // Nothing repeats.
            ByteArray(width * 4) { (it * 37 + it / 4 * 11).toByte() },
            // Runs and noise by turns, with runs too short to be worth saying among them.
            ByteArray(width * 4) { index ->
                val pixel = index / 4
                when {
                    pixel % 50 < 20 -> (pixel / 50).toByte()
                    pixel % 50 < 23 -> 9
                    else -> (pixel * 13 + index % 4).toByte()
                }
            },
        )
        val out = ByteArrayOutputStream()
        val scratch = ByteArray(width * 2 + 2)
        for (row in rows) Rgbe.writeRow(row, width, out, scratch)
        val input = ByteArrayInputStream(out.toByteArray())
        for (row in rows) assertArrayEquals(row, readRow(input, width))
        assertEquals(-1, input.read())
        // A flat row costs next to nothing.
        val flat = ByteArrayOutputStream().also { Rgbe.writeRow(rows[0], width, it, scratch) }
        assertTrue(flat.size() < 100)
    }

    @Test
    fun aRowTooNarrowToEncodeGoesOutAsItIs() {
        val row = ByteArray(5 * 4) { it.toByte() }
        val out = ByteArrayOutputStream()
        Rgbe.writeRow(row, 5, out, ByteArray(12))
        assertArrayEquals(row, out.toByteArray())
    }
}
