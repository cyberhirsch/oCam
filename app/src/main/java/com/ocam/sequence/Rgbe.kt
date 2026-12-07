package com.ocam.sequence

import java.io.OutputStream
import kotlin.math.max

/**
 * Radiance's picture format, the .hdr that Blender, Unreal and every other renderer take for an
 * HDRI. A pixel is four bytes: red, green and blue as mantissas, and one exponent of two shared
 * between them, which holds any brightness a scene has to within a percent. Rows are written top to
 * bottom, each channel of a row run-length encoded by itself, as Greg Ward's own writer does it.
 */
object Rgbe {

    /** Rows this narrow or this wide cannot be run-length encoded, by the format's own rule. */
    private const val LEAST_RUN_WIDTH = 8
    private const val MOST_RUN_WIDTH = 32767

    /** A run shorter than this costs more to say than the bytes it stands for. */
    private const val LEAST_RUN = 4

    /** The four bytes for a colour of light, into [out] from [at]. */
    fun encode(red: Float, green: Float, blue: Float, out: ByteArray, at: Int) {
        val most = max(red, max(green, blue))
        if (!(most > 1e-32f)) {
            out.fill(0, at, at + 4)
            return
        }
        // most = mantissa x 2^exponent with the mantissa from a half up to one, so the largest
        // channel lands between 128 and 255 and the others below it.
        val exponent = Math.getExponent(most) + 1
        val scale = Math.scalb(256f, -exponent)
        out[at] = (red * scale).toInt().coerceIn(0, 255).toByte()
        out[at + 1] = (green * scale).toInt().coerceIn(0, 255).toByte()
        out[at + 2] = (blue * scale).toInt().coerceIn(0, 255).toByte()
        out[at + 3] = (exponent + 128).coerceIn(1, 255).toByte()
    }

    /** The colour four bytes stand for: the middle of what each mantissa covers. */
    fun decode(bytes: ByteArray, at: Int, out: FloatArray, to: Int) {
        val exponent = bytes[at + 3].toInt() and 0xFF
        if (exponent == 0) {
            out[to] = 0f
            out[to + 1] = 0f
            out[to + 2] = 0f
            return
        }
        val scale = Math.scalb(1f, exponent - 128 - 8)
        out[to] = ((bytes[at].toInt() and 0xFF) + 0.5f) * scale
        out[to + 1] = ((bytes[at + 1].toInt() and 0xFF) + 0.5f) * scale
        out[to + 2] = ((bytes[at + 2].toInt() and 0xFF) + 0.5f) * scale
    }

    /** What a file starts with. The rows follow, top first, each by [writeRow]. */
    fun header(width: Int, height: Int): ByteArray =
        "#?RADIANCE\nSOFTWARE=oCam\nFORMAT=32-bit_rle_rgbe\n\n-Y $height +X $width\n".toByteArray(Charsets.US_ASCII)

    /**
     * One row of the picture.
     *
     * @param pixels four bytes a pixel as [encode] writes them, [width] of them.
     * @param scratch room to work in, at least [width] x 2 + 2 bytes.
     */
    fun writeRow(pixels: ByteArray, width: Int, out: OutputStream, scratch: ByteArray) {
        if (width < LEAST_RUN_WIDTH || width > MOST_RUN_WIDTH) {
            out.write(pixels, 0, width * 4)
            return
        }
        out.write(2)
        out.write(2)
        out.write(width shr 8)
        out.write(width and 0xFF)
        for (channel in 0 until 4) {
            var used = 0
            var at = 0
            while (at < width) {
                // Find where the next run worth saying starts, and how long it is.
                var runStart = at
                var runLength = 0
                while (runStart < width) {
                    val value = pixels[runStart * 4 + channel]
                    runLength = 1
                    while (runStart + runLength < width && runLength < 127 &&
                        pixels[(runStart + runLength) * 4 + channel] == value
                    ) {
                        runLength++
                    }
                    if (runLength >= LEAST_RUN) break
                    runStart += runLength
                    runLength = 0
                }
                // Everything before it goes out as it is, at most 128 bytes to a count.
                while (at < runStart) {
                    val count = minOf(128, runStart - at)
                    scratch[used++] = count.toByte()
                    for (index in 0 until count) scratch[used++] = pixels[(at + index) * 4 + channel]
                    at += count
                }
                if (runLength > 0) {
                    scratch[used++] = (128 + runLength).toByte()
                    scratch[used++] = pixels[runStart * 4 + channel]
                    at += runLength
                }
            }
            out.write(scratch, 0, used)
        }
    }
}
