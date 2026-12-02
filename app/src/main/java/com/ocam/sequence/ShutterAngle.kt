package com.ocam.sequence

import java.util.Locale

/**
 * A shutter as film cameras count it: how much of each frame's turn the gate stands open, in
 * degrees. Half the turn, 180°, is the motion blur a moving picture is expected to have, and
 * unlike a time it stays right when the frame rate changes.
 */
val SHUTTER_ANGLES = listOf(11.25f, 22.5f, 45f, 90f, 144f, 172.8f, 180f, 270f, 360f)

/** The frame rates video is offered at, where the lens keeps up. */
val VIDEO_RATES = listOf(24, 25, 30, 50, 60)

/** How long one frame lasts. */
fun framePeriodNs(fps: Int): Long = 1_000_000_000L / fps.coerceAtLeast(1)

/** The time the gate is open for, out of a turn that lasts [periodNs]. */
fun angleExposureNs(angle: Float, periodNs: Long): Long =
    (periodNs * (angle / 360.0)).toLong().coerceIn(1L, periodNs.coerceAtLeast(1L))

/** The other way round: what angle a time is, in a turn that lasts [periodNs]. */
fun exposureAngle(exposureNs: Long, periodNs: Long): Float =
    if (periodNs <= 0L) 0f else (exposureNs * 360.0 / periodNs).toFloat().coerceIn(0f, 360f)

/** "180°", "172.8°", "11.25°": no more decimals than the angle has. */
fun formatAngle(angle: Float): String =
    String.format(Locale.US, "%.2f", angle).trimEnd('0').trimEnd('.') + "°"
