package com.ocam.ui

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A patch that differs from the frame by more than this, on average, is not the patch any more. */
private const val LOST = 30

/** A match this close is taken as what the patch looks like now. */
private const val FRESH = 12

/** A patch with less contrast than this looks like everything round it, and cannot be followed. */
private const val FLAT_RANGE = 20

/**
 * Follows the patch of the picture that was tapped from one small copy of the frame to the next.
 *
 * It keeps what the patch looked like and searches round where it last was for the place that
 * looks most like it. That is enough to hold a point while the camera pans or the subject drifts;
 * it does not know what the thing is, so something passing in front, or a move of more than about
 * a seventh of the frame between two copies, loses it. When it is lost it stays where it was.
 */
class PointTracker {
    private var id = -1
    private var template = IntArray(0)
    private var half = 0
    private var frameWidth = 0
    private var frameHeight = 0
    private var x = 0
    private var y = 0
    private var flat = false
    private var pixels = IntArray(0)

    /** @return where the patch has moved to, 0..1 from the top left, or null if it has not moved. */
    fun follow(bitmap: Bitmap, tapId: Int, seed: Pair<Float, Float>): Pair<Float, Float>? {
        val width = bitmap.width
        val height = bitmap.height
        if (pixels.size != width * height) pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        for (index in pixels.indices) {
            val pixel = pixels[index]
            pixels[index] = (((pixel shr 16) and 255) * 77 + ((pixel shr 8) and 255) * 150 +
                (pixel and 255) * 29) shr 8
        }
        return follow(pixels, width, height, tapId, seed)
    }

    /** As above, on brightness values 0..255 in rows. A new [tapId] starts again from [seed]. */
    fun follow(luma: IntArray, width: Int, height: Int, tapId: Int, seed: Pair<Float, Float>): Pair<Float, Float>? {
        val wanted = (min(width, height) / 14).coerceAtLeast(3)
        if (width < wanted * 4 || height < wanted * 4) return null
        if (tapId != id || width != frameWidth || height != frameHeight) {
            id = tapId
            frameWidth = width
            frameHeight = height
            half = wanted
            x = (seed.first * width).toInt().coerceIn(half, width - 1 - half)
            y = (seed.second * height).toInt().coerceIn(half, height - 1 - half)
            cut(luma)
            return null
        }
        if (flat) return null

        val side = 2 * half + 1
        val reach = half * 2
        var bestScore = Long.MAX_VALUE
        var bestSad = Long.MAX_VALUE
        var bestX = x
        var bestY = y
        for (cy in max(half, y - reach)..min(height - 1 - half, y + reach)) {
            for (cx in max(half, x - reach)..min(width - 1 - half, x + reach)) {
                // Staying put wins a tie, or a patch on an even surface would wander.
                val penalty = (abs(cx - x) + abs(cy - y)).toLong() * side
                var sad = 0L
                var at = 0
                var row = 0
                while (row < side && sad + penalty < bestScore) {
                    val start = (cy - half + row) * width + cx - half
                    for (column in 0 until side) sad += abs(luma[start + column] - template[at++])
                    row++
                }
                if (row == side && sad + penalty < bestScore) {
                    bestScore = sad + penalty
                    bestSad = sad
                    bestX = cx
                    bestY = cy
                }
            }
        }
        val difference = bestSad / (side * side)
        if (difference > LOST) return null
        val moved = bestX != x || bestY != y
        x = bestX
        y = bestY
        if (difference < FRESH) cut(luma)
        return if (moved) (x + 0.5f) / width to (y + 0.5f) / height else null
    }

    private fun cut(luma: IntArray) {
        val side = 2 * half + 1
        if (template.size != side * side) template = IntArray(side * side)
        var at = 0
        var darkest = 255
        var brightest = 0
        for (row in 0 until side) {
            val start = (y - half + row) * frameWidth + x - half
            for (column in 0 until side) {
                val value = luma[start + column]
                template[at++] = value
                if (value < darkest) darkest = value
                if (value > brightest) brightest = value
            }
        }
        flat = brightest - darkest < FLAT_RANGE
    }
}
