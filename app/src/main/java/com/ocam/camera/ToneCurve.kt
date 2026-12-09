package com.ocam.camera

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * How the camera turns the light it measured into the numbers of a JPEG or HEIC.
 *
 * [STANDARD] is the phone's own development. The other two expose every frame a stop darker, so
 * a stop more of the highlights fits under the sensor's ceiling, and say with a curve of their own
 * where that light goes: [WIDE] back to a picture that looks ordinary, with the extra stop rolled
 * off at the top; [LOG] to a flat one that spends its numbers evenly over the stops, for a look
 * made for log footage or for grading later. Neither reaches RAW: a DNG is the sensor's own.
 */
enum class ToneProfile(val label: String) {
    STANDARD("STD"),
    WIDE("WIDE"),
    LOG("LOG"),
    ;

    /** Whether the camera is handed a curve, and its meter moved, at all. */
    val custom: Boolean get() = this != STANDARD
}

object ToneCurve {
    /** How much darker the camera's meter exposes under a curve of ours, in stops. */
    const val HEADROOM_STOPS = 1f

    /** How steep the log curve starts; forty puts middle grey at four tenths of the way up. */
    const val LOG_STEEPNESS = 40.0

    /** Up to here [WIDE] is the ordinary picture; above it the highlights are rolled off. */
    private const val SHOULDER_START = 0.5

    /** How much scene light the sensor's ceiling stands for, with white at one. */
    private val ceiling = 2.0.pow(HEADROOM_STOPS.toDouble())

    /** The sensor's linear signal, nought to one, as oCam Log. */
    fun logEncode(linear: Double): Double =
        ln(1.0 + LOG_STEEPNESS * linear.coerceIn(0.0, 1.0)) / ln(1.0 + LOG_STEEPNESS)

    /** oCam Log back to the sensor's linear signal; times the ceiling, it is scene light. */
    fun logDecode(encoded: Double): Double =
        ((1.0 + LOG_STEEPNESS).pow(encoded.coerceIn(0.0, 1.0)) - 1.0) / LOG_STEEPNESS

    /** The sensor's linear signal as an ordinary sRGB picture, the stop above white rolled off. */
    fun wideEncode(linear: Double): Double {
        val scene = linear.coerceIn(0.0, 1.0) * ceiling
        val room = 1.0 - SHOULDER_START
        val shown = if (scene <= SHOULDER_START) {
            scene
        } else {
            val reach = 1.0 - exp(-(ceiling - SHOULDER_START) / room)
            SHOULDER_START + room * (1.0 - exp(-(scene - SHOULDER_START) / room)) / reach
        }
        return srgb(shown)
    }

    private fun srgb(linear: Double): Double =
        if (linear <= 0.0031308) 12.92 * linear else 1.055 * linear.pow(1.0 / 2.4) - 0.055

    /**
     * [profile] as the camera wants a curve: pairs of in and out, rising, from nought to one. The
     * points sit closer together in the shadows, where both curves bend the most. Null for the
     * phone's own curve.
     */
    fun points(profile: ToneProfile, count: Int): FloatArray? {
        val encode: (Double) -> Double = when (profile) {
            ToneProfile.STANDARD -> return null
            ToneProfile.WIDE -> ::wideEncode
            ToneProfile.LOG -> ::logEncode
        }
        val used = count.coerceIn(2, MAX_POINTS)
        val curve = FloatArray(used * 2)
        for (i in 0 until used) {
            val at = (i.toDouble() / (used - 1)).pow(2.0)
            curve[i * 2] = at.toFloat()
            curve[i * 2 + 1] = encode(at).coerceIn(0.0, 1.0).toFloat()
        }
        return curve
    }

    /**
     * The meter's compensation for [HEADROOM_STOPS], in the camera's own steps of [stepEv] stops,
     * kept within what it allows.
     */
    fun compensationSteps(stepEv: Float, lowest: Int, highest: Int): Int {
        if (stepEv <= 0f) return 0
        return (-HEADROOM_STOPS / stepEv).roundToInt().coerceIn(lowest, highest)
    }

    /** More than this buys nothing a JPEG's 256 levels could show. */
    private const val MAX_POINTS = 64
}
