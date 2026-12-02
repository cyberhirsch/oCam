package com.ocam.edit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import com.ocam.io.PhotoLibrary
import com.ocam.io.PhotoRow
import com.ocam.io.PhotoStore
import com.ocam.lut.CubeLut
import com.ocam.lut.applyTo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private const val TAG = "EditRenderer"

/** The most of a picture an edit is made from. Two bitmaps of it have to fit in memory at once. */
private const val EXPORT_LONG_SIDE = 8192
private val EXPORT_PIXELS = longArrayOf(24_000_000L, 12_000_000L, 6_000_000L)

/** Turns a [PhotoEdit] into pixels: the same code draws the preview and the file. */
object EditRenderer {

    /** The frame once turned: a quarter turn swaps its sides. */
    fun frameWidth(source: Bitmap, edit: PhotoEdit): Int =
        if (edit.turns % 2 != 0) source.height else source.width

    fun frameHeight(source: Bitmap, edit: PhotoEdit): Int =
        if (edit.turns % 2 != 0) source.width else source.height

    /**
     * @param cropped whether to cut the crop out. The crop screen wants the whole frame, to draw
     *   the crop on.
     */
    fun render(source: Bitmap, edit: PhotoEdit, cropped: Boolean): Bitmap {
        val frameWidth = frameWidth(source, edit).toFloat()
        val frameHeight = frameHeight(source, edit).toFloat()
        val crop = if (cropped) edit.crop else CropRect.FULL
        val out = Bitmap.createBitmap(
            (crop.width * frameWidth).roundToInt().coerceAtLeast(1),
            (crop.height * frameHeight).roundToInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        val zoom = straightenZoom(frameWidth, frameHeight, edit.straighten)
        val matrix = Matrix().apply {
            postTranslate(-source.width / 2f, -source.height / 2f)
            postRotate(edit.turns * 90f + edit.straighten)
            postScale(zoom, zoom)
            postTranslate(frameWidth / 2f - crop.left * frameWidth, frameHeight / 2f - crop.top * frameHeight)
        }
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(colorMatrix(edit))
        }
        Canvas(out).drawBitmap(source, matrix, paint)

        if (edit.changesTone) {
            // A strip at a time: a second copy of a large picture as numbers would not fit.
            val curve = toneCurve(edit.highlights, edit.shadows)
            val rows = 64
            val strip = IntArray(out.width * rows)
            var y = 0
            while (y < out.height) {
                val count = minOf(rows, out.height - y)
                out.getPixels(strip, 0, out.width, 0, y, out.width, count)
                applyCurve(strip, curve)
                out.setPixels(strip, 0, out.width, 0, y, out.width, count)
                y += count
            }
        }
        return out
    }

    /**
     * Makes the edit for real and writes it beside the original, which is not touched.
     *
     * @return the name of the new file, or null if it could not be made.
     */
    fun saveCopy(context: Context, row: PhotoRow, baseName: String, edit: PhotoEdit): String? =
        saveChanged(context, row, baseName, "edit") { render(it, edit, cropped = true) }

    /** The picture through a look, written beside the original like any other edit. */
    fun saveGraded(context: Context, row: PhotoRow, baseName: String, look: CubeLut): String? =
        saveChanged(context, row, baseName, "lut") { source ->
            val out = source.copy(Bitmap.Config.ARGB_8888, true)
            val rows = 64
            val strip = IntArray(out.width * rows)
            var y = 0
            while (y < out.height) {
                val count = minOf(rows, out.height - y)
                out.getPixels(strip, 0, out.width, 0, y, out.width, count)
                // The last strip is shorter; what lies past it in the array is left over and unread.
                look.applyTo(strip)
                out.setPixels(strip, 0, out.width, 0, y, out.width, count)
                y += count
            }
            out
        }

    private fun saveChanged(
        context: Context,
        row: PhotoRow,
        baseName: String,
        kind: String,
        change: (Bitmap) -> Bitmap,
    ): String? {
        for (pixels in EXPORT_PIXELS) {
            var source: Bitmap? = null
            var result: Bitmap? = null
            try {
                source = PhotoLibrary.picture(context, row, EXPORT_LONG_SIDE, pixels) ?: return null
                result = change(source)
                source.recycle()
                source = null
                val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
                return PhotoStore.saveEdited(context, result, "${baseName}_${kind}_$stamp", PhotoLibrary.uri(row))
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "No room to edit ${row.name} at $pixels pixels")
            } catch (e: Exception) {
                Log.e(TAG, "Cannot save the edit of ${row.name}", e)
                return null
            } finally {
                source?.recycle()
                result?.recycle()
            }
        }
        return null
    }
}
