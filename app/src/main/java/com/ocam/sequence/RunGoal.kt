package com.ocam.sequence

import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/*
 * What a run of frames sets out to do, decided once when the shutter is pressed and not changed
 * after: how often a frame comes, how long each gathers light and at what sensitivity.
 *
 * It exists because a phone cannot merge frames as fast as its sensor can make them. Asked for
 * more than it can take, it falls behind, drops frames where it happens to, and gets hot; asked for
 * what it can take, every frame is merged and the gaps between them are the ones chosen here.
 */

/**
 * The goal of a run.
 *
 * @property framePeriodNs how long from the start of one frame to the start of the next.
 * @property exposureNs how much of that the shutter is open for.
 * @property fills whether the shutter is open for all of it, so that no light goes unseen.
 * @property stopsFromMeter how much brighter than metered the frames are, or darker if negative,
 *   where the lens could not go as far as the goal asked.
 */
class RunGoal(
    val framePeriodNs: Long,
    val exposureNs: Long,
    val iso: Int,
    val fills: Boolean,
    val stopsFromMeter: Float,
) {
    val framesPerSecond: Float get() = 1e9f / framePeriodNs
}

/**
 * What the lens and the phone can do.
 *
 * @property sensorFrameNs the least time the sensor takes over a frame at the size being merged.
 * @property mergeCostNs how long this phone took to read and merge one such frame, measured.
 */
class RunLimits(
    val isoMin: Int,
    val isoMax: Int,
    val exposureMinNs: Long,
    val exposureMaxNs: Long,
    val sensorFrameNs: Long,
    val mergeCostNs: Long,
)

/**
 * The shortest frame period this phone keeps up with: no shorter than the sensor's own, and half as
 * long again as a merge takes. The half is for what a run does beside merging, which is showing the
 * picture and writing its video, and for the phone to stay cool enough to go on doing it.
 */
fun sustainablePeriodNs(limits: RunLimits): Long = max(limits.sensorFrameNs, limits.mergeCostNs * 3 / 2)

/** How far under the meter a bulb's frames are exposed, in stops. */
const val BULB_STOPS = -4f

/** What a mode would like of its frames, before the lens and the phone have their say. */
private class Wants(
    /** No point in frames coming faster than this. */
    val fastestNs: Long,
    /** Nor slower than this. */
    val slowestNs: Long,
    /** The sensitivity it would lengthen its frames to get down to. */
    val iso: Int,
    /** How much brighter than metered its frames should be; darker if negative. */
    val stops: Float = 0f,
)

private fun wantsOf(mode: SequenceMode, limits: RunLimits, targetNs: Long?): Wants = when (mode) {
    // A stroke of light should show as it is drawn, so frames come as fast as the phone keeps up
    // with, up to the fifteen a second its build-up video has. They are only made longer where
    // even the highest sensitivity is not enough.
    SequenceMode.PAINT -> Wants(66_666_667L, 500_000_000L, limits.isoMax)
    // An average loses its noise by the light it gathers, not by how many frames that comes in,
    // so each frame is as long as brings the sensitivity down to its lowest; but a run has to be
    // several frames, or it is not an average at all.
    SequenceMode.LONG -> Wants(
        66_666_667L,
        min(500_000_000L, max(66_666_667L, (targetNs ?: Long.MAX_VALUE) / 8)),
        limits.isoMin,
    )
    // Stars move a pixel in a few seconds, and a sky is dark: long frames, at four stops over the
    // lowest sensitivity, which is where a small sensor still has more stars than noise.
    // Light that adds up must start from next to nothing, or the room itself fills the picture in
    // a few frames: four stops under the meter leaves it a minute or so. Frames as for a painting,
    // but at the lowest sensitivity they can be had at, because noise adds up as well.
    SequenceMode.BULB -> Wants(66_666_667L, 500_000_000L, limits.isoMin, stops = BULB_STOPS)
    SequenceMode.TRAILS -> Wants(1_000_000_000L, 30_000_000_000L, min(limits.isoMax, limits.isoMin * 16))
    else -> Wants(0L, Long.MAX_VALUE, limits.isoMax)
}

/**
 * The goal for a run in [mode], from the exposure the scene was metered at.
 *
 * A light painting and star trails keep the brightest light each point saw, so light that falls
 * between two frames is lost: a gap in a stroke, a break in a trail. A long exposure averages, and
 * a gap there is a stutter in whatever moved. So all three want the shutter open for the whole of
 * each frame, and differ in how long a frame they would like. The shutter is fitted to the frame
 * and the sensitivity follows, so that the light gathered is what the meter asked for.
 *
 * Where that cannot be had, brightness comes first. In daylight the lowest sensitivity is still too
 * much for a shutter that fills the frame, so the shutter is shortened and there are gaps, which
 * only a filter on the lens would close. In the dark the highest may not be enough, and the frames
 * come out darker than metered.
 *
 * @param free whether sensitivity and shutter were both the meter's. If either was set by hand,
 *   both stay exactly as they are: the pair is what gives the brightness that was asked for, and
 *   only how often a frame comes is chosen here.
 * @param targetNs how much light a long exposure is to gather before it stops by itself.
 */
fun runGoal(
    mode: SequenceMode,
    iso: Int,
    exposureNs: Long,
    free: Boolean,
    limits: RunLimits,
    targetNs: Long? = null,
): RunGoal {
    val floor = sustainablePeriodNs(limits)
    val asked = iso.toDouble() * exposureNs
    if (!free || mode.blend == null || mode.timelapse) {
        val exposure = exposureNs.coerceIn(limits.exposureMinNs, limits.exposureMaxNs)
        val period = max(exposure, floor)
        return RunGoal(period, exposure, iso.coerceIn(limits.isoMin, limits.isoMax), fills(exposure, period), 0f)
    }
    val wants = wantsOf(mode, limits, targetNs)
    val metered = asked * 2.0.pow(wants.stops.toDouble())
    val fastest = max(floor, wants.fastestNs)
    var period = (metered / wants.iso).roundToLong().coerceIn(fastest, max(fastest, wants.slowestNs))
    var exposure = period.coerceIn(limits.exposureMinNs, limits.exposureMaxNs)
    var sensitivity = metered / exposure
    if (sensitivity < limits.isoMin) {
        exposure = (metered / limits.isoMin).roundToLong().coerceIn(limits.exposureMinNs, limits.exposureMaxNs)
        sensitivity = limits.isoMin.toDouble()
    }
    val set = sensitivity.roundToInt().coerceIn(limits.isoMin, limits.isoMax)
    period = max(period, exposure)
    val stops = (ln(set.toDouble() * exposure / asked) / ln(2.0)).toFloat()
    return RunGoal(period, exposure, set, fills(exposure, period), if (kotlin.math.abs(stops) < 0.05f) 0f else stops)
}

/** A sensor needs a moment between frames to read itself out, so nearly all of the frame is all of it. */
private fun fills(exposureNs: Long, periodNs: Long): Boolean = exposureNs >= periodNs * 0.95

/**
 * How a run is getting on against its goal, from the times of the frames that were merged. A frame
 * the camera dropped, or one the merge had no time for, shows as a step of two periods or more.
 */
class RunPace(private val periodNs: Long) {
    private var last = 0L
    private var spanNs = 0L
    private var resting = true

    /** Frames merged. */
    var frames = 0
        private set

    /** Frames that should have come between them and did not. */
    var missed = 0
        private set

    /** A frame taken at [timestampNs] was merged. */
    fun frame(timestampNs: Long) {
        if (resting) {
            resting = false
        } else {
            missed += max(0, ((timestampNs - last).toDouble() / periodNs).roundToInt() - 1)
            spanNs += timestampNs - last
            steps++
        }
        last = timestampNs
        frames++
    }

    private var steps = 0

    /** The run is being held: the time until the next frame is not time anything went missing in. */
    fun rest() {
        resting = true
    }

    /** Frames a second while the run was going, or null before there are two to measure between. */
    val framesPerSecond: Float?
        get() = if (steps == 0 || spanNs <= 0L) null else steps * 1e9f / spanNs

    /** Whether the run is behind its goal by enough to be worth saying. */
    val behind: Boolean get() = missed > 0 && missed * 50 > frames + missed
}

private fun rateText(framesPerSecond: Float): String = when {
    framesPerSecond >= 9.95f -> String.format(Locale.US, "%.0f fps", framesPerSecond)
    framesPerSecond >= 1f -> String.format(Locale.US, "%.1f fps", framesPerSecond)
    else -> String.format(Locale.US, "1 every %.1f s", 1f / framesPerSecond)
}

private fun shutterText(exposureNs: Long): String {
    val seconds = exposureNs / 1e9
    return if (seconds >= 0.4) String.format(Locale.US, "%.1f s", seconds)
    else "1/${(1.0 / seconds).roundToInt()}"
}

/** The goal in a line: how often, how long, how sensitive, and what could not be had. */
fun goalText(goal: RunGoal): String = buildString {
    append("goal ").append(rateText(goal.framesPerSecond))
    append(" · ").append(shutterText(goal.exposureNs))
    append(" · ISO ").append(goal.iso)
    if (!goal.fills) append(" · gaps")
    if (goal.stopsFromMeter != 0f) append(String.format(Locale.US, " · %+.1f EV", goal.stopsFromMeter))
}

/** What is being got instead, or null while the run keeps to its goal. */
fun paceText(pace: RunPace): String? {
    if (!pace.behind) return null
    val rate = pace.framesPerSecond ?: return null
    return "getting ${rateText(rate)}, ${pace.missed} missed"
}
