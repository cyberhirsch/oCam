package com.ocam.sequence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SphereTest {

    @Test
    fun anAttitudeSaysWhereTheLensPoints() {
        val lens = FloatArray(3)
        for ((yaw, pitch) in listOf(0f to 0f, 75f to 20f, -140f to -55f, 10f to 88f)) {
            lensDirection(attitudeOf(yaw, pitch, 7f), lens)
            assertEquals(yaw, yawDegreesOf(lens), 0.01f)
            assertEquals(pitch, pitchDegreesOf(lens), 0.01f)
        }
    }

    @Test
    fun aDirectionAndItsPlaceInTheRoundPictureAgree() {
        val map = Equirectangular(2048)
        val direction = FloatArray(3)
        for (yaw in listOf(-179f, -90f, -1f, 0f, 33f, 120f, 179f)) {
            for (pitch in listOf(-89f, -40f, 0f, 15f, 89f)) {
                val column = map.column(yaw)
                val row = map.row(pitch)
                assertTrue(column in 0f..2048f && row in 0f..1024f)
                directionOf(map.yawDegrees(column), map.pitchDegrees(row), direction)
                assertEquals(yaw, yawDegreesOf(direction), 0.01f)
                assertEquals(pitch, pitchDegreesOf(direction), 0.01f)
            }
        }
        // Nought is the middle, the zenith is the top row, and turning right moves right.
        assertEquals(1024f, map.column(0f), 0.001f)
        assertEquals(0f, map.row(90f), 0.001f)
        assertTrue(map.column(10f) > map.column(0f))
        // Either side of the seam at the back is the two ends of the picture.
        assertEquals(2048f, map.column(179.999f), 0.01f)
        assertEquals(0f, map.column(-179.999f), 0.01f)
    }

    @Test
    fun aPointOfAFrameAndItsDirectionAgree() {
        val direction = FloatArray(3)
        val plane = FloatArray(2)
        for (attitude in listOf(attitudeOf(40f, 10f), attitudeOf(-100f, 60f, 12f), attitudeOnItsSide(5f, -30f))) {
            for ((right, up) in listOf(0f to 0f, 0.4f to -0.3f, -0.6f to 0.5f)) {
                fromLensPlane(attitude, right, up, direction)
                assertTrue(ontoLensPlane(attitude, direction, plane))
                assertEquals(right, plane[0], 1e-4f)
                assertEquals(up, plane[1], 1e-4f)
            }
        }
    }

    @Test
    fun whatIsToTheRightAndAboveLandsThere() {
        val plane = FloatArray(2)
        val direction = FloatArray(3)
        val attitude = attitudeOf(30f, 0f)
        directionOf(40f, 0f, direction)
        assertTrue(ontoLensPlane(attitude, direction, plane))
        assertTrue(plane[0] > 0.1f && abs(plane[1]) < 1e-4f)
        directionOf(30f, 10f, direction)
        assertTrue(ontoLensPlane(attitude, direction, plane))
        assertTrue(plane[1] > 0.1f && abs(plane[0]) < 1e-4f)
        directionOf(210f, 0f, direction)
        assertFalse(ontoLensPlane(attitude, direction, plane))
        // On its side, what is above in the world is along the phone's x axis.
        directionOf(30f, 10f, direction)
        assertTrue(ontoLensPlane(attitudeOnItsSide(30f, 0f), direction, plane))
        assertTrue(abs(plane[0]) > 0.1f && abs(plane[1]) < 1e-4f)
    }

    @Test
    fun rebasingCountsYawFromTheStart() {
        val turned = FloatArray(9)
        val lens = FloatArray(3)
        rebased(attitudeOf(250f, 35f, 4f), 200f, turned)
        lensDirection(turned, lens)
        assertEquals(50f, yawDegreesOf(lens), 0.01f)
        assertEquals(35f, pitchDegreesOf(lens), 0.01f)
        assertEquals(0f, degreesTurned(turned, attitudeOf(50f, 35f, 4f)), 0.05f)
    }

    @Test
    fun howFarAnAttitudeHasTurnedIsMeasuredAboutAnyAxis() {
        assertEquals(12f, degreesTurned(attitudeOf(10f, 0f), attitudeOf(22f, 0f)), 0.01f)
        assertEquals(9f, degreesTurned(attitudeOf(10f, 5f), attitudeOf(10f, 14f)), 0.01f)
        assertEquals(6f, degreesTurned(attitudeOf(10f, 5f, 1f), attitudeOf(10f, 5f, 7f)), 0.01f)
    }

    @Test
    fun aCylindersTargetsGoAllTheWayRoundWithTheStitchersOverlap() {
        for (across in listOf(38f, 52f, 66f, 100f)) {
            val targets = cylinderTargets(across)
            val step = 360f / targets.size
            assertTrue("$across: $step", step <= across * 0.4f + 1e-3f)
            // No more of them than it takes: one fewer would be too far apart.
            assertTrue(360f / (targets.size - 1) > across * 0.4f)
            assertEquals(0f, targets[0].yawDegrees, 0f)
            for (index in targets.indices) {
                assertEquals(0f, targets[index].pitchDegrees, 0f)
                assertEquals(0f, wrappedDegrees(targets[index].yawDegrees - index * step), 1e-3f)
            }
        }
    }

    /** Lenses as phones have them, held upright and on their side: a tele, a main one and two wides. */
    private val lenses = listOf(30f to 40f, 40f to 30f, 52f to 66f, 66f to 52f, 80f to 100f, 100f to 80f, 62f to 46f)

    @Test
    fun aSpheresTargetsLeaveNoDirectionOut() {
        for ((across, down) in lenses) {
            val targets = sphereTargets(across, down)
            assertNull(
                "$across x $down with ${targets.size} frames",
                leastCovered(targets, across, down, SPHERE_MARGIN, stepDegrees = 1f),
            )
            assertEquals(0f, targets[0].yawDegrees, 0f)
            assertEquals(0f, targets[0].pitchDegrees, 1e-3f)
            assertEquals(1, targets.count { it.pitchDegrees > 89f })
            assertEquals(1, targets.count { it.pitchDegrees < -89f })
        }
    }

    @Test
    fun aSphereTakesNoMoreFramesThanItsLensNeeds() {
        // The area of a sphere over the area a frame is sure of, with room for rows not packing well.
        for ((across, down) in lenses) {
            val targets = sphereTargets(across, down)
            val sure = Math.toRadians(across * 0.85) * Math.toRadians(down * 0.85)
            val least = 4 * Math.PI / sure
            assertTrue("$across x $down: ${targets.size} against $least", targets.size <= least * 2.6 + 4)
        }
        assertTrue(sphereTargets(100f, 80f).size < sphereTargets(52f, 66f).size)
    }

    @Test
    fun theCheckNoticesAMissingFrame() {
        val targets = sphereTargets(52f, 66f)
        for (drop in listOf(0, targets.size / 2, targets.size - 1)) {
            val without = targets.filterIndexed { index, _ -> index != drop }
            // With no margin held back the neighbours may just reach; with all the overlap gone they cannot.
            assertNotNull(leastCovered(without, 52f * 0.75f, 66f * 0.75f, 0f))
        }
        assertTrue(coversSphere(targets, 52f, 66f, SPHERE_MARGIN))
    }
}
