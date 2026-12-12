package com.ocam.sequence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunGoalTest {

    private val ms = 1_000_000L

    /** A phone's main lens: ISO 100 to 6400, 1/8000 to 30 s, ten frames a second at full size. */
    private fun limits(mergeMs: Long = 60, sensorMs: Long = 100) =
        RunLimits(100, 6400, 125_000L, 30_000 * ms, sensorMs * ms, mergeMs * ms)

    private fun light(goal: RunGoal) = goal.iso.toDouble() * goal.exposureNs

    @Test
    fun aBulbStartsFourStopsUnderTheMeterAtTheLowestSensitivity() {
        // A dark room: half a second at ISO 6400. Sixteen times less light, and frames that fill.
        val goal = runGoal(SequenceMode.BULB, 6400, 500 * ms, free = true, limits = limits())
        assertEquals(BULB_STOPS, goal.stopsFromMeter, 0.1f)
        assertEquals(500 * ms, goal.framePeriodNs)
        assertEquals(400, goal.iso)
        assertTrue(goal.fills)
    }

    @Test
    fun aBulbSetByHandIsLeftAsItWasSet() {
        val goal = runGoal(SequenceMode.BULB, 200, 250 * ms, free = false, limits = limits())
        assertEquals(0f, goal.stopsFromMeter, 0f)
        assertEquals(200, goal.iso)
        assertEquals(250 * ms, goal.exposureNs)
    }

    @Test
    fun aFrameComesNoFasterThanThePhoneMergesOne() {
        assertEquals(100 * ms, sustainablePeriodNs(limits(mergeMs = 60)))
        // A slow merge sets the pace, with half as much again left over.
        assertEquals(180 * ms, sustainablePeriodNs(limits(mergeMs = 120)))
        assertEquals(40 * ms, sustainablePeriodNs(limits(mergeMs = 10, sensorMs = 40)))
    }

    @Test
    fun aLightPaintingFillsItsFramesAndKeepsTheMeteredBrightness() {
        // Indoors in the evening: 1/15 at ISO 1600.
        val goal = runGoal(SequenceMode.PAINT, 1600, 66_666_667L, free = true, limits = limits())
        assertEquals(100 * ms, goal.framePeriodNs)
        assertEquals(100 * ms, goal.exposureNs)
        assertTrue(goal.fills)
        assertEquals(1600.0 * 66_666_667L, light(goal), 1600.0 * 66_666_667L * 0.01)
        assertEquals(0f, goal.stopsFromMeter, 0f)
        assertEquals(10f, goal.framesPerSecond, 0.01f)
    }

    @Test
    fun aLightPaintingIsNoFasterThanItsVideoEvenOnAFastPhone() {
        val goal = runGoal(SequenceMode.PAINT, 800, 20 * ms, true, limits(mergeMs = 10, sensorMs = 33))
        assertEquals(66_666_667L, goal.framePeriodNs)
        assertTrue(goal.fills)
    }

    @Test
    fun inTheDarkALightPaintingLengthensItsFramesBeforeItGivesUpBrightness() {
        // 1/4 s at ISO 6400: a tenth of a second is not enough even at the top.
        val dim = runGoal(SequenceMode.PAINT, 6400, 250 * ms, true, limits())
        assertEquals(250 * ms, dim.framePeriodNs)
        assertEquals(6400, dim.iso)
        assertEquals(0f, dim.stopsFromMeter, 0f)
        // Two seconds at ISO 6400 is more than half a second can hold: two stops under, and it says so.
        val dark = runGoal(SequenceMode.PAINT, 6400, 2000 * ms, true, limits())
        assertEquals(500 * ms, dark.framePeriodNs)
        assertEquals(6400, dark.iso)
        assertEquals(-2f, dark.stopsFromMeter, 0.01f)
    }

    @Test
    fun inDaylightBrightnessComesBeforeFillingTheFrame() {
        // 1/2000 at ISO 100: nothing lower to go to, so the shutter stays short and there are gaps.
        for (mode in listOf(SequenceMode.PAINT, SequenceMode.LONG)) {
            val goal = runGoal(mode, 100, 500_000L, true, limits(), targetNs = 8_000 * ms)
            assertEquals(100, goal.iso)
            assertEquals(500_000L, goal.exposureNs)
            assertEquals(100 * ms, goal.framePeriodNs)
            assertFalse(goal.fills)
            assertEquals(0f, goal.stopsFromMeter, 0f)
        }
    }

    @Test
    fun aLongExposureLengthensItsFramesToLowerTheSensitivity() {
        // 1/30 at ISO 800 is the light of 0.27 s at ISO 100.
        val goal = runGoal(SequenceMode.LONG, 800, 33_333_333L, true, limits(), targetNs = 8_000 * ms)
        assertEquals(100, goal.iso)
        assertEquals(266_666_664L, goal.exposureNs)
        assertTrue(goal.fills)
        assertEquals(0f, goal.stopsFromMeter, 0f)
        // A short run still has to be several frames: two seconds is eight of a quarter second.
        val short = runGoal(SequenceMode.LONG, 3200, 100 * ms, true, limits(), targetNs = 2_000 * ms)
        assertEquals(250 * ms, short.framePeriodNs)
        assertEquals(1280, short.iso)
    }

    @Test
    fun starTrailsTakeLongFramesAtAModerateSensitivity() {
        // What a meter makes of a night sky: a quarter second at the top of the range.
        val goal = runGoal(SequenceMode.TRAILS, 6400, 250 * ms, true, limits())
        assertEquals(1600, goal.iso)
        assertEquals(1_000 * ms, goal.exposureNs)
        assertTrue(goal.fills)
        // Darker still, and the frames grow, up to the half minute stars allow.
        val darker = runGoal(SequenceMode.TRAILS, 6400, 4_000 * ms, true, limits())
        assertEquals(16_000 * ms, darker.framePeriodNs)
        assertEquals(1600, darker.iso)
        // Never faster than a second, whatever the light.
        assertEquals(1_000 * ms, runGoal(SequenceMode.TRAILS, 100, 10 * ms, true, limits()).framePeriodNs)
    }

    @Test
    fun aLensThatCannotStayOpenThatLongSetsTheFrame() {
        val short = RunLimits(100, 6400, 125_000L, 250 * ms, 100 * ms, 60 * ms)
        val goal = runGoal(SequenceMode.TRAILS, 6400, 250 * ms, true, short)
        assertEquals(250 * ms, goal.exposureNs)
        assertEquals(6400, goal.iso)
        assertEquals(1_000 * ms, goal.framePeriodNs)
        assertFalse(goal.fills)
    }

    @Test
    fun whatWasSetByHandStaysAsItIs() {
        // Fifteen seconds at ISO 800, chosen for the stars.
        val trails = runGoal(SequenceMode.TRAILS, 800, 15_000 * ms, free = false, limits = limits())
        assertEquals(15_000 * ms, trails.exposureNs)
        assertEquals(15_000 * ms, trails.framePeriodNs)
        assertEquals(800, trails.iso)
        assertTrue(trails.fills)
        // A short shutter by hand is kept too; only how often a frame comes is fitted to the phone.
        val paint = runGoal(SequenceMode.PAINT, 400, 2 * ms, free = false, limits = limits(mergeMs = 120))
        assertEquals(2 * ms, paint.exposureNs)
        assertEquals(400, paint.iso)
        assertEquals(180 * ms, paint.framePeriodNs)
        assertFalse(paint.fills)
    }

    @Test
    fun aTimelapseKeepsItsExposureAndOnlyItsPaceIsSet() {
        val goal = runGoal(SequenceMode.LAPSE, 200, 10 * ms, free = true, limits = limits())
        assertEquals(10 * ms, goal.exposureNs)
        assertEquals(200, goal.iso)
        assertEquals(100 * ms, goal.framePeriodNs)
    }

    @Test
    fun theGoalIsNeverOutsideWhatTheLensDoes() {
        for (mode in listOf(SequenceMode.PAINT, SequenceMode.LONG, SequenceMode.TRAILS)) {
            for (iso in listOf(100, 800, 6400)) {
                for (exposure in listOf(125_000L, 10 * ms, 500 * ms, 30_000 * ms)) {
                    val lens = limits()
                    val goal = runGoal(mode, iso, exposure, true, lens, targetNs = 4_000 * ms)
                    assertTrue(goal.iso in lens.isoMin..lens.isoMax)
                    assertTrue(goal.exposureNs in lens.exposureMinNs..lens.exposureMaxNs)
                    assertTrue(goal.exposureNs <= goal.framePeriodNs)
                    assertTrue(goal.framePeriodNs >= sustainablePeriodNs(lens))
                }
            }
        }
    }

    @Test
    fun thePaceCountsWhatDidNotCome() {
        val pace = RunPace(100 * ms)
        assertNull(pace.framesPerSecond)
        var time = 5_000 * ms
        repeat(20) {
            pace.frame(time)
            time += 100 * ms + (if (it % 2 == 0) 3 * ms else -3 * ms)
        }
        assertEquals(20, pace.frames)
        assertEquals(0, pace.missed)
        assertFalse(pace.behind)
        assertEquals(10f, pace.framesPerSecond!!, 0.1f)
        assertNull(paceText(pace))
        // Then every other frame goes missing, and one gap is three frames wide.
        repeat(10) {
            time += 100 * ms
            pace.frame(time)
            time += 100 * ms
        }
        time += 200 * ms
        pace.frame(time)
        assertEquals(31, pace.frames)
        assertEquals(12, pace.missed)
        assertTrue(pace.behind)
        assertTrue(pace.framesPerSecond!! < 8f)
        assertTrue(paceText(pace)!!.endsWith("12 missed"))
    }

    @Test
    fun oneFrameMissedInAHundredIsNotWorthSaying() {
        val pace = RunPace(100 * ms)
        var time = 0L
        repeat(100) {
            time += if (it == 50) 200 * ms else 100 * ms
            pace.frame(time)
        }
        assertEquals(1, pace.missed)
        assertFalse(pace.behind)
    }

    @Test
    fun theGoalReadsAsALine() {
        assertEquals("goal 10 fps · 1/10 · ISO 1067", goalText(runGoal(SequenceMode.PAINT, 1600, 66_666_667L, true, limits())))
        assertEquals(
            "goal 10 fps · 1/2000 · ISO 100 · gaps",
            goalText(runGoal(SequenceMode.PAINT, 100, 500_000L, true, limits())),
        )
        assertEquals(
            "goal 2.0 fps · 0.5 s · ISO 6400 · -2.0 EV",
            goalText(runGoal(SequenceMode.PAINT, 6400, 2000 * ms, true, limits())),
        )
        assertEquals(
            "goal 1 every 16.0 s · 16.0 s · ISO 1600",
            goalText(runGoal(SequenceMode.TRAILS, 6400, 4_000 * ms, true, limits())),
        )
    }
}
