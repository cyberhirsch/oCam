package com.ocam.sequence

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.os.SystemClock
import android.util.Log
import com.ocam.camera.Pose
import com.ocam.io.PhotoStore
import com.ocam.lut.LutPipeline
import com.ocam.lut.StillGrader
import java.io.ByteArrayOutputStream
import java.util.Locale

private const val TAG = "SequenceRun"

/** How often the picture being built is put on screen, and how big. */
private const val PICTURE_INTERVAL_MS = 250L
private const val PICTURE_LONG_SIDE = 640

/** How many frames are timed before a run sets its goal; the first of them does not count. */
private const val MEASURE_FRAMES = 4

/** A timelapse writes one frame per interval, so it can afford to wait for the encoder. */
private const val LAPSE_VIDEO_WAIT_US = 250_000L
private const val LAPSE_FRAME_RATE = 30.0

/** Matches the quality the camera's own encoder is asked for. */
internal const val MERGED_JPEG_QUALITY = 97

internal fun encodeNv21Jpeg(
    pixels: ByteArray,
    width: Int,
    height: Int,
    area: Rect = Rect(0, 0, width, height),
): ByteArray =
    ByteArrayOutputStream(pixels.size / 4).use { out ->
        val image = YuvImage(pixels, ImageFormat.NV21, width, height, null)
        check(image.compressToJpeg(area, MERGED_JPEG_QUALITY, out)) {
            "The JPEG encoder refused the frame"
        }
        out.toByteArray()
    }

/** Fixed when the shutter is pressed, like everything else a shot writes. */
class SequencePlan(
    val mode: SequenceMode,
    val baseName: String,
    val orientation: Int,
    val pose: Pose,
    val iso: Int,
    val exposureNs: Long,
    /** How much time to gather before stopping by itself, or null to run until told. */
    val targetNs: Long?,
    val video: Boolean,
    val sensorOrientation: Int,
    val mirrored: Boolean,
    /** For a timelapse: how long from one picture to the next, and how much of that gathers light. */
    val lapseIntervalNs: Long = 0L,
    val lapseBlurNs: Long = 0L,
    /**
     * Whether the run first finds out how long this phone takes over a frame, and waits to be given
     * a goal made from that, before it keeps any light.
     */
    val measures: Boolean = false,
)

/**
 * One press of the shutter in a mode that builds a picture: frames in, one picture out. Everything
 * here happens on the thread the frames arrive on, one frame at a time.
 *
 * A run that measures goes through three stretches. The first few frames are read and merged only
 * to time it, and thrown away. Then it waits, taking nothing, until it has been given its goal and
 * the first frame taken at that goal's settings has been pointed out. From there every frame counts.
 */
class SequenceRun(
    private val context: Context,
    private val width: Int,
    private val height: Int,
    private val plan: SequencePlan,
    private val film: () -> LutPipeline?,
    private val onProgress: (SequenceProgress) -> Unit,
    private val onSaved: (String) -> Unit,
    private val onProblem: (String) -> Unit,
    /** How long one frame took to read and merge here, in nanoseconds; called once. */
    private val onMeasured: (Long) -> Unit = {},
) {
    private val merger = FrameMerger.create(width, height, plan.mode)
    private val luma = ByteArray(width * height)
    private val chroma = ByteArray(width * height / 2)
    private val scratchV = ByteArray(width)
    private val scratchU = ByteArray(width)
    private var video: VideoWriter? = null
    private var videoTried = false

    @Volatile var paused = false

    private var exposedNs = 0L
    private var lastTimestamp = 0L
    private var lastVideoNs = -1L
    private var lastPictureMs = 0L
    private var picture: Bitmap? = null

    private var measuring = plan.measures
    private val costs = ArrayList<Long>()
    private var goal: RunGoal? = null
    private var pace: RunPace? = null
    /** The sensor's time for the first frame taken at the goal; earlier ones were for measuring. */
    @Volatile private var goalFromNs = if (plan.measures) Long.MAX_VALUE else 0L
    private var finishing = false
    private var videoCostNs = 0L

    private val clock = if (plan.mode.timelapse) LapseClock(plan.lapseIntervalNs, plan.lapseBlurNs) else null
    /** Pictures of the timelapse written so far, and whether one is being gathered. */
    private var lapseFrames = 0
    private var gathering = false
    private var firstTimestamp = 0L

    /** @return true when the run has gathered all it was asked to. */
    fun offer(image: Image): Boolean {
        if (measuring) {
            measure(image)
            return false
        }
        if (image.timestamp < goalFromNs) return false
        if (paused) {
            // The light stops counting, and so does the time: the next frame starts afresh.
            lastTimestamp = 0L
            pace?.rest()
            if (clock != null) {
                clock.restart()
                gathering = false
            }
            return false
        }
        if (clock != null) {
            offerLapse(image, clock)
            // Without its video a timelapse has nothing left to write, so it ends here.
            return videoTried && video == null
        }

        read(image)
        merger.add(luma, chroma)

        val timestamp = image.timestamp
        pace?.frame(timestamp)
        // With a goal, what counts is the frames merged: one that went missing gathered nothing,
        // and a long exposure makes up for it by going on a frame longer.
        exposedNs += goal?.framePeriodNs
            ?: if (lastTimestamp == 0L) plan.exposureNs else timestamp - lastTimestamp
        lastTimestamp = timestamp

        writeVideoFrame()
        val now = SystemClock.uptimeMillis()
        if (now - lastPictureMs >= PICTURE_INTERVAL_MS) {
            lastPictureMs = now
            picture = makePicture()
            publish()
        }
        return plan.targetNs?.let { exposedNs >= it } ?: false
    }

    /**
     * Time what a frame costs this phone, on frames that are then thrown away. The first is left
     * out: it pays for memory being touched for the first time, which no later frame does.
     */
    private fun measure(image: Image) {
        val started = System.nanoTime()
        read(image)
        merger.add(luma, chroma)
        costs += System.nanoTime() - started
        if (costs.size < MEASURE_FRAMES) return
        // The picture for the screen is made every few frames, so half of one is each frame's share.
        val pictureStarted = System.nanoTime()
        merger.thumbnail(PICTURE_LONG_SIDE)
        val picture = System.nanoTime() - pictureStarted
        val merge = costs.drop(1).sorted().let { it[it.size / 2] }
        merger.reset()
        measuring = false
        onMeasured(merge + picture / 2)
    }

    /** The goal has been decided and the camera asked for it. */
    fun begin(goal: RunGoal) {
        this.goal = goal
        pace = RunPace(goal.framePeriodNs)
        publish()
    }

    /** The first frame taken at the goal's settings has this time; may come from another thread. */
    fun goalFrame(timestampNs: Long) {
        if (goalFromNs == Long.MAX_VALUE) goalFromNs = timestampNs
    }

    /**
     * Every frame passes through, but only those in the first part of each interval are kept: the
     * camera runs at its own pace, and the clock picks out what belongs to each picture.
     */
    private fun offerLapse(image: Image, clock: LapseClock) {
        val timestamp = image.timestamp
        if (firstTimestamp == 0L) firstTimestamp = timestamp
        exposedNs = timestamp - firstTimestamp + plan.exposureNs
        val step = clock.frame(timestamp)
        if (step.emit) emitLapse()
        if (step.reset) {
            merger.reset()
            gathering = false
        }
        if (step.add) {
            read(image)
            merger.add(luma, chroma)
            gathering = true
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastPictureMs >= PICTURE_INTERVAL_MS) {
            lastPictureMs = now
            publish()
        }
    }

    /** The picture gathered for this interval becomes the next frame of the video. */
    private fun emitLapse() {
        if (!gathering) return
        gathering = false
        // A frame the encoder had no room for is not in the video, so it is not counted.
        if (addToVideo(LAPSE_VIDEO_WAIT_US)) lapseFrames++
        picture = makePicture()
        publish()
    }

    private fun read(image: Image) {
        val planes = image.planes
        readLuma(planes[0].buffer, planes[0].rowStride, width, height, luma)
        readChroma(
            planes[2].buffer, planes[1].buffer, planes[1].pixelStride, planes[1].rowStride,
            width, height, scratchV, scratchU, chroma,
        )
    }

    /** Write what has been built. What was gathered is kept, even if the run was cut short. */
    fun finish() {
        // Nothing is said about progress from here on: the screen has been told the run is over,
        // and one more word would have it believe a run was still going, for good.
        finishing = true
        if (clock != null) {
            finishLapse()
            return
        }
        if (merger.frames == 0) {
            video?.abandon()
            onProblem("No frames arrived, so there is nothing to save")
            return
        }
        try {
            onSaved(
                PhotoStore.saveMerged(
                    context, encode(), plan.baseName, plan.orientation, plan.pose, goal?.iso ?: plan.iso,
                    goal?.exposureNs ?: plan.exposureNs, describe(),
                )
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Cannot save the picture", t)
            onProblem("Cannot save the picture: ${t.message ?: t.javaClass.simpleName}")
        }
        try {
            video?.finish()?.let(onSaved)
        } catch (t: Throwable) {
            Log.e(TAG, "Cannot finish the video", t)
            onProblem("The build-up video could not be finished")
        }
    }

    /** A timelapse is its video. A picture half gathered still goes in: it was asked for. */
    private fun finishLapse() {
        // The video stopped and said so; what it held went with it.
        if (videoTried && video == null) return
        emitLapse()
        if (lapseFrames == 0) {
            video?.abandon()
            onProblem("No picture of the timelapse was finished")
            return
        }
        try {
            video?.finish()?.let(onSaved) ?: onProblem("The timelapse video could not be written")
        } catch (t: Throwable) {
            Log.e(TAG, "Cannot finish the timelapse", t)
            onProblem("The timelapse video could not be finished")
        }
    }

    private fun encode(): ByteArray {
        val pixels = ByteArray(width * height * 3 / 2)
        merger.writeNv21(pixels)
        val jpeg = encodeNv21Jpeg(pixels, width, height)
        return film()?.let { StillGrader.grade(jpeg, false, it) } ?: jpeg
    }

    private fun writeVideoFrame() {
        if (!plan.video || !plan.mode.buildsUp) return
        // The video is a record of the run and must not be what slows it: a frame of it is written
        // no more often than leaves three quarters of the time for the run itself.
        val step = maxOf(plan.mode.videoStepNs, videoCostNs * 4)
        if (lastVideoNs >= 0 && exposedNs - lastVideoNs < step) return
        lastVideoNs = exposedNs
        val started = System.nanoTime()
        addToVideo()
        val cost = System.nanoTime() - started
        videoCostNs = if (videoCostNs == 0L) cost else (videoCostNs * 3 + cost) / 4
    }

    /** @return whether the frame went into the video. */
    private fun addToVideo(waitUs: Long? = null): Boolean {
        return try {
            if (!videoTried) {
                videoTried = true
                video = VideoWriter(context, plan.baseName, width, height, plan.orientation)
            }
            video?.let { if (waitUs != null) it.add(merger, waitUs) else it.add(merger) } ?: false
        } catch (t: Throwable) {
            // The picture is what was asked for; the video is not worth losing it over.
            Log.e(TAG, "Cannot write the build-up video", t)
            runCatching { video?.abandon() }
            video = null
            onProblem(
                if (clock != null) {
                    "The timelapse video stopped, so the timelapse has ended"
                } else {
                    "The build-up video stopped; the picture is still being built"
                }
            )
            false
        }
    }

    private fun makePicture(): Bitmap {
        val small = merger.thumbnail(PICTURE_LONG_SIDE)
        val bitmap = Bitmap.createBitmap(small.width, small.height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(small.argb, 0, small.width, 0, 0, small.width, small.height)
        return film()?.grade(bitmap) ?: bitmap
    }

    fun publish() {
        if (finishing) return
        onProgress(
            SequenceProgress(
                mode = plan.mode,
                frames = merger.frames,
                exposedNs = exposedNs,
                targetNs = plan.targetNs,
                paused = paused,
                picture = picture,
                sensorOrientation = plan.sensorOrientation,
                mirrored = plan.mirrored,
                note = if (clock != null) {
                    String.format(
                        Locale.US, "%d frames · %.1f s of video",
                        lapseFrames, lapseFrames / LAPSE_FRAME_RATE,
                    )
                } else if (plan.measures && goal == null) {
                    "finding what the phone keeps up with"
                } else {
                    null
                },
                goal = goal,
                behind = pace?.let(::paceText),
            )
        )
    }

    private fun describe(): String = String.format(
        Locale.US, "oCam %s: %d frames over %.1f s",
        plan.mode.label, merger.frames, exposedNs / 1_000_000_000.0,
    )
}
