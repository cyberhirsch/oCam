package com.ocam.sequence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanoramaGuideTest {

    private var clock = 0L

    /** Hold the phone at one place for long enough, and say which target that takes. */
    private fun PanoramaGuide.rest(attitude: FloatArray, rate: Float = 0f): Int {
        var asked = -1
        repeat(12) {
            clock += 33
            asked = update(attitude, rate, clock)
            if (asked >= 0) return asked
        }
        return asked
    }

    private fun PanoramaGuide.aimAt(index: Int, origin: Float, roll: Float = 0f): FloatArray {
        val target = targets[index]
        return attitudeOf(origin + target.yawDegrees, target.pitchDegrees, roll)
    }

    @Test
    fun theFirstReadingNearTheHorizonIsWhereYawStarts() {
        val guide = PanoramaGuide(PanoramaKind.CYLINDER, 52f, 66f, sidewaysIsX = true)
        assertEquals(-1, guide.update(attitudeOf(123f, 80f), 0f, 0L))
        assertEquals("Point at the horizon to start", guide.hint)
        assertTrue(guide.originYawDegrees.isNaN())
        guide.update(attitudeOf(123f, 3f), 0f, 33L)
        assertEquals(123f, guide.originYawDegrees, 0.01f)
        assertNull(guide.hint)
    }

    @Test
    fun aFrameIsTakenOnceTheLensRestsOnATarget() {
        val guide = PanoramaGuide(PanoramaKind.CYLINDER, 52f, 66f, sidewaysIsX = true)
        // Not at the first sight of it: it has to stay there.
        assertEquals(-1, guide.update(attitudeOf(40f, 1f), 0f, 0L))
        assertEquals(-1, guide.update(attitudeOf(40f, 1f), 0f, 100L))
        assertEquals(0, guide.update(attitudeOf(40f, 1f), 0f, 250L))
    }

    @Test
    fun nothingIsTakenWhileThePhoneMovesOrIsTurnedAboutItsLens() {
        val guide = PanoramaGuide(PanoramaKind.CYLINDER, 52f, 66f, sidewaysIsX = true)
        assertEquals(-1, guide.rest(attitudeOf(40f, 0f), rate = 30f))
        assertEquals("Hold still", guide.hint)
        assertEquals(-1, guide.rest(attitudeOf(40f, 0f, 9f)))
        assertEquals("Level the phone", guide.hint)
        assertEquals(0, guide.rest(attitudeOf(40f, 0f, 2f)))
        assertNull(guide.hint)
    }

    @Test
    fun heldOnItsSideLevelIsMeasuredAlongTheOtherEdge() {
        val upright = PanoramaGuide(PanoramaKind.CYLINDER, 66f, 52f, sidewaysIsX = true)
        assertEquals(-1, upright.rest(attitudeOnItsSide(40f, 0f)))
        val sideways = PanoramaGuide(PanoramaKind.CYLINDER, 66f, 52f, sidewaysIsX = false)
        assertEquals(0, sideways.rest(attitudeOnItsSide(40f, 0f)))
    }

    @Test
    fun aCylinderSaysWhenTheLensLeavesTheHorizon() {
        val guide = PanoramaGuide(PanoramaKind.CYLINDER, 52f, 66f, sidewaysIsX = true)
        guide.markTaken(guide.rest(attitudeOf(0f, 0f)))
        guide.update(attitudeOf(8f, 12f), 0f, clock + 33)
        assertEquals("Tilt down to the line", guide.hint)
        guide.update(attitudeOf(8f, -12f), 0f, clock + 66)
        assertEquals("Tilt up to the line", guide.hint)
        guide.update(attitudeOf(8f, 1f), 0f, clock + 99)
        assertNull(guide.hint)
    }

    @Test
    fun aCylinderGoesEitherWayAndThenKeepsToIt() {
        for (way in listOf(1, -1)) {
            val guide = PanoramaGuide(PanoramaKind.CYLINDER, 52f, 66f, sidewaysIsX = true)
            val count = guide.total
            assertEquals(listOf(0), guide.showing())
            guide.markTaken(guide.rest(guide.aimAt(0, 200f)))
            assertEquals(setOf(1, count - 1), guide.showing().toSet())

            var index = 0
            repeat(count - 1) {
                index = (index + way + count) % count
                // The target behind is not on offer, and resting on it takes nothing.
                if (it > 0) assertEquals(listOf(index), guide.showing())
                assertFalse(guide.complete)
                assertEquals(index, guide.rest(guide.aimAt(index, 200f)))
                guide.markTaken(index)
            }
            assertTrue(guide.complete)
            assertEquals(count, guide.taken)
            assertTrue(guide.showing().isEmpty())
        }
    }

    @Test
    fun aTargetNotOnOfferIsNotTaken() {
        val guide = PanoramaGuide(PanoramaKind.CYLINDER, 52f, 66f, sidewaysIsX = true)
        guide.markTaken(guide.rest(guide.aimAt(0, 0f)))
        assertEquals(-1, guide.rest(guide.aimAt(3, 0f)))
        assertEquals(-1, guide.rest(guide.aimAt(0, 0f)))
    }

    @Test
    fun aSphereOffersWhatIsBesideWhatIsDoneUntilNothingIsLeft() {
        val guide = PanoramaGuide(PanoramaKind.SPHERE, 52f, 66f, sidewaysIsX = true)
        assertEquals(listOf(0), guide.showing())
        guide.markTaken(guide.rest(guide.aimAt(0, 77f)))
        val beside = guide.showing()
        assertTrue(beside.isNotEmpty() && beside.size < guide.total - 1)
        // Whatever is on offer can be taken, in any order, and that reaches every target there is.
        var steps = 0
        while (!guide.complete) {
            val next = guide.showing().last()
            assertEquals(next, guide.rest(guide.aimAt(next, 77f)))
            guide.markTaken(next)
            steps++
        }
        assertEquals(guide.total - 1, steps)
    }

    @Test
    fun straightUpIsTakenHoweverThePhoneIsTurned() {
        val guide = PanoramaGuide(PanoramaKind.SPHERE, 100f, 80f, sidewaysIsX = true)
        guide.markTaken(guide.rest(guide.aimAt(0, 0f)))
        while (guide.targets.indices.none { guide.targets[it].pole && it in guide.showing() }) {
            val next = guide.showing().first()
            guide.markTaken(guide.rest(guide.aimAt(next, 0f)))
        }
        val pole = guide.showing().first { guide.targets[it].pole }
        val up = guide.targets[pole].pitchDegrees
        assertEquals(pole, guide.rest(attitudeOf(140f, up * 0.99f, 60f)))
    }

    @Test
    fun theScreenIsToldWhatIsDoneAndWhatIsNext() {
        val guide = PanoramaGuide(PanoramaKind.CYLINDER, 52f, 66f, sidewaysIsX = true)
        guide.markTaken(guide.rest(guide.aimAt(0, 30f)))
        val view = guide.view(0.5f, 0.7f)
        assertEquals(30f, view.originYawDegrees, 0.01f)
        assertEquals(1, view.taken)
        assertEquals(guide.total, view.total)
        assertEquals(3, view.marks.size)
        assertEquals(1, view.marks.count { it.done })
    }
}
