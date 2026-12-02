package com.ocam.edit

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** A ready look, laid over whatever the sliders say. */
enum class Look(val label: String) {
    NONE("NONE"),
    MONO("MONO"),
    NOIR("NOIR"),
    WARM("WARM"),
    COOL("COOL"),
    FADE("FADE"),
}

/** The part of the frame that is kept, as fractions of it. */
data class CropRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    companion object {
        val FULL = CropRect(0f, 0f, 1f, 1f)
    }
}

/**
 * Everything done to a picture, none of it done yet: the file is only read, and what is saved is a
 * new one. Each slider runs from -1 to 1 and does nothing at 0.
 */
data class PhotoEdit(
    /** Quarter turns clockwise. */
    val turns: Int = 0,
    /** Degrees to level the horizon by, on top of the turns. */
    val straighten: Float = 0f,
    /** Of the turned and levelled frame. */
    val crop: CropRect = CropRect.FULL,
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val saturation: Float = 0f,
    val warmth: Float = 0f,
    val look: Look = Look.NONE,
) {
    val changesGeometry: Boolean
        get() = turns % 4 != 0 || straighten != 0f || crop != CropRect.FULL

    val changesTone: Boolean get() = highlights != 0f || shadows != 0f

    val isIdentity: Boolean get() = this == PhotoEdit()
}

/** The light and colour sliders, so the screen can list them without knowing each by name. */
enum class Adjustment(val label: String) {
    EXPOSURE("EXPOSURE"),
    CONTRAST("CONTRAST"),
    HIGHLIGHTS("HIGHLIGHTS"),
    SHADOWS("SHADOWS"),
    SATURATION("SATURATION"),
    WARMTH("WARMTH");

    fun of(edit: PhotoEdit): Float = when (this) {
        EXPOSURE -> edit.exposure
        CONTRAST -> edit.contrast
        HIGHLIGHTS -> edit.highlights
        SHADOWS -> edit.shadows
        SATURATION -> edit.saturation
        WARMTH -> edit.warmth
    }

    fun set(edit: PhotoEdit, value: Float): PhotoEdit {
        val v = value.coerceIn(-1f, 1f)
        return when (this) {
            EXPOSURE -> edit.copy(exposure = v)
            CONTRAST -> edit.copy(contrast = v)
            HIGHLIGHTS -> edit.copy(highlights = v)
            SHADOWS -> edit.copy(shadows = v)
            SATURATION -> edit.copy(saturation = v)
            WARMTH -> edit.copy(warmth = v)
        }
    }
}

// A colour matrix as Android reads one: four rows of five, the fifth column an offset in 0..255.

private fun identity(): FloatArray = floatArrayOf(
    1f, 0f, 0f, 0f, 0f,
    0f, 1f, 0f, 0f, 0f,
    0f, 0f, 1f, 0f, 0f,
    0f, 0f, 0f, 1f, 0f,
)

/** The matrix that does [first] and then [then]. */
internal fun concat(then: FloatArray, first: FloatArray): FloatArray {
    val out = FloatArray(20)
    for (row in 0 until 4) {
        for (column in 0 until 5) {
            var sum = if (column == 4) then[row * 5 + 4] else 0f
            for (k in 0 until 4) sum += then[row * 5 + k] * first[k * 5 + column]
            out[row * 5 + column] = sum
        }
    }
    return out
}

private fun gains(red: Float, green: Float, blue: Float): FloatArray = identity().also {
    it[0] = red
    it[6] = green
    it[12] = blue
}

/** Stretch away from, or squeeze towards, middle grey. */
private fun contrastMatrix(scale: Float): FloatArray = gains(scale, scale, scale).also {
    val offset = 127.5f * (1f - scale)
    it[4] = offset
    it[9] = offset
    it[14] = offset
}

private fun saturationMatrix(amount: Float): FloatArray {
    val r = 0.2126f * (1f - amount)
    val g = 0.7152f * (1f - amount)
    val b = 0.0722f * (1f - amount)
    return floatArrayOf(
        r + amount, g, b, 0f, 0f,
        r, g + amount, b, 0f, 0f,
        r, g, b + amount, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    )
}

private fun lookMatrix(look: Look): FloatArray = when (look) {
    Look.NONE -> identity()
    Look.MONO -> saturationMatrix(0f)
    Look.NOIR -> concat(contrastMatrix(1.35f), saturationMatrix(0f))
    Look.WARM -> concat(gains(1.08f, 1.0f, 0.86f), saturationMatrix(0.85f))
    Look.COOL -> concat(gains(0.9f, 1.0f, 1.1f), saturationMatrix(0.9f))
    // Blacks lifted and the whole thing flattened, as a print left in the sun.
    Look.FADE -> concat(
        contrastMatrix(0.82f).also {
            it[4] += 14f
            it[9] += 14f
            it[14] += 14f
        },
        saturationMatrix(0.8f),
    )
}

/** Everything about colour that a matrix can say: all but highlights and shadows. */
fun colorMatrix(edit: PhotoEdit): FloatArray {
    // A full slider is one and a half stops either way.
    val gain = 2f.pow(edit.exposure * 1.5f)
    var matrix = gains(gain, gain, gain)
    matrix = concat(gains(1f + 0.18f * edit.warmth, 1f, 1f - 0.18f * edit.warmth), matrix)
    matrix = concat(contrastMatrix(1f + 0.5f * edit.contrast), matrix)
    matrix = concat(saturationMatrix(1f + edit.saturation), matrix)
    return concat(lookMatrix(edit.look), matrix)
}

/** One colour through a matrix, as the platform would do it; here so the matrices can be tested. */
fun applyMatrix(matrix: FloatArray, argb: Int): Int {
    val r = (argb shr 16 and 0xFF).toFloat()
    val g = (argb shr 8 and 0xFF).toFloat()
    val b = (argb and 0xFF).toFloat()
    fun channel(row: Int): Int =
        (matrix[row * 5] * r + matrix[row * 5 + 1] * g + matrix[row * 5 + 2] * b + matrix[row * 5 + 4])
            .roundToInt().coerceIn(0, 255)
    return (argb and 0xFF000000.toInt()) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
}

/**
 * Highlights and shadows as one curve, value in to value out. Each is a bump that is nought at both
 * ends, so black stays black and white stays white, and small enough that the curve never turns
 * back on itself.
 */
fun toneCurve(highlights: Float, shadows: Float): IntArray {
    val lift = shadows.coerceIn(-1f, 1f) * 0.9f
    val shine = highlights.coerceIn(-1f, 1f) * 0.9f
    return IntArray(256) { level ->
        val x = level / 255f
        val y = x + lift * x * (1f - x).pow(3) + shine * (1f - x) * x.pow(3)
        (y * 255f).roundToInt().coerceIn(0, 255)
    }
}

/** A curve over every pixel of a row or a picture, in place. */
fun applyCurve(pixels: IntArray, curve: IntArray) {
    for (i in pixels.indices) {
        val p = pixels[i]
        pixels[i] = (p and 0xFF000000.toInt()) or
            (curve[p shr 16 and 0xFF] shl 16) or
            (curve[p shr 8 and 0xFF] shl 8) or
            curve[p and 0xFF]
    }
}

/**
 * How much a frame must be enlarged, once turned by [degrees] about its middle, to still cover
 * itself with no empty corners.
 */
fun straightenZoom(width: Float, height: Float, degrees: Float): Float {
    if (width <= 0f || height <= 0f) return 1f
    val angle = Math.toRadians(abs(degrees).toDouble())
    return (cos(angle) + max(width / height, height / width) * sin(angle)).toFloat()
}

/**
 * The largest crop of the given shape that fits the frame, centred. [ratio] is width over height in
 * pixels, and so is [frameRatio].
 */
fun cropToRatio(ratio: Float, frameRatio: Float): CropRect {
    if (ratio <= 0f || frameRatio <= 0f) return CropRect.FULL
    return if (ratio >= frameRatio) {
        val height = frameRatio / ratio
        CropRect(0f, (1f - height) / 2f, 1f, (1f + height) / 2f)
    } else {
        val width = ratio / frameRatio
        CropRect((1f - width) / 2f, 0f, (1f + width) / 2f, 1f)
    }
}

/** Which part of the crop a finger has hold of. */
enum class CropGrip { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, MOVE }

/** The least a crop may be, as a fraction of the frame, so it cannot be dragged to nothing. */
const val SMALLEST_CROP = 0.08f

/**
 * The crop after a drag of ([dx], [dy]), both fractions of the frame. With a [ratio] (width over
 * height in pixels, nought for none) the shape is kept and the width leads.
 */
fun dragCrop(
    crop: CropRect,
    grip: CropGrip,
    dx: Float,
    dy: Float,
    ratio: Float,
    frameRatio: Float,
): CropRect {
    if (grip == CropGrip.MOVE) {
        val x = dx.coerceIn(-crop.left, 1f - crop.right)
        val y = dy.coerceIn(-crop.top, 1f - crop.bottom)
        return CropRect(crop.left + x, crop.top + y, crop.right + x, crop.bottom + y)
    }
    val left = grip == CropGrip.TOP_LEFT || grip == CropGrip.BOTTOM_LEFT
    val top = grip == CropGrip.TOP_LEFT || grip == CropGrip.TOP_RIGHT
    // The corner opposite the one held stays where it is.
    val anchorX = if (left) crop.right else crop.left
    val anchorY = if (top) crop.bottom else crop.top
    val roomX = if (left) anchorX else 1f - anchorX
    val roomY = if (top) anchorY else 1f - anchorY

    var width = (crop.width + if (left) -dx else dx).coerceIn(SMALLEST_CROP, roomX)
    var height = (crop.height + if (top) -dy else dy).coerceIn(SMALLEST_CROP, roomY)
    if (ratio > 0f && frameRatio > 0f) {
        // In fractions of the frame a shape of [ratio] is this much wider than it is tall.
        val shape = ratio / frameRatio
        height = width / shape
        if (height > roomY) {
            height = roomY
            width = height * shape
        }
        if (width > roomX) {
            width = roomX
            height = width / shape
        }
    }
    val x0 = if (left) anchorX - width else anchorX
    val y0 = if (top) anchorY - height else anchorY
    return CropRect(x0, y0, x0 + width, y0 + height)
}

/** Where a trimmed clip begins and ends, kept in order, inside the clip and at least [least] long. */
fun clampTrim(startMs: Long, endMs: Long, durationMs: Long, least: Long = 500L): Pair<Long, Long> {
    val total = durationMs.coerceAtLeast(0L)
    val gap = least.coerceAtMost(total)
    val start = startMs.coerceIn(0L, total - gap)
    val end = endMs.coerceIn(start + gap, total)
    return start to end
}
