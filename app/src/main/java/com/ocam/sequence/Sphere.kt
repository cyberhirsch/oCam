package com.ocam.sequence

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/*
 * The geometry a guided panorama stands on, with no Android in it.
 *
 * The world is the motion sensor's: x east, y north, z up. An attitude is the sensor's rotation
 * matrix, nine numbers row by row, that carries the phone's own axes into the world: x to the right
 * of the screen held upright, y up it, z out of it towards whoever is holding it. The lens looks out
 * of the back, along minus z. Yaw is degrees clockwise from north and pitch is degrees above the
 * horizon, as everywhere else in the app.
 *
 * A frame is always meant the way the phone's own axes have it: columns along x, rows down y. That
 * is the sensor's picture turned by the sensor's orientation and by nothing else, so how the phone is
 * being held is in the attitude and nowhere else.
 */

/** Where the lens points for [attitude], as a unit vector in the world. */
fun lensDirection(attitude: FloatArray, out: FloatArray) {
    out[0] = -attitude[2]
    out[1] = -attitude[5]
    out[2] = -attitude[8]
}

fun yawDegreesOf(direction: FloatArray): Float =
    Math.toDegrees(atan2(direction[0], direction[1]).toDouble()).toFloat()

fun pitchDegreesOf(direction: FloatArray): Float =
    Math.toDegrees(asin(direction[2].coerceIn(-1f, 1f)).toDouble()).toFloat()

/** The unit vector at [yawDegrees] and [pitchDegrees]. */
fun directionOf(yawDegrees: Float, pitchDegrees: Float, out: FloatArray) {
    val yaw = Math.toRadians(yawDegrees.toDouble())
    val pitch = Math.toRadians(pitchDegrees.toDouble())
    out[0] = (cos(pitch) * sin(yaw)).toFloat()
    out[1] = (cos(pitch) * cos(yaw)).toFloat()
    out[2] = sin(pitch).toFloat()
}

/** The angle between two unit vectors, in degrees. */
fun degreesBetween(a: FloatArray, b: FloatArray): Float =
    Math.toDegrees(acos((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).coerceIn(-1f, 1f)).toDouble()).toFloat()

/** How far one attitude is turned from another, about whatever axis, in degrees. */
fun degreesTurned(from: FloatArray, to: FloatArray): Float {
    var trace = 0f
    for (i in 0 until 9) trace += from[i] * to[i]
    return Math.toDegrees(acos(((trace - 1f) / 2f).coerceIn(-1f, 1f)).toDouble()).toFloat()
}

/**
 * [attitude] in a world turned so that [originYawDegrees] is where north was. Everything a panorama
 * keeps is measured from where its first frame pointed, and this is how an attitude gets there.
 */
fun rebased(attitude: FloatArray, originYawDegrees: Float, out: FloatArray) {
    val angle = Math.toRadians(originYawDegrees.toDouble())
    val c = cos(angle).toFloat()
    val s = sin(angle).toFloat()
    for (column in 0 until 3) {
        val east = attitude[column]
        val north = attitude[3 + column]
        out[column] = east * c - north * s
        out[3 + column] = east * s + north * c
        out[6 + column] = attitude[6 + column]
    }
}

/** [a] times [b], both three by three. [out] may be neither of them. */
fun multiplied(a: FloatArray, b: FloatArray, out: FloatArray) {
    for (row in 0 until 3) for (column in 0 until 3) {
        out[row * 3 + column] = a[row * 3] * b[column] + a[row * 3 + 1] * b[3 + column] +
            a[row * 3 + 2] * b[6 + column]
    }
}

/**
 * Where a direction in the world falls for a camera at [attitude], on the plane one unit in front of
 * the lens: [out] takes how far to the phone's right and how far up it. False when it is behind.
 */
fun ontoLensPlane(attitude: FloatArray, direction: FloatArray, out: FloatArray): Boolean {
    val x = attitude[0] * direction[0] + attitude[3] * direction[1] + attitude[6] * direction[2]
    val y = attitude[1] * direction[0] + attitude[4] * direction[1] + attitude[7] * direction[2]
    val z = attitude[2] * direction[0] + attitude[5] * direction[1] + attitude[8] * direction[2]
    if (z > -1e-4f) return false
    out[0] = x / -z
    out[1] = y / -z
    return true
}

/** The direction in the world that a point of the lens plane, as [ontoLensPlane] gives it, looks at. */
fun fromLensPlane(attitude: FloatArray, right: Float, up: Float, out: FloatArray) {
    val length = sqrt(right * right + up * up + 1f)
    val x = right / length
    val y = up / length
    val z = -1f / length
    out[0] = attitude[0] * x + attitude[1] * y + attitude[2] * z
    out[1] = attitude[3] * x + attitude[4] * y + attitude[5] * z
    out[2] = attitude[6] * x + attitude[7] * y + attitude[8] * z
}

/**
 * An equirectangular picture, twice as wide as it is high: yaw runs along it with nought in the
 * middle and clockwise to the right, pitch runs up it with the zenith in the top row. That is what
 * Blender and Unreal take for a sky. A pixel's place is its middle, so column c is at c + 0.5.
 */
class Equirectangular(val width: Int) {
    val height = width / 2

    fun column(yawDegrees: Float): Float = (wrappedDegrees(yawDegrees) / 360f + 0.5f) * width

    fun row(pitchDegrees: Float): Float = (0.5f - pitchDegrees / 180f) * height

    fun yawDegrees(column: Float): Float = (column / width - 0.5f) * 360f

    fun pitchDegrees(row: Float): Float = (0.5f - row / height) * 180f
}

/** Somewhere to point the lens, measured from where the first frame pointed. */
class GuideTarget(val yawDegrees: Float, val pitchDegrees: Float) {
    /** Straight up or straight down, where a frame may be turned any way about the lens. */
    val pole: Boolean get() = abs(pitchDegrees) > 89f
}

/** How much of what a frame takes in, measured from its middle, counts on when covering a sphere. */
const val SPHERE_MARGIN = 0.15f

/** How much of a frame its neighbours on a sphere are first laid out to share. */
private const val SPHERE_OVERLAP = 0.25f

/**
 * One row along the horizon, all the way round. Neighbours are four tenths of a frame apart or a
 * little less, which is the overlap the stitcher wants for laying its seams, and evenly spaced so
 * that the last one is as far from the first as any other two.
 */
fun cylinderTargets(acrossDegrees: Float): List<GuideTarget> {
    val count = ceil(360f / (acrossDegrees * 0.4f)).toInt().coerceAtLeast(3)
    return List(count) { GuideTarget(wrappedDegrees(it * 360f / count), 0f) }
}

/**
 * Rows of targets from which frames [acrossDegrees] by [downDegrees] take in every direction there
 * is, and one straight up and one straight down. The first is on the horizon where the lens started.
 *
 * The rows are worked out from the frame with a quarter of it given to overlap, and then checked: a
 * frame tilted up takes in less of the horizon's turn at its lower edge than a level one does, and
 * what that leaves uncovered is easier to look for than to write down. If anything is missed the
 * overlap is raised and the rows are laid out again.
 */
fun sphereTargets(acrossDegrees: Float, downDegrees: Float): List<GuideTarget> {
    var keep = 1f - SPHERE_OVERLAP
    var targets = sphereRows(acrossDegrees * keep, downDegrees * keep)
    repeat(12) {
        if (coversSphere(targets, acrossDegrees, downDegrees, SPHERE_MARGIN)) return targets
        keep *= 0.92f
        targets = sphereRows(acrossDegrees * keep, downDegrees * keep)
    }
    return targets
}

private fun sphereRows(across: Float, down: Float): List<GuideTarget> {
    // What the frame at a pole is sure of, however it is turned: the circle inside it.
    val cap = min(across, down) / 2f
    val span = 180f - 2f * cap
    // An odd number of rows, so that one of them is the horizon and the first frame can be level.
    val rows = ceil(span / down).toInt().coerceAtLeast(1) or 1
    val band = span / rows
    val edge = tan(Math.toRadians(across / 2.0))
    val targets = ArrayList<GuideTarget>()
    val order = (0 until rows).sortedBy { abs(it - rows / 2) }
    for (row in order) {
        val pitch = -span / 2f + (row + 0.5f) * band
        val tilt = Math.toRadians(pitch.toDouble())
        // The corner of the row's band nearest the horizon, where a tilted frame is narrowest.
        val low = tan(Math.toRadians(band / 2.0))
        val half = atan2(edge, cos(tilt) + low * abs(sin(tilt)))
        val count = ceil(Math.PI / half).toInt().coerceAtLeast(3)
        // Every other row is set half a step along, so that its joins are not over the last row's.
        val shift = if ((row - rows / 2) % 2 == 0) 0f else 0.5f
        for (index in 0 until count) {
            targets += GuideTarget(wrappedDegrees((index + shift) * 360f / count), pitch)
        }
    }
    targets += GuideTarget(0f, 90f)
    targets += GuideTarget(0f, -90f)
    return targets
}

/**
 * Whether frames at [targets], held level, take in every direction between them, counting only the
 * part of each frame within 1 - [margin] of the way from its middle to its edge. A frame at a pole
 * counts for the circle inside it, since nobody can say which way round it will be held.
 */
fun coversSphere(
    targets: List<GuideTarget>,
    acrossDegrees: Float,
    downDegrees: Float,
    margin: Float,
    stepDegrees: Float = 2f,
): Boolean = leastCovered(targets, acrossDegrees, downDegrees, margin, stepDegrees) == null

/** A direction none of the frames take in, as yaw and pitch, or null when there is none. */
fun leastCovered(
    targets: List<GuideTarget>,
    acrossDegrees: Float,
    downDegrees: Float,
    margin: Float,
    stepDegrees: Float = 2f,
): Pair<Float, Float>? {
    val reachX = (tan(Math.toRadians(acrossDegrees / 2.0)) * (1f - margin)).toFloat()
    val reachY = (tan(Math.toRadians(downDegrees / 2.0)) * (1f - margin)).toFloat()
    val reachPole = cos(atan(min(reachX, reachY)))
    val frames = targets.map { TargetFrame(it) }
    val direction = FloatArray(3)
    var pitch = -90f
    while (pitch <= 90f) {
        // Fewer steps round the sphere where it is narrower, so the samples stay evenly apart.
        val around = max(1, ceil(360f / stepDegrees * cos(Math.toRadians(pitch.toDouble()))).toInt())
        for (index in 0 until around) {
            val yaw = index * 360f / around
            directionOf(yaw, pitch, direction)
            if (frames.none { it.takesIn(direction, reachX, reachY, reachPole) }) return yaw to pitch
        }
        pitch += stepDegrees
    }
    return null
}

/** A level camera pointed at a target: which way is ahead of it, to its right and up. */
private class TargetFrame(target: GuideTarget) {
    private val pole = target.pole
    private val ahead = FloatArray(3).also { directionOf(target.yawDegrees, target.pitchDegrees, it) }
    private val right = FloatArray(3).also { directionOf(target.yawDegrees + 90f, 0f, it) }
    private val up = floatArrayOf(
        right[1] * ahead[2] - right[2] * ahead[1],
        right[2] * ahead[0] - right[0] * ahead[2],
        right[0] * ahead[1] - right[1] * ahead[0],
    )

    fun takesIn(direction: FloatArray, reachX: Float, reachY: Float, reachPole: Float): Boolean {
        val depth = direction[0] * ahead[0] + direction[1] * ahead[1] + direction[2] * ahead[2]
        if (pole) return depth >= reachPole
        if (depth <= 0f) return false
        val x = (direction[0] * right[0] + direction[1] * right[1] + direction[2] * right[2]) / depth
        val y = (direction[0] * up[0] + direction[1] * up[1] + direction[2] * up[2]) / depth
        return abs(x) <= reachX && abs(y) <= reachY
    }
}
