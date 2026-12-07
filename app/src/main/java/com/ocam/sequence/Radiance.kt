package com.ocam.sequence

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/*
 * From the camera's pictures back to light.
 *
 * What a camera hands over as YUV is made for a screen: the light at each point has been through a
 * tone curve and is stored in eight bits. An HDRI holds the light itself, so the curve has to be
 * undone. The curve assumed here is sRGB's, which is the one the frames of a sphere are asked for
 * (see CameraController), and close to what a camera uses when it cannot be asked.
 *
 * What comes out is linear and relative. One is the light that just reached white at the exposure
 * the sphere was set to; twice the light is two, whatever the exposure it was read from. It is not
 * calibrated: nothing here knows the lens's true aperture or the sensor's response in candelas, the
 * colours are the camera's white balanced sRGB and not measured ones, and a camera that keeps its own
 * contrast curve or brightens shadows frame by frame bends the result by as much as it does that.
 * It is good for lighting a scene and for reflections, and not for measuring one.
 */

fun srgbToLinear(encoded: Float): Float =
    if (encoded <= 0.04045f) encoded / 12.92f else ((encoded + 0.055f) / 1.055f).pow(2.4f)

fun linearToSrgb(linear: Float): Float =
    if (linear <= 0.0031308f) linear * 12.92f else 1.055f * linear.pow(1f / 2.4f) - 0.055f

/** [srgbToLinear] for each of the values a byte can hold. */
internal val LINEAR_OF_BYTE = FloatArray(256) { srgbToLinear(it / 255f) }

/** A value at or past this, of 255, has run into the top and says only that there was at least that much light. */
private const val CLIPPED = 250

/** Something this dark is mostly noise; it counts, but only just. */
private const val LEAST_TRUST = 0.02f

/**
 * A bracket as light: every frame's reading of a point, divided by how long it gathered, averaged
 * with the most weight where a frame is neither near black nor near white and with more for the
 * frames that gathered longer, whose noise is smaller. After Debevec and Malik, without their
 * recovery of the curve, which is taken as known.
 *
 * A point that ran into the top in every frame is given what the shortest one read, which is the
 * most that can be said about it: the sun comes out too dark, and a wider bracket is the cure.
 *
 * @param out red, green and blue for each point, [width] x [height] x 3.
 */
fun mergeRadiance(frames: List<BracketFrame>, width: Int, height: Int, out: FloatArray) {
    require(frames.isNotEmpty()) { "Nothing to merge" }
    val shortest = frames.minByOrNull { it.relativeExposure } ?: frames[0]
    inBands(height) { from, to ->
        for (row in from until to) {
            val chromaRow = row / 2 * width
            for (column in 0 until width) {
                val at = row * width + column
                val chroma = chromaRow + column / 2 * 2
                var red = 0f
                var green = 0f
                var blue = 0f
                var total = 0f
                for (frame in frames) {
                    val argb = yuvToArgb(
                        frame.luma[at].toInt() and 0xFF,
                        frame.chroma[chroma + 1].toInt() and 0xFF,
                        frame.chroma[chroma].toInt() and 0xFF,
                    )
                    val r = argb shr 16 and 0xFF
                    val g = argb shr 8 and 0xFF
                    val b = argb and 0xFF
                    val top = max(r, max(g, b))
                    if (top >= CLIPPED) continue
                    val level = top / 255f
                    val trust = max(LEAST_TRUST, min(level, 1f - level) * 2f) * frame.relativeExposure
                    val share = trust / frame.relativeExposure
                    red += LINEAR_OF_BYTE[r] * share
                    green += LINEAR_OF_BYTE[g] * share
                    blue += LINEAR_OF_BYTE[b] * share
                    total += trust
                }
                if (total > 0f) {
                    out[at * 3] = red / total
                    out[at * 3 + 1] = green / total
                    out[at * 3 + 2] = blue / total
                } else {
                    val argb = yuvToArgb(
                        shortest.luma[at].toInt() and 0xFF,
                        shortest.chroma[chroma + 1].toInt() and 0xFF,
                        shortest.chroma[chroma].toInt() and 0xFF,
                    )
                    out[at * 3] = LINEAR_OF_BYTE[argb shr 16 and 0xFF] / shortest.relativeExposure
                    out[at * 3 + 1] = LINEAR_OF_BYTE[argb shr 8 and 0xFF] / shortest.relativeExposure
                    out[at * 3 + 2] = LINEAR_OF_BYTE[argb and 0xFF] / shortest.relativeExposure
                }
            }
        }
    }
}

/** How bright a colour is to the eye, by Rec. 709's weights, which are sRGB's. */
fun luminance(red: Float, green: Float, blue: Float): Float = 0.2126f * red + 0.7152f * green + 0.0722f * blue

/**
 * How to show light on a screen that has no room for it: the whole is scaled so that its typical
 * brightness sits at middle grey, and then squeezed by Reinhard's curve, which leaves the dark end
 * alone and brings whatever is brightest to white.
 *
 * @param key the geometric mean of the luminances to be shown, and [brightest] the most of them.
 */
class ToneCurve(key: Float, brightest: Float) {
    private val scale = MIDDLE_GREY / max(key, 1e-6f)
    private val white = max(1f, brightest * scale)

    /** A colour of light in, a colour for a screen out, each channel from nought to one in [out]. */
    fun map(red: Float, green: Float, blue: Float, out: FloatArray) {
        val light = luminance(red, green, blue) * scale
        if (light <= 0f) {
            out[0] = 0f
            out[1] = 0f
            out[2] = 0f
            return
        }
        val shown = light * (1f + light / (white * white)) / (1f + light)
        val gain = shown / light * scale
        out[0] = linearToSrgb((red * gain).coerceIn(0f, 1f))
        out[1] = linearToSrgb((green * gain).coerceIn(0f, 1f))
        out[2] = linearToSrgb((blue * gain).coerceIn(0f, 1f))
    }

    companion object {
        const val MIDDLE_GREY = 0.18f

        /** The curve for light given as red, green and blue in turn; points with none are left out. */
        fun over(rgb: FloatArray): ToneCurve {
            var logs = 0.0
            var count = 0
            var brightest = 0f
            for (at in 0 until rgb.size / 3) {
                val light = luminance(rgb[at * 3], rgb[at * 3 + 1], rgb[at * 3 + 2])
                if (light <= 0f) continue
                logs += ln(light.toDouble() + 1e-6)
                count++
                brightest = max(brightest, light)
            }
            val key = if (count == 0) MIDDLE_GREY else exp(logs / count).toFloat()
            return ToneCurve(key, brightest)
        }
    }
}

/** JFIF's full range conversion the other way: a colour for a screen as luma, U and V. */
fun rgbToYuv(red: Int, green: Int, blue: Int, out: IntArray) {
    out[0] = ((19595 * red + 38470 * green + 7471 * blue + 32768) shr 16).coerceIn(0, 255)
    out[1] = (((-11059 * red - 21709 * green + 32768 * blue + 32768) shr 16) + 128).coerceIn(0, 255)
    out[2] = (((32768 * red - 27439 * green - 5329 * blue + 32768) shr 16) + 128).coerceIn(0, 255)
}

/**
 * NV21 made [factor] times smaller each way, every point the average of the ones it stands for. The
 * size that comes out is [shrunkSide] of each side, so that chroma still has whole blocks.
 */
fun shrinkNv21(
    y: ByteArray,
    vu: ByteArray,
    width: Int,
    height: Int,
    factor: Int,
    outY: ByteArray,
    outVu: ByteArray,
) {
    val outWidth = shrunkSide(width, factor)
    val outHeight = shrunkSide(height, factor)
    val area = factor * factor
    inBands(outHeight) { from, to ->
        for (row in from until to) {
            for (column in 0 until outWidth) {
                var sum = 0
                for (down in 0 until factor) {
                    val base = (row * factor + down) * width + column * factor
                    for (across in 0 until factor) sum += y[base + across].toInt() and 0xFF
                }
                outY[row * outWidth + column] = ((sum + area / 2) / area).toByte()
            }
        }
    }
    for (row in 0 until outHeight / 2) {
        for (column in 0 until outWidth / 2) {
            var first = 0
            var second = 0
            for (down in 0 until factor) {
                val base = (row * factor + down) * width + column * factor * 2
                for (across in 0 until factor) {
                    first += vu[base + across * 2].toInt() and 0xFF
                    second += vu[base + across * 2 + 1].toInt() and 0xFF
                }
            }
            val target = row * outWidth + column * 2
            outVu[target] = ((first + area / 2) / area).toByte()
            outVu[target + 1] = ((second + area / 2) / area).toByte()
        }
    }
}

/** A side of a frame after [shrinkNv21], which is even so that chroma divides. */
fun shrunkSide(side: Int, factor: Int): Int = side / factor and 1.inv()
