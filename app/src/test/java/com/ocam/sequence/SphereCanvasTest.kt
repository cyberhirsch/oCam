package com.ocam.sequence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.tan

class SphereCanvasTest {

    private val frameWidth = 200
    private val frameHeight = 250
    private val across = 60f
    private val focal = (frameWidth / 2f / tan(Math.toRadians(across / 2.0))).toFloat()
    private val down = PanoramaGuide.fieldDegrees(frameHeight, focal)

    /** Light from every direction: smooth, never dark, with something to line up on everywhere. */
    private fun scene(direction: FloatArray, channel: Int): Float {
        val x = direction[0]
        val y = direction[1]
        val z = direction[2]
        return 1.2f + 0.5f * sin(40f * x + 2f * sin(7f * z) + channel) * sin(36f * y + 2f * sin(6f * x)) +
            0.4f * sin(44f * z + 3f * y + 0.5f * channel)
    }

    /** The frame a camera at [attitude] takes of it, as light. */
    private fun frame(attitude: FloatArray): FloatArray {
        val rgb = FloatArray(frameWidth * frameHeight * 3)
        val direction = FloatArray(3)
        val cx = (frameWidth - 1) / 2f
        val cy = (frameHeight - 1) / 2f
        for (row in 0 until frameHeight) for (column in 0 until frameWidth) {
            fromLensPlane(attitude, (column - cx) / focal, -(row - cy) / focal, direction)
            for (channel in 0 until 3) rgb[(row * frameWidth + column) * 3 + channel] = scene(direction, channel)
        }
        return rgb
    }

    /** How far the canvas is from the scene, on average, over the points some frame reached. */
    private fun error(canvas: SphereCanvas): Float {
        val direction = FloatArray(3)
        var sum = 0f
        var count = 0
        for (row in 0 until canvas.height) for (column in 0 until canvas.width) {
            val at = row * canvas.width + column
            if (canvas.weight[at] <= 0f) continue
            directionOf(canvas.map.yawDegrees(column + 0.5f), canvas.map.pitchDegrees(row + 0.5f), direction)
            for (channel in 0 until 3) sum += abs(canvas.light[at * 3 + channel] - scene(direction, channel))
            count += 3
        }
        return sum / count
    }

    @Test
    fun framesAtEveryTargetBecomeTheWholeScene() {
        val targets = sphereTargets(across, down)
        val canvas = SphereCanvas(640)
        for (target in targets) {
            // A little off each target and a little turned, as a hand holds it.
            val attitude = attitudeOf(target.yawDegrees + 1.5f, target.pitchDegrees - 1f, 3f)
            canvas.add(frame(attitude), frameWidth, frameHeight, focal, attitude)
        }
        assertEquals(1f, canvas.resolve(), 0f)
        assertTrue("${error(canvas)}", error(canvas) < 0.02f)
    }

    @Test
    fun oneFrameLandsWhereItsAttitudeSays() {
        val canvas = SphereCanvas(256)
        val attitude = attitudeOnItsSide(-70f, 25f)
        canvas.add(frame(attitude), frameWidth, frameHeight, focal, attitude)
        val covered = canvas.resolve()
        assertTrue(covered > 0.03f && covered < 0.12f)
        assertTrue(error(canvas) < 0.02f)
        // The middle of the frame is on the sphere where the lens pointed, and the far side is empty.
        val middle = canvas.map.row(25f).toInt() * canvas.width + canvas.map.column(-70f).toInt()
        assertTrue(canvas.weight[middle] > 0f)
        val behind = canvas.map.row(-25f).toInt() * canvas.width + canvas.map.column(110f).toInt()
        assertEquals(0f, canvas.weight[behind], 0f)
    }

    @Test
    fun thePicturesPutRightWhatTheSensorGotWrong() {
        val targets = sphereTargets(across, down)
        // What the sensor is out by: a drift that comes and goes over the sphere, as a gyroscope's
        // does, and a little that is different for every frame.
        fun wrong(index: Int, target: GuideTarget) = attitudeOf(
            target.yawDegrees + 2f * sin(index * 0.3f) + 0.3f * sin(index * 2.1f),
            (target.pitchDegrees + 1.5f * sin(index * 0.25f + 1f) + 0.3f * sin(index * 1.3f)).coerceIn(-90f, 90f),
            1.2f * sin(index * 0.2f + 2f),
        )
        val bySensor = SphereCanvas(640)
        val byPictures = SphereCanvas(640)
        var corrected = 0
        var before = 0f
        var after = 0f
        targets.forEachIndexed { index, target ->
            val truth = attitudeOf(target.yawDegrees, target.pitchDegrees)
            val rgb = frame(truth)
            // The first frame is where everything is measured from, so the sensor is right about it.
            val said = if (index == 0) truth else wrong(index, target)
            bySensor.add(rgb, frameWidth, frameHeight, focal, said)
            val better = byPictures.refined(rgb, frameWidth, frameHeight, focal, said)
            if (better != null) {
                corrected++
                before += degreesTurned(said, truth)
                after += degreesTurned(better, truth)
            }
            byPictures.add(rgb, frameWidth, frameHeight, focal, better ?: said)
        }
        bySensor.resolve()
        byPictures.resolve()
        assertTrue("$corrected of ${targets.size}", corrected >= targets.size * 3 / 4)
        assertTrue("$after against $before", after < before * 0.4f)
        assertTrue("${error(byPictures)} against ${error(bySensor)}", error(byPictures) < error(bySensor) * 0.6f)
    }

    @Test
    fun aFrameWithNothingUnderItIsLeftToTheSensor() {
        val canvas = SphereCanvas(256)
        val first = attitudeOf(0f, 0f)
        assertNull(canvas.refined(frame(first), frameWidth, frameHeight, focal, first))
        canvas.add(frame(first), frameWidth, frameHeight, focal, first)
        // On the far side nothing overlaps; beside the first frame something does.
        val far = attitudeOf(180f, 0f)
        assertNull(canvas.refined(frame(far), frameWidth, frameHeight, focal, far))
        val beside = attitudeOf(25f, 0f)
        assertNotNull(canvas.refined(frame(beside), frameWidth, frameHeight, focal, attitudeOf(26f, 0.5f)))
    }

    @Test
    fun aFlatSkyIsLeftToTheSensor() {
        val canvas = SphereCanvas(256)
        val flat = FloatArray(frameWidth * frameHeight * 3) { 0.8f }
        canvas.add(flat, frameWidth, frameHeight, focal, attitudeOf(0f, 0f))
        assertNull(canvas.refined(flat, frameWidth, frameHeight, focal, attitudeOf(20f, 0f)))
    }

    @Test
    fun theSizeComesFromTheLensAndTheMemory() {
        // A lens with 3000 pixels of focal length resolves far more than fits; memory decides.
        val roomy = sphereCanvasWidth(400L shl 20, 3000f)
        assertTrue(roomy in 4096..8192 && roomy % 64 == 0)
        val tight = sphereCanvasWidth(100L shl 20, 3000f)
        assertTrue(tight < roomy && tight >= 2048)
        // Twenty bytes a point never comes to more than half of what is free.
        assertTrue(roomy.toLong() * (roomy / 2) * 20 <= (400L shl 20) / 2)
        // A coarse lens decides for itself, and its frames are kept as they are.
        val coarse = sphereCanvasWidth(400L shl 20, 200f)
        assertTrue(coarse <= 2 * Math.PI * 200 && coarse > 1100)
        assertEquals(1, sphereShrink(200f, coarse))
        // Frames are kept no coarser than the picture: one of its pixels at their middle is at least one of theirs.
        val shrink = sphereShrink(3000f, roomy)
        assertTrue(shrink >= 2)
        assertTrue(3000f / shrink >= roomy / (2 * Math.PI))
        assertTrue(3000f / (shrink + 1) < roomy / (2 * Math.PI))
    }
}
