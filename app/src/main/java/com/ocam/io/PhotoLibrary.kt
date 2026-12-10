package com.ocam.io

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val TAG = "PhotoLibrary"

/** What a file's EXIF says about how it was taken, as far as it says anything. */
class PhotoDetails(
    val iso: Int?,
    val exposureNs: Long?,
    val aperture: Float?,
    val description: String?,
)

/**
 * Reads back what [PhotoStore] wrote. Android shows an app its own files without any permission, so
 * none is asked for. That also sets the limit: after a reinstall the older files belong to nobody
 * this app can prove it is, and only a file browser can still see them.
 */
object PhotoLibrary {

    val collection: Uri
        get() = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    val videoCollection: Uri
        get() = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    fun uri(row: PhotoRow): Uri =
        ContentUris.withAppendedId(if (row.isVideo) videoCollection else collection, row.id)

    /** Every shot in the album that this app can see, newest first. */
    fun shots(context: Context): List<ReviewShot> {
        val rows = ArrayList<PhotoRow>()
        // The column names are the same in both collections; pictures and clips share the album.
        for (source in listOf(collection, videoCollection)) {
            runCatching {
                context.contentResolver.query(
                    source,
                    arrayOf(
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.MIME_TYPE,
                        MediaStore.MediaColumns.DATE_ADDED,
                    ),
                    "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
                    arrayOf("${Environment.DIRECTORY_PICTURES}/oCam/%"),
                    null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        rows += PhotoRow(
                            cursor.getLong(0),
                            cursor.getString(1).orEmpty(),
                            cursor.getString(2).orEmpty(),
                            cursor.getLong(3),
                        )
                    }
                }
            }.onFailure { Log.w(TAG, "Cannot list $source", it) }
        }
        rows.sortWith(compareByDescending<PhotoRow> { it.added }.thenByDescending { it.id })
        return groupShots(rows)
    }

    fun thumbnail(context: Context, row: PhotoRow, side: Int): Bitmap? =
        runCatching { context.contentResolver.loadThumbnail(uri(row), Size(side, side), null) }
            .onFailure { Log.w(TAG, "No thumbnail for ${row.name}", it) }
            .getOrNull()

    /**
     * The picture to look at, turned the way its EXIF says, in pixels that can be read back. Not
     * necessarily all of them: a texture has limits, and a panorama would pass them. A DNG the
     * platform cannot develop falls back on the preview inside it.
     */
    fun picture(context: Context, row: PhotoRow, longSide: Int, maxPixels: Long): Bitmap? {
        val decoded = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri(row))) { decoder, info, _ ->
                val width = info.size.width
                val height = info.size.height
                val scale = min(
                    1f,
                    min(
                        longSide.toFloat() / max(width, height),
                        sqrt(maxPixels.toFloat() / (width.toLong() * height)),
                    ),
                )
                if (scale < 1f) {
                    decoder.setTargetSize(
                        (width * scale).roundToInt().coerceAtLeast(1),
                        (height * scale).roundToInt().coerceAtLeast(1),
                    )
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot decode ${row.name}", e)
            null
        }
        return decoded?.let { upright(context, row, it) } ?: thumbnail(context, row, longSide / 2)
    }

    /**
     * A JPEG or HEIC comes out of the decoder already turned; a DNG does not - the raw decoder
     * hands back the sensor's frame and leaves the orientation in the file unread. A sensor's
     * frame is wider than it is tall, so one that is already tall has been turned after all.
     */
    private fun upright(context: Context, row: PhotoRow, decoded: Bitmap): Bitmap {
        if (!row.name.endsWith(".dng", ignoreCase = true)) return decoded
        val degrees = runCatching {
            context.contentResolver.openInputStream(uri(row))?.use { ExifInterface(it).rotationDegrees }
        }.getOrNull() ?: 0
        val quarter = degrees == 90 || degrees == 270
        if (degrees == 0 || (quarter && decoded.height > decoded.width)) return decoded
        return try {
            val turn = Matrix().apply { postRotate(degrees.toFloat()) }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, turn, true)
                .also { if (it !== decoded) decoded.recycle() }
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "No room to turn ${row.name}", e)
            decoded
        }
    }

    fun details(context: Context, row: PhotoRow): PhotoDetails? = runCatching {
        context.contentResolver.openInputStream(uri(row))?.use { stream ->
            val exif = ExifInterface(stream)
            PhotoDetails(
                iso = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0).takeIf { it > 0 },
                exposureNs = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
                    .takeIf { it > 0.0 }?.let { (it * 1_000_000_000.0).toLong() },
                aperture = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
                    .takeIf { it > 0.0 }?.toFloat(),
                description = exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION),
            )
        }
    }.onFailure { Log.w(TAG, "Cannot read the EXIF of ${row.name}", it) }.getOrNull()

    /**
     * Deletes every file of the shot, for good: there is no bin to get it back from.
     *
     * @return how many files of it are gone.
     */
    fun delete(context: Context, shot: ReviewShot): Int = shot.rows.sumOf { row ->
        runCatching { context.contentResolver.delete(uri(row), null, null) }
            .onFailure { Log.e(TAG, "Cannot delete ${row.name}", it) }
            .getOrDefault(0)
    }
}
