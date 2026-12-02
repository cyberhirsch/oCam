package com.ocam.lut

import kotlin.math.roundToInt

/**
 * A cube applied to pixels here rather than on the GPU: review and the editor have no camera
 * pipeline running, and a still is small enough to do by hand. Each colour is looked up between
 * the eight entries round it, which is what the GPU's linear filtering does.
 */
fun CubeLut.applyTo(pixels: IntArray) {
    val n = size
    val last = n - 1
    // Where each of the 256 levels falls on the grid: the entry below it, and how far past it.
    val below = IntArray(256)
    val past = FloatArray(256)
    for (level in 0..255) {
        val at = level / 255f * last
        val low = at.toInt().coerceAtMost(last - 1).coerceAtLeast(0)
        below[level] = low
        past[level] = at - low
    }
    val stepG = n * 3
    val stepB = n * n * 3
    val v = values
    for (i in pixels.indices) {
        val p = pixels[i]
        val r = p shr 16 and 0xFF
        val g = p shr 8 and 0xFF
        val b = p and 0xFF
        val fr = past[r]
        val fg = past[g]
        val fb = past[b]
        val base = below[r] * 3 + below[g] * stepG + below[b] * stepB
        var out = p and 0xFF000000.toInt()
        for (channel in 0 until 3) {
            val o = base + channel
            val c00 = v[o] + (v[o + 3] - v[o]) * fr
            val c10 = v[o + stepG] + (v[o + stepG + 3] - v[o + stepG]) * fr
            val c01 = v[o + stepB] + (v[o + stepB + 3] - v[o + stepB]) * fr
            val c11 = v[o + stepB + stepG] + (v[o + stepB + stepG + 3] - v[o + stepB + stepG]) * fr
            val c0 = c00 + (c10 - c00) * fg
            val c1 = c01 + (c11 - c01) * fg
            val value = ((c0 + (c1 - c0) * fb) * 255f).roundToInt().coerceIn(0, 255)
            out = out or (value shl (16 - 8 * channel))
        }
        pixels[i] = out
    }
}

/**
 * A cube out of the small picture LUTr publishes of each look: every entry is one pixel, read
 * left to right and top to bottom, red varying fastest. Eight bits an entry, so it is for looking
 * at, not for the file.
 *
 * @param argb the picture's pixels, row after row, at least [size]^3 of them.
 */
fun cubeFromAtlas(name: String, size: Int, argb: IntArray): CubeLut {
    val count = size * size * size
    require(size >= 2 && argb.size >= count) { "$name is not a picture of a ${size}³ cube" }
    val values = FloatArray(count * 3)
    for (i in 0 until count) {
        val p = argb[i]
        values[i * 3] = (p shr 16 and 0xFF) / 255f
        values[i * 3 + 1] = (p shr 8 and 0xFF) / 255f
        values[i * 3 + 2] = (p and 0xFF) / 255f
    }
    return CubeLut(name, size, values)
}

/** A cube that changes nothing, for tests and for measuring others against. */
fun identityCube(size: Int): CubeLut {
    val values = FloatArray(size * size * size * 3)
    var i = 0
    for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
        values[i++] = r / (size - 1f)
        values[i++] = g / (size - 1f)
        values[i++] = b / (size - 1f)
    }
    return CubeLut("identity", size, values)
}
