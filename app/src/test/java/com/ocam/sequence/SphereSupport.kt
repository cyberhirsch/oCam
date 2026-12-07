package com.ocam.sequence

import kotlin.math.cos
import kotlin.math.sin

/**
 * The motion sensor's matrix for a phone held upright with its lens at [yawDegrees] and
 * [pitchDegrees] and its right edge lifted by [rollDegrees].
 */
internal fun attitudeOf(yawDegrees: Float, pitchDegrees: Float, rollDegrees: Float = 0f): FloatArray {
    val ahead = FloatArray(3).also { directionOf(yawDegrees, pitchDegrees, it) }
    val level = FloatArray(3).also { directionOf(yawDegrees + 90f, 0f, it) }
    val above = floatArrayOf(
        level[1] * ahead[2] - level[2] * ahead[1],
        level[2] * ahead[0] - level[0] * ahead[2],
        level[0] * ahead[1] - level[1] * ahead[0],
    )
    val roll = Math.toRadians(rollDegrees.toDouble())
    val c = cos(roll).toFloat()
    val s = sin(roll).toFloat()
    val out = FloatArray(9)
    for (axis in 0 until 3) {
        out[axis * 3] = level[axis] * c + above[axis] * s
        out[axis * 3 + 1] = above[axis] * c - level[axis] * s
        out[axis * 3 + 2] = -ahead[axis]
    }
    return out
}

/** The same phone turned onto its side, so that its y axis lies along the horizon. */
internal fun attitudeOnItsSide(yawDegrees: Float, pitchDegrees: Float): FloatArray =
    attitudeOf(yawDegrees, pitchDegrees, 90f)
