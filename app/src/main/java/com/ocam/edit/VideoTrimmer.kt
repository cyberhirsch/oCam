package com.ocam.edit

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import com.ocam.io.PhotoStore
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "VideoTrimmer"

/**
 * Cuts the ends off a clip without encoding it again: the frames are copied as they are, so nothing
 * is lost and it takes seconds. The price is that a copy can only begin on a frame that stands by
 * itself, so the start lands on the nearest such frame at or before the one asked for.
 */
object VideoTrimmer {

    /** @return the name of the new file, or null if it could not be made. */
    fun saveCopy(context: Context, source: Uri, baseName: String, startMs: Long, endMs: Long): String? {
        val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val name = "${baseName}_trim_$stamp.mp4"
        val file = try {
            PhotoStore.newVideo(context, name)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot create $name", e)
            return null
        }
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            extractor.setDataSource(context, source, null)
            muxer = MediaMuxer(file.descriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation(context, source))

            // Track in the source to track in the copy.
            val tracks = HashMap<Int, Int>()
            var largest = 1 shl 20
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                tracks[index] = muxer.addTrack(format)
                extractor.selectTrack(index)
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    largest = maxOf(largest, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                }
            }
            if (tracks.isEmpty()) throw IllegalStateException("Nothing in it to copy")

            muxer.start()
            started = true
            extractor.seekTo(startMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val endUs = endMs * 1000L
            val buffer = ByteBuffer.allocate(largest)
            val info = MediaCodec.BufferInfo()
            val finished = HashSet<Int>()
            var firstUs = -1L
            var written = 0
            while (finished.size < tracks.size) {
                val track = extractor.sampleTrackIndex
                if (track < 0) break
                val time = extractor.sampleTime
                val out = tracks[track]
                if (out == null || track in finished) {
                    extractor.advance()
                    continue
                }
                if (time > endUs) {
                    finished += track
                    extractor.advance()
                    continue
                }
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                if (firstUs < 0) firstUs = time
                info.set(
                    0,
                    size,
                    (time - firstUs).coerceAtLeast(0L),
                    if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    },
                )
                muxer.writeSampleData(out, buffer, info)
                written++
                extractor.advance()
            }
            if (written == 0) throw IllegalStateException("No frames between $startMs and $endMs ms")

            muxer.stop()
            started = false
            muxer.release()
            muxer = null
            file.commit()
            return name
        } catch (e: Exception) {
            Log.e(TAG, "Cannot trim into $name", e)
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            file.discard()
            return null
        } finally {
            extractor.release()
        }
    }

    /** Which way up the clip is to be shown: the copy has to say the same. */
    private fun rotation(context: Context, source: Uri): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, source)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }
}
