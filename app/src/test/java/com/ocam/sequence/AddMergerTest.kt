package com.ocam.sequence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AddMergerTest {

    private fun frame(luma: Int = 0, v: Int = 128, u: Int = 128) =
        ByteArray(16) { luma.toByte() } to ByteArray(8) { (if (it % 2 == 0) v else u).toByte() }

    private fun FrameMerger.nv21() = ByteArray(width * height * 3 / 2).also { writeNv21(it) }

    private fun ByteArray.at(index: Int) = this[index].toInt() and 0xFF

    private fun bulb() = FrameMerger.create(4, 4, SequenceMode.BULB)

    /** A frame with a full spot at 5, which sets white, and a stroke of [stroke] at 10. */
    private fun spotAndStroke(stroke: Int): Pair<ByteArray, ByteArray> = frame().also { (y, _) ->
        y[5] = 255.toByte()
        y[10] = stroke.toByte()
    }

    @Test
    fun lightIsShownAsItCameWhereAPointIsFull() {
        val merger = bulb()
        val (y, vu) = spotAndStroke(100)
        merger.add(y, vu)
        val out = merger.nv21()
        assertEquals(255, out.at(5))
        assertEquals(100.0, out.at(10).toDouble(), 2.0)
        assertEquals(0, out.at(0))
    }

    @Test
    fun theSameStrokeTwiceIsTwiceTheLight() {
        val merger = bulb()
        repeat(2) {
            val (y, vu) = spotAndStroke(100)
            merger.add(y, vu)
        }
        // Twice the light of sample 100 is sample 137 on sRGB's curve, not 200.
        assertEquals(137.0, merger.nv21().at(10).toDouble(), 2.0)
    }

    @Test
    fun aStrokeStaysThroughAnyNumberOfDarkFrames() {
        val merger = bulb()
        val (y, vu) = spotAndStroke(100)
        merger.add(y, vu)
        val before = merger.nv21().at(10)
        repeat(50) {
            val (dark, darkVu) = frame()
            merger.add(dark, darkVu)
        }
        assertEquals(before, merger.nv21().at(10))
    }

    @Test
    fun aLightThatLingersFillsItsOwnSpotAndDarkensNothing() {
        val merger = bulb()
        val (y, vu) = spotAndStroke(100)
        merger.add(y, vu)
        val before = merger.nv21().at(10)
        repeat(30) {
            val (spot, spotVu) = frame()
            spot[5] = 255.toByte()
            merger.add(spot, spotVu)
        }
        val out = merger.nv21()
        assertEquals(255, out.at(5))
        assertEquals(before, out.at(10))
    }

    @Test
    fun theSensorsFloorDoesNotAddUp() {
        val merger = bulb()
        repeat(200) {
            val (y, vu) = frame(luma = SequenceMode.BULB.gate)
            merger.add(y, vu)
        }
        assertEquals(0, merger.nv21().at(0))
    }

    @Test
    fun aPaintingOfDimStrokesIsLiftedByTwoStopsAndNoMore() {
        val merger = bulb()
        val (y, vu) = frame()
        y[10] = 60.toByte()
        merger.add(y, vu)
        // Four times the light of sample 60 is sample 117.
        assertEquals(117.0, merger.nv21().at(10).toDouble(), 3.0)
    }

    @Test
    fun colourStaysWithTheLightAndPalesAsAPointOverflows() {
        val merger = bulb()
        val (y, vu) = frame(luma = 100, v = 200, u = 100)
        merger.add(y, vu)
        val once = merger.nv21()
        assertEquals(200, once.at(16))
        assertEquals(100, once.at(17))
        repeat(40) { merger.add(y, vu) }
        val full = merger.nv21()
        assertEquals(255, full.at(0))
        assertTrue("v pales: ${full.at(16)}", full.at(16) in 128..150)
        assertTrue("u pales: ${full.at(17)}", full.at(17) in 120..128)
    }

    @Test
    fun aNewPictureStartsFromNothing() {
        val merger = bulb()
        val (y, vu) = spotAndStroke(200)
        repeat(5) { merger.add(y, vu) }
        merger.reset()
        val (next, nextVu) = spotAndStroke(100)
        merger.add(next, nextVu)
        assertEquals(100.0, merger.nv21().at(10).toDouble(), 2.0)
    }
}
