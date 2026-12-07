package com.ocam.sequence

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.max

/** What a panorama is laid onto, and so where the lens has to be pointed for it. */
enum class PanoramaKind(val label: String) {
    /** One row along the horizon, joined into a wide picture. */
    CYLINDER("CYL"),

    /** Every direction there is, bracketed, and written as an HDRI. */
    SPHERE("SPHERE"),
}

/** A target as the screen draws it: where it is, and whether its frame has been taken. */
class GuideMark(val yawDegrees: Float, val pitchDegrees: Float, val done: Boolean)

/**
 * What the screen needs to draw the guide over the live picture. It changes when a frame is taken
 * or the hint does, not as the phone moves: the screen reads the attitude for itself, as often as it
 * draws, and works out where each mark is from that.
 *
 * @property originYawDegrees the yaw the marks are measured from, in the motion sensor's own world;
 *   not a number until the lens has been near the horizon, and until then there is nothing to draw.
 * @property marks the targets taken and the ones to go for next; the rest are not shown yet.
 * @property tanHalfX half of what the preview takes in along the phone's own x axis, as a tangent,
 *   and [tanHalfY] the same along its y axis.
 */
class PanoramaGuideView(
    val kind: PanoramaKind,
    val originYawDegrees: Float,
    val marks: List<GuideMark>,
    val taken: Int,
    val total: Int,
    val hint: String?,
    val tanHalfX: Float,
    val tanHalfY: Float,
)

/**
 * Where to point next, and when the lens is there. The first reading with the lens near the horizon
 * fixes where yaw is counted from; after that a target is taken once the middle of the frame has
 * been on it, with the phone level and still, for a moment.
 *
 * A cylinder is taken in order, because the stitcher joins each frame to the one before: the first
 * turn away from the start picks the direction and from then on only the next target along shows. A
 * sphere is placed frame by frame from the motion sensor, so any target beside one already taken
 * will do, and the choice of where to go next is left to whoever is holding the phone.
 *
 * @param acrossDegrees what a frame takes in sideways as the phone is held, and [downDegrees] up
 *   and down.
 * @param sidewaysIsX whether the phone's own x axis is the one lying along the horizon, which it is
 *   held upright and is not on its side.
 */
class PanoramaGuide(
    val kind: PanoramaKind,
    acrossDegrees: Float,
    downDegrees: Float,
    private val sidewaysIsX: Boolean,
) {
    val targets: List<GuideTarget> = when (kind) {
        PanoramaKind.CYLINDER -> cylinderTargets(acrossDegrees)
        PanoramaKind.SPHERE -> sphereTargets(acrossDegrees, downDegrees)
    }
    private val directions = targets.map { target ->
        FloatArray(3).also { directionOf(target.yawDegrees, target.pitchDegrees, it) }
    }
    private val done = BooleanArray(targets.size)
    private val reach: Float

    private var last = -1
    private var direction = 0
    private var aimedAt = -1
    private var aimedSinceMs = 0L
    private val lens = FloatArray(3)
    private val turned = FloatArray(9)

    /** The yaw everything is measured from; not a number until the first reading near the horizon. */
    var originYawDegrees = Float.NaN
        private set

    /** What to tell whoever is holding the phone, or null when the marks say it all. */
    var hint: String? = null
        private set

    var taken = 0
        private set

    val total: Int get() = targets.size

    val complete: Boolean get() = taken == targets.size

    init {
        // A target shows once one within reach of it is done. A quarter more than the furthest any
        // target is from its nearest neighbour reaches the next row and the pole, and not past them.
        var furthest = 0f
        for (index in targets.indices) {
            var nearest = Float.MAX_VALUE
            for (other in targets.indices) {
                if (other != index) nearest = minOf(nearest, degreesBetween(directions[index], directions[other]))
            }
            furthest = max(furthest, nearest)
        }
        reach = furthest * 1.25f
    }

    /** The targets worth going for now, by index. */
    fun showing(): List<Int> {
        if (taken == 0) return listOf(0)
        if (kind == PanoramaKind.CYLINDER) {
            val count = targets.size
            val ahead = when (direction) {
                0 -> listOf((last + 1) % count, (last + count - 1) % count)
                else -> listOf(((last + direction) % count + count) % count)
            }
            return ahead.distinct().filter { !done[it] }
        }
        return targets.indices.filter { index ->
            !done[index] && targets.indices.any { done[it] && degreesBetween(directions[index], directions[it]) <= reach }
        }
    }

    /**
     * Take in where the phone is now.
     *
     * @param attitude the motion sensor's rotation matrix.
     * @param degreesPerSecond how fast the phone is turning.
     * @return the target whose frame should be taken now, or -1.
     */
    fun update(attitude: FloatArray, degreesPerSecond: Float, nowMs: Long): Int {
        lensDirection(attitude, lens)
        val pitch = pitchDegreesOf(lens)
        if (originYawDegrees.isNaN()) {
            // Straight up and straight down have no yaw to speak of, so nothing can start from there.
            if (abs(pitch) > MOST_START_PITCH) {
                hint = "Point at the horizon to start"
                return -1
            }
            originYawDegrees = yawDegreesOf(lens)
        }
        rebased(attitude, originYawDegrees, turned)
        lensDirection(turned, lens)
        // How far the edge that should lie along the horizon is from doing so.
        val roll = Math.toDegrees(asin((if (sidewaysIsX) turned[6] else turned[7]).coerceIn(-1f, 1f)).toDouble()).toFloat()

        var nearest = -1
        var off = Float.MAX_VALUE
        for (index in showing()) {
            val distance = degreesBetween(lens, directions[index])
            if (distance < off) {
                off = distance
                nearest = index
            }
        }
        if (nearest < 0 || off > AIM_DEGREES) {
            aimedAt = -1
            hint = when {
                kind == PanoramaKind.CYLINDER && pitch > MOST_TILT -> "Tilt down to the line"
                kind == PanoramaKind.CYLINDER && pitch < -MOST_TILT -> "Tilt up to the line"
                abs(pitch) < POLE_FREE_PITCH && abs(roll) > MOST_ROLL -> "Level the phone"
                else -> null
            }
            return -1
        }
        val rolled = !targets[nearest].pole && abs(roll) > MOST_ROLL
        val moving = degreesPerSecond > if (kind == PanoramaKind.SPHERE) SPHERE_STILL else CYLINDER_STILL
        if (rolled || moving) {
            aimedAt = -1
            hint = if (rolled) "Level the phone" else "Hold still"
            return -1
        }
        hint = null
        if (aimedAt != nearest) {
            aimedAt = nearest
            aimedSinceMs = nowMs
        }
        return if (nowMs - aimedSinceMs >= DWELL_MS) nearest else -1
    }

    /** The frame for a target is in hand. */
    fun markTaken(index: Int) {
        if (done[index]) return
        done[index] = true
        taken++
        if (last >= 0 && direction == 0) {
            direction = if (index == (last + 1) % targets.size) 1 else -1
        }
        last = index
        aimedAt = -1
    }

    /**
     * @param hint what to say, when whoever is taking the frames knows better than the guide: that
     *   a bracket is being taken, or that one had to be thrown away.
     */
    fun view(tanHalfX: Float, tanHalfY: Float, hint: String? = this.hint): PanoramaGuideView {
        val shown = showing()
        val marks = targets.indices
            .filter { done[it] || it in shown }
            .map { GuideMark(targets[it].yawDegrees, targets[it].pitchDegrees, done[it]) }
        return PanoramaGuideView(
            kind = kind,
            originYawDegrees = originYawDegrees,
            marks = marks,
            taken = taken,
            total = targets.size,
            hint = hint,
            tanHalfX = tanHalfX,
            tanHalfY = tanHalfY,
        )
    }

    companion object {
        /** How near the middle of the frame has to be to a target, in degrees. */
        const val AIM_DEGREES = 2.5f

        /** How far the frame may be turned about the lens and still be taken. */
        const val MOST_ROLL = 5f

        /** How far off the horizon a cylinder's lens may wander before it is told. */
        private const val MOST_TILT = 6f

        /** Past this the lens is too near a pole for its yaw to mean much. */
        private const val MOST_START_PITCH = 45f

        /** Past this nothing is said about roll: near a pole any way round is level. */
        private const val POLE_FREE_PITCH = 70f

        /** Degrees a second below which the phone counts as still. A bracket needs it stiller. */
        private const val CYLINDER_STILL = 12f
        private const val SPHERE_STILL = 4f

        /** How long the lens has to rest on a target before its frame is taken. */
        private const val DWELL_MS = 200L

        /** What a frame takes in across [pixels] at a focal length of [focal] pixels, in degrees. */
        fun fieldDegrees(pixels: Int, focal: Float): Float =
            Math.toDegrees(2.0 * atan(pixels / 2.0 / focal)).toFloat()
    }
}
