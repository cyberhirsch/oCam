package com.ocam.sequence

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How wide to make a sphere's picture: no finer than the lens resolves, and no larger than fits in
 * [freeBytes] with half of it left for everything else. A point costs sixteen bytes while frames
 * are being laid on, three sums and a weight, and a little more when the files are written.
 *
 * @param focal the lens's focal length in pixels of the frames as the camera gives them.
 */
fun sphereCanvasWidth(freeBytes: Long, focal: Float): Int {
    val points = freeBytes / 2 / 20
    val byMemory = sqrt(2.0 * points)
    val byLens = 2.0 * Math.PI * focal
    return (min(min(byMemory, byLens), 8192.0).toInt() / 64 * 64).coerceAtLeast(512)
}

/**
 * How many times smaller to keep a sphere's frames: as small as leaves them no coarser than the
 * picture they are laid onto, so that a whole sphere of brackets fits in the cache.
 */
fun sphereShrink(focal: Float, canvasWidth: Int): Int =
    floor(2.0 * Math.PI * focal / canvasWidth).toInt().coerceAtLeast(1)

/**
 * Every direction there is, as light, built up one frame at a time.
 *
 * A frame is put where the motion sensor said the phone was pointing. Before it is laid on it can
 * be [refined] against what is already there, which takes out most of what the sensor got wrong
 * between neighbours; where there is too little in the overlap to compare, or the pictures ask for
 * more of a move than a sensor could be wrong by, the sensor's word stands. There is no adjustment
 * of all the frames together afterwards, so a small error can remain where the last frame of a row
 * meets the first, and things close to the camera double wherever the phone was turned about the
 * hand rather than about its lens.
 *
 * Where frames overlap they are averaged, each counting for most in its middle and for nothing at
 * its edges. Exposure, focus and white balance are fixed for the whole sphere, so there is nothing
 * to even out and no seam to hide; a frame that is out of place shows as softness, not as a step.
 */
class SphereCanvas(val width: Int) {
    val map = Equirectangular(width)
    val height = map.height

    /** Red, green and blue for each point, summed with their weights until [resolve]. */
    val light = FloatArray(width * height * 3)
    val weight = FloatArray(width * height)

    private val sinYaw = FloatArray(width)
    private val cosYaw = FloatArray(width)
    private val sinPitch = FloatArray(height)
    private val cosPitch = FloatArray(height)
    private var resolved = false

    init {
        require(width % 2 == 0) { "A sphere is twice as wide as high: $width" }
        for (column in 0 until width) {
            val yaw = Math.toRadians(map.yawDegrees(column + 0.5f).toDouble())
            sinYaw[column] = sin(yaw).toFloat()
            cosYaw[column] = cos(yaw).toFloat()
        }
        for (row in 0 until height) {
            val pitch = Math.toRadians(map.pitchDegrees(row + 0.5f).toDouble())
            sinPitch[row] = sin(pitch).toFloat()
            cosPitch[row] = cos(pitch).toFloat()
        }
    }

    /**
     * Lay a frame on.
     *
     * @param rgb the frame as light, red, green and blue for each point, with its columns along the
     *   phone's x axis and its rows down the phone's y axis.
     * @param focal the focal length in pixels of this frame.
     * @param attitude where the phone was, measured from where the sphere's first frame pointed.
     */
    fun add(rgb: FloatArray, frameWidth: Int, frameHeight: Int, focal: Float, attitude: FloatArray) {
        check(!resolved) { "The sphere is finished" }
        val cx = (frameWidth - 1) / 2f
        val cy = (frameHeight - 1) / 2f
        val reach = cos(atan(sqrt(cx * cx + cy * cy) / focal))
        val rows = rowsWithin(attitude, sqrt(cx * cx + cy * cy) / focal)
        val first = rows.first
        inBands(rows.last - first + 1) { from, to ->
            for (row in first + from until first + to) {
                val up = sinPitch[row]
                val flat = cosPitch[row]
                for (column in 0 until width) {
                    val east = flat * sinYaw[column]
                    val north = flat * cosYaw[column]
                    val depth = -(attitude[2] * east + attitude[5] * north + attitude[8] * up)
                    if (depth < reach) continue
                    val x = cx + focal * (attitude[0] * east + attitude[3] * north + attitude[6] * up) / depth
                    val y = cy - focal * (attitude[1] * east + attitude[4] * north + attitude[7] * up) / depth
                    if (x < 0f || y < 0f || x > frameWidth - 1.001f || y > frameHeight - 1.001f) continue
                    // Most in the middle and nothing at the edges, so that no frame ends in a step.
                    val share = (1f - abs(x - cx) / (cx + 1f)) * (1f - abs(y - cy) / (cy + 1f))
                    val x0 = x.toInt()
                    val y0 = y.toInt()
                    val fx = x - x0
                    val fy = y - y0
                    val base = (y0 * frameWidth + x0) * 3
                    val below = base + frameWidth * 3
                    val at = row * width + column
                    for (channel in 0 until 3) {
                        val top = rgb[base + channel] + (rgb[base + 3 + channel] - rgb[base + channel]) * fx
                        val bottom = rgb[below + channel] + (rgb[below + 3 + channel] - rgb[below + channel]) * fx
                        light[at * 3 + channel] += (top + (bottom - top) * fy) * share
                    }
                    weight[at] += share
                }
            }
        }
    }

    /** The rows a frame can reach, from how high the lens points and how far a corner is from it. */
    private fun rowsWithin(attitude: FloatArray, cornerTangent: Float): IntRange {
        val pitch = Math.toDegrees(kotlin.math.asin((-attitude[8]).coerceIn(-1f, 1f)).toDouble()).toFloat()
        val corner = Math.toDegrees(atan(cornerTangent).toDouble()).toFloat()
        val top = floor(map.row(min(90f, pitch + corner))).toInt().coerceIn(0, height - 1)
        val bottom = ceil(map.row(max(-90f, pitch - corner))).toInt().coerceIn(0, height - 1)
        return top..bottom
    }

    /**
     * Where the pictures say a frame was, given where the sensor said: [attitude] corrected so that
     * the frame lines up with what has already been laid on, or null when that cannot be told.
     */
    fun refined(rgb: FloatArray, frameWidth: Int, frameHeight: Int, focal: Float, attitude: FloatArray): FloatArray? {
        check(!resolved) { "The sphere is finished" }
        val step = max(1, ceil(max(frameWidth, frameHeight) / REFINE_LONG_SIDE.toFloat()).toInt())
        val smallWidth = frameWidth / step
        val smallHeight = frameHeight / step
        if (smallWidth < 16 || smallHeight < 16) return null
        val taken = GrayImage(smallWidth, smallHeight)
        for (row in 0 until smallHeight) {
            for (column in 0 until smallWidth) {
                var sum = 0f
                for (down in 0 until step) for (across in 0 until step) {
                    val at = ((row * step + down) * frameWidth + column * step + across) * 3
                    sum += luminance(rgb[at], rgb[at + 1], rgb[at + 2])
                }
                taken.data[row * smallWidth + column] = comparable(sum / (step * step))
            }
        }
        // Twice over: the first pass gets close, and the second looks again from there, where what
        // a small turn does to a picture is nearer to the shift and twist it is being fitted with.
        var current = attitude
        var improved = false
        repeat(REFINE_PASSES) {
            val next = refinedOnce(taken, focal / step, current) ?: return@repeat
            if (degreesTurned(attitude, next) > MOST_CORRECTION) return@repeat
            current = next
            improved = true
        }
        return current.takeIf { improved }
    }

    private fun refinedOnce(taken: GrayImage, focal: Float, attitude: FloatArray): FloatArray? {
        val smallWidth = taken.width
        val smallHeight = taken.height
        val there = GrayImage(smallWidth, smallHeight)
        val cx = (smallWidth - 1) / 2f
        val cy = (smallHeight - 1) / 2f
        val direction = FloatArray(3)
        var known = 0
        var middleX = 0f
        var middleY = 0f
        for (row in 0 until smallHeight) {
            for (column in 0 until smallWidth) {
                fromLensPlane(attitude, (column - cx) / focal, -(row - cy) / focal, direction)
                val x = map.column(yawDegreesOf(direction)).toInt().coerceIn(0, width - 1)
                val y = map.row(pitchDegreesOf(direction)).toInt().coerceIn(0, height - 1)
                val at = y * width + x
                val counted = weight[at]
                there.data[row * smallWidth + column] = if (counted < LEAST_WEIGHT) -1f else {
                    known++
                    middleX += column - cx
                    middleY += row - cy
                    comparable(luminance(light[at * 3], light[at * 3 + 1], light[at * 3 + 2]) / counted)
                }
            }
        }
        if (known < LEAST_KNOWN * smallWidth * smallHeight) return null

        val found = ImageAligner.align(taken, there, Similarity.IDENTITY, allowScale = false)
        val move = found.transform
        val most = MOST_MOVE * max(smallWidth, smallHeight)
        if (!found.reliable || abs(move.tx) > most || abs(move.ty) > most || abs(move.b) > MOST_TURN) return null

        // Two points of the frame, as rays from where they are and from where the pictures say they
        // belong. The turn that carries the one pair onto the other is the correction, and it goes
        // on the phone's side of the attitude because that is where the rays are. The points are
        // taken in the middle of the overlap, where the fit was made: a turn moves the edge of a
        // picture further than its middle, and the overlap is at an edge.
        middleX /= known
        middleY /= known
        val reach = min(cx, cy) / 4f
        val from = Triad(rayAt(middleX, middleY, focal), rayAt(middleX + reach, middleY, focal))
        val to = Triad(
            rayAt(move.mapX(middleX, middleY), move.mapY(middleX, middleY), focal),
            rayAt(move.mapX(middleX + reach, middleY), move.mapY(middleX + reach, middleY), focal),
        )
        val correction = FloatArray(9)
        for (row in 0 until 3) for (column in 0 until 3) {
            correction[row * 3 + column] = to.first[row] * from.first[column] +
                to.second[row] * from.second[column] + to.third[row] * from.third[column]
        }
        return FloatArray(9).also { multiplied(attitude, correction, it) }
    }

    /** A point of the frame, across and down from its middle, as a ray in the phone's own axes. */
    private fun rayAt(across: Float, down: Float, focal: Float): FloatArray {
        val length = sqrt(across * across + down * down + focal * focal)
        return floatArrayOf(across / length, -down / length, -focal / length)
    }

    /** Three directions at right angles, the first along one ray and the second towards another. */
    private class Triad(val first: FloatArray, towards: FloatArray) {
        val second: FloatArray
        val third: FloatArray

        init {
            val along = towards[0] * first[0] + towards[1] * first[1] + towards[2] * first[2]
            val x = towards[0] - along * first[0]
            val y = towards[1] - along * first[1]
            val z = towards[2] - along * first[2]
            val length = sqrt(x * x + y * y + z * z)
            second = floatArrayOf(x / length, y / length, z / length)
            third = floatArrayOf(
                first[1] * second[2] - first[2] * second[1],
                first[2] * second[0] - first[0] * second[2],
                first[0] * second[1] - first[1] * second[0],
            )
        }
    }

    /**
     * Turn the sums into light. Afterwards [light] holds the picture, and a point no frame reached
     * holds none.
     *
     * @return the share of the sphere that some frame reached, by area.
     */
    fun resolve(): Float {
        if (!resolved) {
            for (at in weight.indices) {
                val counted = weight[at]
                if (counted < LEAST_WEIGHT) {
                    light[at * 3] = 0f
                    light[at * 3 + 1] = 0f
                    light[at * 3 + 2] = 0f
                    weight[at] = 0f
                } else {
                    light[at * 3] /= counted
                    light[at * 3 + 1] /= counted
                    light[at * 3 + 2] /= counted
                }
            }
            resolved = true
        }
        // A row near a pole is the same width in the picture and far less of the sphere.
        var reached = 0.0
        var all = 0.0
        for (row in 0 until height) {
            var count = 0
            for (column in 0 until width) if (weight[row * width + column] > 0f) count++
            reached += count * cosPitch[row].toDouble()
            all += width * cosPitch[row].toDouble()
        }
        return (reached / all).toFloat()
    }

    private companion object {
        /** Long side of the copies a frame and the sphere are compared at. */
        const val REFINE_LONG_SIDE = 320

        /** Below this a point has only the very edge of a frame on it, which is not worth trusting. */
        const val LEAST_WEIGHT = 1e-3f

        /** How much of a frame has to be on the sphere already before the two are compared. */
        const val LEAST_KNOWN = 0.15f

        /** How far the pictures may move a frame from where the sensor put it, as a share of it. */
        const val MOST_MOVE = 0.08f
        const val MOST_TURN = 0.06f

        /** How far, in degrees, the pictures may turn a frame from where the sensor had it in all. */
        const val MOST_CORRECTION = 5f
        const val REFINE_PASSES = 2

        /**
         * Light as something to compare by eye: brightness levels from nought to 255, with the range
         * squeezed so that a lamp and the wall beside it both have detail to line up on.
         */
        fun comparable(light: Float): Float = 255f * sqrt(light / (1f + light))
    }
}
