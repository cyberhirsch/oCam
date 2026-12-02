package com.ocam.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PointTrackerTest {

    private val width = 120
    private val height = 160

    /** An even grey frame with one square of speckle on it, its top left corner at [left], [top]. */
    private fun frame(left: Int, top: Int): IntArray {
        val luma = IntArray(width * height) { 100 }
        for (row in 0 until 25) {
            for (column in 0 until 25) {
                luma[(top + row) * width + left + column] = (row * 37 + column * 91 + row * column * 13) % 200 + 20
            }
        }
        return luma
    }

    @Test
    fun thePatchIsFollowedWhenItMoves() {
        val tracker = PointTracker()
        val seed = 52f / width to 72f / height
        assertNull(tracker.follow(frame(40, 60), width, height, 1, seed))
        val moved = tracker.follow(frame(46, 55), width, height, 1, seed)
        assertNotNull(moved)
        assertEquals(58.5f / width, moved!!.first, 0.001f)
        assertEquals(67.5f / height, moved.second, 0.001f)
    }

    @Test
    fun aPatchThatStaysReportsNothing() {
        val tracker = PointTracker()
        val seed = 52f / width to 72f / height
        tracker.follow(frame(40, 60), width, height, 1, seed)
        assertNull(tracker.follow(frame(40, 60), width, height, 1, seed))
    }

    @Test
    fun anEvenSurfaceIsNotFollowed() {
        val tracker = PointTracker()
        val seed = 0.8f to 0.9f
        tracker.follow(frame(10, 10), width, height, 1, seed)
        assertNull(tracker.follow(frame(16, 14), width, height, 1, seed))
    }

    @Test
    fun aPatchThatHasGoneLeavesThePointWhereItWas() {
        val tracker = PointTracker()
        val seed = 52f / width to 72f / height
        tracker.follow(frame(40, 60), width, height, 1, seed)
        assertNull(tracker.follow(IntArray(width * height) { 100 }, width, height, 1, seed))
    }

    @Test
    fun aNewTapStartsFromItsOwnPlace() {
        val tracker = PointTracker()
        tracker.follow(frame(40, 60), width, height, 1, 52f / width to 72f / height)
        // The second tap only takes its patch; nothing has moved yet.
        assertNull(tracker.follow(frame(40, 60), width, height, 2, 45f / width to 65f / height))
        val moved = tracker.follow(frame(43, 60), width, height, 2, 45f / width to 65f / height)
        assertEquals(48.5f / width, moved!!.first, 0.001f)
    }
}
