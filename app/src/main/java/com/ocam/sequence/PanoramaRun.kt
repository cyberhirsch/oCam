package com.ocam.sequence

import android.content.Context
import android.graphics.Rect
import android.media.Image
import android.util.Log
import com.ocam.camera.Pose
import com.ocam.io.PhotoStore
import com.ocam.lut.LutPipeline
import com.ocam.lut.StillGrader
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale

private const val TAG = "PanoramaRun"

/** Fixed when the shutter is pressed, like everything else a shot writes. */
class PanoramaPlan(
    val baseName: String,
    val kind: PanoramaKind,
    /** How far to turn each frame, clockwise, to have it upright as the phone is held. */
    val turnDegrees: Int,
    val pose: Pose,
    val iso: Int,
    val exposureNs: Long,
    /** The lens's focal length, in pixels of the frames. */
    val focal: Float,
    val sensorOrientation: Int,
    /**
     * How far from the exposure set each frame at a target is, in stops: one frame at nought for a
     * cylinder, a bracket for a sphere.
     */
    val stops: List<Float>,
    /** Half of what the preview takes in along the phone's own x and y axes, as tangents. */
    val previewTanHalfX: Float,
    val previewTanHalfY: Float,
    /** Whether the camera could be asked for frames in sRGB's own curve, which is the one undone. */
    val knownCurve: Boolean,
)

/**
 * One press of the shutter in PANO. The lens is led from target to target; at each, the camera is
 * asked for a frame, or for a bracket of them, and they go to the cache. Nothing is joined until
 * the end: joining takes far longer than a frame, a phone's heap has no room for a whole turn but
 * its storage does, so nobody has to wait between targets and nothing here can run out of memory
 * until the end, where it can still try again smaller. Every call happens on the thread the frames
 * arrive on.
 *
 * A cylinder's frames are kept whole and stitched as they always were. A sphere's are kept only as
 * fine as the picture they will be laid onto, which is what lets a hundred of them fit, and each
 * bracket is turned into light and laid on by itself, so only one is ever in memory.
 */
class PanoramaRun(
    context: Context,
    private val width: Int,
    private val height: Int,
    val plan: PanoramaPlan,
    private val film: () -> LutPipeline?,
    private val onProgress: (SequenceProgress) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onSaved: (String) -> Unit,
    private val onProblem: (String) -> Unit,
) {
    /** What a look at where the phone is comes to. */
    enum class Step { WAIT, SHOOT, DONE }

    /** A target whose frames are on their way. */
    private class Shot(val target: Int, val startedMs: Long, val attitude: FloatArray) {
        val arrived = ArrayList<Long>()
        val readings = HashMap<Long, Float>()
        var failures = 0
        var arrivedAttitude: FloatArray? = null
    }

    /** A bracket in the cache: where the phone was, and each frame with how much light it let in. */
    private class Bracket(val attitude: FloatArray, val frames: List<Pair<File, Float>>)

    private val appContext = context.applicationContext
    private val parent = File(context.cacheDir, "panorama")
    private val folder = File(parent, plan.baseName)
    private val sphere = plan.kind == PanoramaKind.SPHERE
    private val luma = ByteArray(width * height)
    private val chroma = ByteArray(width * height / 2)
    private val scratchV = ByteArray(width)
    private val scratchU = ByteArray(width)

    // The frame as the stitcher wants it, upright as the phone is held.
    private val upright = plan.turnDegrees % 180 == 0
    private val uprightWidth = if (upright) width else height
    private val uprightHeight = if (upright) height else width

    // The frame as the phone's own axes have it, which is how a sphere places it.
    private val alongX = if (plan.sensorOrientation % 180 == 0) width else height
    private val alongY = if (plan.sensorOrientation % 180 == 0) height else width
    private val sidewaysIsX = (plan.turnDegrees - plan.sensorOrientation + 360) % 180 == 0

    private val guide = PanoramaGuide(
        kind = plan.kind,
        acrossDegrees = PanoramaGuide.fieldDegrees(if (sidewaysIsX) alongX else alongY, plan.focal),
        downDegrees = PanoramaGuide.fieldDegrees(if (sidewaysIsX) alongY else alongX, plan.focal),
        sidewaysIsX = sidewaysIsX,
    )

    // A sphere's frames are made smaller as they arrive: see sphereShrink.
    private val canvasWidth = if (sphere) sphereCanvasWidth(freeMemory(), plan.focal) else 0
    private val shrink = if (sphere) sphereShrink(plan.focal, canvasWidth) else 1
    private val smallWidth = shrunkSide(width, shrink)
    private val smallHeight = shrunkSide(height, shrink)
    private val smallLuma = ByteArray(if (sphere) smallWidth * smallHeight else 0)
    private val smallChroma = ByteArray(if (sphere) smallWidth * smallHeight / 2 else 0)

    private val light = (plan.iso.toDouble() * plan.exposureNs).toFloat()
    private val latest = FloatArray(9)
    private val turned = FloatArray(9)
    private val lens = FloatArray(3)
    private var shot: Shot? = null

    /** Something to say that the guide would not: it stands until [noticeUntilMs]. */
    private var notice: String? = null
    private var noticeUntilMs = 0L
    private var nowMs = 0L

    /** Twice as long as the frames at a target take to expose, and a while for them to arrive. */
    private val shotTimeoutMs = SHOT_ARRIVAL_MS +
        (plan.stops.sumOf { plan.exposureNs * Math.pow(2.0, it.toDouble()) } / 500_000.0).toLong()
    private val shots = ArrayList<PanoramaShot>()
    private val brackets = ArrayList<Bracket>()
    private var files = 0

    init {
        // What an earlier run could not clear up, if the app was killed part way through one. Not
        // anything recent: leaving the app and coming back can start a sweep while one still stitches.
        val longAgo = System.currentTimeMillis() - LEFTOVER_AGE_MS
        parent.listFiles()?.filter { it.lastModified() < longAgo }?.forEach { it.deleteRecursively() }
        folder.mkdirs()
    }

    private fun freeMemory(): Long {
        val runtime = Runtime.getRuntime()
        return runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
    }

    private fun pendingFile(timestamp: Long) = File(folder, "pending_$timestamp")

    /**
     * Take in where the phone is, as often as the preview has a frame.
     *
     * @return [Step.SHOOT] when the camera should be asked for this target's frames now, which it
     *   is told once, and [Step.DONE] when there is nothing left to take.
     */
    fun tick(attitude: FloatArray, degreesPerSecond: Float, nowMs: Long): Step {
        attitude.copyInto(latest)
        this.nowMs = nowMs
        val waiting = shot
        if (waiting != null) {
            // Frames that never came must not hold the run up for good.
            if (nowMs - waiting.startedMs < shotTimeoutMs) return Step.WAIT
            return if (conclude(waiting)) Step.DONE else Step.WAIT
        }
        val said = guide.hint
        val started = !guide.originYawDegrees.isNaN()
        val target = guide.update(attitude, degreesPerSecond, nowMs)
        if (target >= 0) {
            shot = Shot(target, nowMs, attitude.copyOf())
            say(if (sphere) "Hold still" else null, Long.MAX_VALUE)
            publish()
            return Step.SHOOT
        }
        val lapsed = notice != null && nowMs > noticeUntilMs
        if (lapsed) notice = null
        if (lapsed || guide.hint != said || started == guide.originYawDegrees.isNaN()) publish()
        return Step.WAIT
    }

    private fun say(message: String?, untilMs: Long) {
        notice = message
        noticeUntilMs = untilMs
    }

    /** The camera could not be asked; the target is still there to be taken. */
    fun shotRefused() {
        shot = null
        say("The camera did not take that; hold on the dot again", nowMs + NOTICE_MS)
        publish()
    }

    /** @return true when there is nothing left to take. */
    fun offer(image: Image): Boolean {
        val waiting = shot ?: return false
        if (folder.usableSpace < (luma.size + chroma.size) * SPARE_FRAMES) {
            onProblem("The phone is out of storage, so the panorama stops here")
            return true
        }
        val planes = image.planes
        readLuma(planes[0].buffer, planes[0].rowStride, width, height, luma)
        readChroma(
            planes[2].buffer, planes[1].buffer, planes[1].pixelStride, planes[1].rowStride,
            width, height, scratchV, scratchU, chroma,
        )
        FileOutputStream(pendingFile(image.timestamp)).use { out ->
            if (sphere) {
                shrinkNv21(luma, chroma, width, height, shrink, smallLuma, smallChroma)
                out.write(smallLuma)
                out.write(smallChroma)
            } else {
                out.write(luma)
                out.write(chroma)
            }
        }
        waiting.arrived += image.timestamp
        if (waiting.arrivedAttitude == null) waiting.arrivedAttitude = latest.copyOf()
        return concludeIfWhole(waiting)
    }

    /**
     * What a frame was really exposed at, which may not be what it was asked for.
     *
     * @return true when there is nothing left to take.
     */
    fun offerReading(timestamp: Long, iso: Int, exposureNs: Long): Boolean {
        val waiting = shot ?: return false
        waiting.readings[timestamp] = (iso.toDouble() * exposureNs).toFloat() / light
        return concludeIfWhole(waiting)
    }

    /** @return true when there is nothing left to take. */
    fun offerFailure(): Boolean {
        val waiting = shot ?: return false
        waiting.failures++
        return concludeIfWhole(waiting)
    }

    private fun concludeIfWhole(waiting: Shot): Boolean {
        val whole = waiting.arrived.count { it in waiting.readings } + waiting.failures >= plan.stops.size
        return whole && conclude(waiting)
    }

    /** Keep the frames of a target, or throw them away and leave the target to be taken again. */
    private fun conclude(waiting: Shot): Boolean {
        shot = null
        val kept = waiting.arrived.filter { it in waiting.readings }
        val where = waiting.arrivedAttitude
        // A frame of a bracket is placed by where the phone was for the first of them, and the
        // bracket is merged as if nothing moved between them, so a phone that did move spoils it.
        val drifted = degreesTurned(waiting.attitude, latest) > if (sphere) MOST_DRIFT_SPHERE else MOST_DRIFT_CYLINDER
        if (kept.isEmpty() || where == null || drifted) {
            waiting.arrived.forEach { pendingFile(it).delete() }
            say(
                if (drifted) "The phone moved; hold still on the dot" else "No frame came; hold on the dot again",
                nowMs + NOTICE_MS,
            )
            publish()
            return false
        }
        waiting.arrived.filter { it !in waiting.readings }.forEach { pendingFile(it).delete() }
        rebased(where, guide.originYawDegrees, turned)
        val saved = kept.sortedBy { waiting.readings.getValue(it) }.map { timestamp ->
            val file = File(folder, "frame_${files++}")
            pendingFile(timestamp).renameTo(file)
            file to waiting.readings.getValue(timestamp)
        }
        if (sphere) {
            brackets += Bracket(turned.copyOf(), saved)
        } else {
            lensDirection(turned, lens)
            shots += PanoramaShot(yawDegreesOf(lens), pitchDegreesOf(lens))
        }
        guide.markTaken(waiting.target)
        say(null, 0L)
        publish()
        return guide.complete
    }

    fun publish() {
        onProgress(
            SequenceProgress(
                mode = SequenceMode.PANO,
                frames = guide.taken,
                exposedNs = 0L,
                targetNs = null,
                paused = false,
                picture = null,
                sensorOrientation = plan.sensorOrientation,
                mirrored = false,
                holds = false,
                note = "${guide.taken} of ${guide.total}",
                guide = guide.view(plan.previewTanHalfX, plan.previewTanHalfY, notice ?: guide.hint),
            )
        )
    }

    /** Join what was taken and let go of the frames, whatever happens. */
    fun finish() {
        try {
            when {
                sphere && brackets.isEmpty() || !sphere && shots.isEmpty() ->
                    onProblem("No frames were taken, so there is nothing to save")
                sphere -> saveSphere()
                shots.size == 1 -> {
                    onProblem("Only the first frame was taken, so there is nothing to join it to")
                    saveCylinder(stitched())
                }
                else -> saveCylinder(stitched())
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Cannot join ${if (sphere) brackets.size else shots.size} frames", t)
            onProblem("Cannot make the panorama: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun read(file: File, into: ByteArray) {
        FileInputStream(file).use { input ->
            var read = 0
            while (read < into.size) {
                val got = input.read(into, read, into.size - read)
                check(got > 0) { "${file.name} is cut short" }
                read += got
            }
        }
    }

    /** At the size memory allows, and once more at half of that if memory says otherwise after all. */
    private fun stitched(): StitchedPanorama {
        val budget = panoramaPixelBudget(freeMemory(), (luma.size + chroma.size).toLong())
        return try {
            stitch(budget)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "No room to stitch at $budget pixels", e)
            onStatus("Not enough memory at full size, stitching smaller")
            stitch(budget / 2)
        }
    }

    private fun stitch(budget: Long): StitchedPanorama {
        val fromFile = ByteArray(luma.size + chroma.size)
        val rawLuma = luma
        val rawChroma = chroma
        return PanoramaStitcher.stitch(
            shots = shots,
            width = uprightWidth,
            height = uprightHeight,
            focal = plan.focal,
            maxPixels = budget,
            frames = { index, y, vu ->
                read(File(folder, "frame_$index"), fromFile)
                fromFile.copyInto(rawLuma, 0, 0, rawLuma.size)
                fromFile.copyInto(rawChroma, 0, rawLuma.size, fromFile.size)
                rotateNv21(rawLuma, rawChroma, width, height, plan.turnDegrees, y, vu)
            },
            onFrame = { done, total -> onStatus("Stitching $done of $total") },
        )
    }

    private fun saveCylinder(result: StitchedPanorama) {
        val area = Rect(result.left, result.top, result.left + result.width, result.top + result.height)
        val jpeg = encodeNv21Jpeg(result.pixels, result.canvasWidth, result.canvasHeight, area)
        val graded = film()?.let { StillGrader.grade(jpeg, false, it) } ?: jpeg
        onSaved(
            PhotoStore.saveMerged(
                appContext, graded, plan.baseName, 0, plan.pose, plan.iso, plan.exposureNs,
                String.format(
                    Locale.US, "oCam PANO: %d frames over %.0f degrees",
                    shots.size, (shots.size - 1) * 360f / guide.total,
                ),
            )
        )
        if (result.joinsBySensor > 0) {
            onProblem(
                "${result.joinsBySensor} of ${shots.size - 1} joins had too little detail to line " +
                    "up, and went where the motion sensor said"
            )
        }
    }

    private fun saveSphere() {
        val canvas = try {
            sphereOf(canvasWidth)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "No room for a sphere $canvasWidth wide", e)
            onStatus("Not enough memory at full size, making the sphere smaller")
            sphereOf(canvasWidth / 2 / 64 * 64)
        }
        val reached = canvas.resolve()

        val wide = canvas.width
        val high = canvas.height
        val where = PhotoStore.saveRadiance(appContext, plan.baseName) { raw ->
            val out = BufferedOutputStream(raw, 1 shl 16)
            out.write(Rgbe.header(wide, high))
            val row = ByteArray(wide * 4)
            val scratch = ByteArray(wide * 2 + 2)
            for (line in 0 until high) {
                for (column in 0 until wide) {
                    val at = (line * wide + column) * 3
                    Rgbe.encode(canvas.light[at], canvas.light[at + 1], canvas.light[at + 2], row, column * 4)
                }
                Rgbe.writeRow(row, wide, out, scratch)
            }
            out.flush()
        }
        onSaved(where)

        // Something for review to show, and to find the HDRI by: the same picture, squeezed onto a
        // screen. The film simulation is left off it, because it is a picture of the file beside
        // it and that file is the light as it was.
        val frames = brackets.maxOf { it.frames.size }
        onSaved(
            PhotoStore.saveMerged(
                appContext, toneMapped(canvas), plan.baseName, 0, plan.pose, plan.iso, plan.exposureNs,
                String.format(
                    Locale.US, "oCam SPHERE: %d of %d directions, %d exposures each, tone mapped from %s",
                    brackets.size, guide.total, frames, where.substringAfterLast('/'),
                ),
            )
        )
        if (reached < 0.999f) {
            onProblem(String.format(Locale.US, "%.0f%% of the sphere was not taken and is black", (1f - reached) * 100f))
        }
        if (!plan.knownCurve) {
            onProblem("This lens keeps its own tone curve, so the HDRI's brightness is only roughly right")
        }
    }

    /** Every bracket as light, laid on where it was taken, one at a time. */
    private fun sphereOf(wide: Int): SphereCanvas {
        val canvas = SphereCanvas(wide)
        val turn = plan.sensorOrientation
        val across = if (turn % 180 == 0) smallWidth else smallHeight
        val down = if (turn % 180 == 0) smallHeight else smallWidth
        val focal = plan.focal / shrink
        val fromFile = ByteArray(smallLuma.size + smallChroma.size)
        val rgb = FloatArray(across * down * 3)
        var bySensor = 0
        brackets.forEachIndexed { index, bracket ->
            val exposures = bracket.frames.map { (file, exposure) ->
                read(file, fromFile)
                fromFile.copyInto(smallLuma, 0, 0, smallLuma.size)
                fromFile.copyInto(smallChroma, 0, smallLuma.size, fromFile.size)
                val y = ByteArray(smallLuma.size)
                val vu = ByteArray(smallChroma.size)
                rotateNv21(smallLuma, smallChroma, smallWidth, smallHeight, turn, y, vu)
                BracketFrame(y, vu, exposure)
            }
            mergeRadiance(exposures, across, down, rgb)
            // The first frame is where everything is measured from; the rest are looked at twice.
            val placed = if (index == 0) bracket.attitude else {
                canvas.refined(rgb, across, down, focal, bracket.attitude) ?: bracket.attitude.also { bySensor++ }
            }
            canvas.add(rgb, across, down, focal, placed)
            onStatus("Laying on ${index + 1} of ${brackets.size}")
        }
        if (bySensor > 0) {
            onProblem(
                "$bySensor of ${brackets.size - 1} frames had too little detail to line up, and " +
                    "went where the motion sensor said"
            )
        }
        return canvas
    }

    private fun toneMapped(canvas: SphereCanvas): ByteArray {
        val wide = canvas.width
        val high = canvas.height
        val curve = ToneCurve.over(canvas.light)
        val nv21 = ByteArray(wide * high * 3 / 2)
        val chromaStart = wide * high
        inBands(high) { from, to ->
            val shown = FloatArray(3)
            val yuv = IntArray(3)
            for (line in from until to step 2) {
                for (column in 0 until wide step 2) {
                    var u = 0
                    var v = 0
                    for (corner in 0 until 4) {
                        val at = (line + (corner shr 1)) * wide + column + (corner and 1)
                        curve.map(canvas.light[at * 3], canvas.light[at * 3 + 1], canvas.light[at * 3 + 2], shown)
                        rgbToYuv(
                            (shown[0] * 255f + 0.5f).toInt(), (shown[1] * 255f + 0.5f).toInt(),
                            (shown[2] * 255f + 0.5f).toInt(), yuv,
                        )
                        nv21[at] = yuv[0].toByte()
                        u += yuv[1]
                        v += yuv[2]
                    }
                    val target = chromaStart + line / 2 * wide + column
                    nv21[target] = ((v + 2) / 4).toByte()
                    nv21[target + 1] = ((u + 2) / 4).toByte()
                }
            }
        }
        return encodeNv21Jpeg(nv21, wide, high)
    }

    private companion object {
        /** How many frames' worth of storage has to be left before another is written. */
        const val SPARE_FRAMES = 3L

        /** Far longer than any stitch takes. */
        const val LEFTOVER_AGE_MS = 60 * 60_000L

        /** How long a target's frames may take to arrive, past their exposing, before it is offered again. */
        const val SHOT_ARRIVAL_MS = 5_000L

        /** How long something said about a target that was not kept stays on screen. */
        const val NOTICE_MS = 2_500L

        /** How far the phone may turn while a target's frames are taken, in degrees. */
        const val MOST_DRIFT_SPHERE = 1.5f
        const val MOST_DRIFT_CYLINDER = 3f
    }
}
