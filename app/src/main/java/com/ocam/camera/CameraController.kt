package com.ocam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.TonemapCurve
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.ocam.io.PhotoStore
import com.ocam.lut.LutPipeline
import com.ocam.lut.StillGrader
import com.ocam.sequence.BracketPlan
import com.ocam.sequence.BracketRun
import com.ocam.sequence.PanoramaKind
import com.ocam.sequence.PanoramaPlan
import com.ocam.sequence.PanoramaRun
import com.ocam.sequence.RunLimits
import com.ocam.sequence.SequenceMode
import com.ocam.sequence.SequenceOptions
import com.ocam.sequence.SequencePlan
import com.ocam.sequence.SequenceProgress
import com.ocam.sequence.SequenceRun
import com.ocam.sequence.bracketExposure
import com.ocam.sequence.bracketStops
import com.ocam.sequence.framePeriodNs
import com.ocam.sequence.runGoal
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "CameraController"

/** How long to wait for AF/AE to settle before taking the shot anyway. */
private const val CONVERGENCE_TIMEOUT_MS = 2_500L

/**
 * Safety net so a camera that never delivers cannot leave the shutter stuck. Long on purpose: it
 * has to outlast a full size DNG, which takes seconds to write, or it cuts off its own save.
 */
private const val DELIVERY_TIMEOUT_MS = 25_000L

/** Switching between physical lenses of one logical camera can briefly report CAMERA_IN_USE. */
private const val MAX_OPEN_ATTEMPTS = 4
private const val OPEN_RETRY_DELAY_MS = 300L
private val OPEN_RETRY_TOKEN = Any()

/** How long to let autofocus hunt when racking focus by tap. */
private const val RACK_TIMEOUT_MS = 2_500L

/** How many frames to give the meter to settle before taking its reading anyway. */
private const val METERING_FRAME_LIMIT = 60

/** Frames a meter pointed at a new place is given before its reading is believed. */
private const val LOCK_SETTLE_FRAMES = 8

/**
 * The most a frame to be merged may hold. Sums of it live on the Java heap, and it has to be read
 * and merged in the time of one frame, so a fifty megapixel sensor is asked for less than it has.
 */
private const val MAX_MERGE_PIXELS = 13_000_000L

/** A merged stream slower than this would leave gaps in moving light. */
private const val MERGE_FRAME_DURATION_NS = 100_000_000L

/** A shutter longer than this smears a frame of a panorama taken out of the hand. */
private const val SWEEP_BLUR_NS = 33_000_000L

/** The shutter of the frames a run only times, and how long it waits for them before going on without. */
private const val MEASURE_EXPOSURE_NS = 33_000_000L
private const val MEASURE_TIMEOUT_MS = 4_000L
private val RUN_AIM_TOKEN = Any()

/**
 * Owns the Camera2 device, session and capture pipeline. Every camera call happens on a single
 * background thread; image encoding happens on a second one. Nothing here knows about Compose.
 */
class CameraController(context: Context, private val listener: Listener) {

    interface Listener {
        fun onLensOpened(
            lens: Lens,
            capabilities: LensCapabilities,
            previewSize: Size,
            streams: String,
        )
        fun onLiveValues(iso: Int?, exposureTimeNs: Long?, focusDiopters: Float?, aperture: Float?)
        /**
         * The exposure the camera's own meter arrived at on the first frames. It is read once,
         * to start the manual sliders from the light in the room instead of from a guess; from
         * then on nothing moves them but the user.
         */
        fun onMeteredExposure(iso: Int, exposureTimeNs: Long)
        /** The reading asked for by holding a finger on the frame, to be kept until changed. */
        fun onExposureLocked(iso: Int, exposureTimeNs: Long)
        /** Autofocus found a subject while in manual focus; this is the distance it settled on. */
        fun onFocusRacked(diopters: Float)
        /** The face focus is following, or null when there is none to follow. */
        fun onSubject(subject: Subject?)
        fun onCaptureBusy(busy: Boolean)
        /** How a run of frames is getting on, or null when none is running. */
        fun onSequence(progress: SequenceProgress?)
        fun onStatus(message: String)
        fun onError(message: String)
    }

    private enum class State { PREVIEW, WAIT_FOCUS, WAIT_PRECAPTURE, WAIT_EXPOSURE, CAPTURING }

    /** One attempt at a set of output streams: null means "do not ask for this one". */
    private data class StreamPlan(
        val still: Size?,
        val raw: Size?,
        val merge: Size? = null,
        val video: Size? = null,
    )

    /** A video being recorded: what writes it, where to, and since when. */
    private class VideoTake(val recorder: MediaRecorder, val file: PhotoStore.VideoFile, val startedMs: Long)

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(CameraManager::class.java)
    private val memory = LensMemory(appContext)

    /** Where the camera is and which way it points, for the files that want to carry it. */
    val pose = PoseTracker(appContext)

    /**
     * The film simulation, while one is chosen. The preview is already graded through it - the
     * camera draws into it instead of into the view - and the still is put through the same
     * table here, so the file matches what was framed.
     */
    @Volatile var film: LutPipeline? = null

    private val cameraThread = HandlerThread("camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraExecutor = Executor { command -> cameraHandler.post(command) }
    private val ioThread = HandlerThread("camera-io").apply { start() }
    private val ioHandler = Handler(ioThread.looper)
    private val mergeThread = HandlerThread("camera-merge").apply { start() }
    private val mergeHandler = Handler(mergeThread.looper)

    /** Every lens the device exposes, main lenses first. */
    val lenses: List<Lens> by lazy { enumerateLenses(manager) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var stillReader: ImageReader? = null
    private var configuredStillFormat: Int? = null
    private var rawReader: ImageReader? = null
    private var mergeReader: ImageReader? = null
    /** Where video frames go. It outlives each recording, because a session cannot grow a stream. */
    private var recorderSurface: Surface? = null
    private var videoSize: Size? = null
    private var take: VideoTake? = null
    private var recordBuilder: CaptureRequest.Builder? = null
    private var fpsRanges: List<Range<Int>> = emptyList()
    private var openLens: Lens? = null
    private var streamPlans: List<StreamPlan> = emptyList()
    private var planIndex = 0
    private var currentLensId: String? = null
    private var currentTexture: SurfaceTexture? = null
    private var openAttempts = 0
    private var previewSize = Size(1440, 1080)
    private var autoAfMode = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
    private var maxAfRegions = 0
    private var maxAeRegions = 0
    private var shadingMapAvailable = false
    private var rackingFocus = false
    /** Whether this lens has had its one look at what is in front of it. */
    private var lookedOnce = false
    /** Where the eye was when the focus region was last sent, and when that was. */
    private var subjectPoint: Pair<Float, Float>? = null
    private var subjectRegionSentMs = 0L
    private var lastSubject: Subject? = null
    /** Whether the search now running was asked for by a tap, and so worth reporting on. */
    private var rackAnnounces = false
    private var meteringRegion: MeteringRectangle? = null
    /** Where the meter looks while it runs, when a place was pointed out; the whole frame if not. */
    private var exposureRegion: MeteringRectangle? = null
    /** Whether the reading now being taken is to be held rather than only started from. */
    private var lockAfterMeter = false
    private var trackSentMs = 0L
    /** True until the meter has been read once; see [Listener.onMeteredExposure]. */
    private var metering = true
    private var meteringFrames = 0
    /**
     * The last channel gains and colour matrix the camera reported, and the illuminant it
     * reported them for. The matrix carries the sensor's colours into the output's; without it
     * a manual balance renders the sensor's own primaries, muted and off in hue.
     */
    private var reportedGains: RggbChannelVector? = null
    private var reportedTransform: ColorSpaceTransform? = null
    private var reportedGainsKelvin = WhiteBalance.DAYLIGHT.kelvin
    private var state = State.PREVIEW
    private var lastPublishMs = 0L
    private var pendingOrientation = 0

    @Volatile private var characteristics: CameraCharacteristics? = null
    @Volatile private var capabilities = LensCapabilities.EMPTY
    @Volatile private var sensorOrientation = 0
    @Volatile private var facing = CameraCharacteristics.LENS_FACING_BACK
    @Volatile private var settings = CaptureSettings()
    @Volatile private var baseName = ""

    /**
     * What one press of the shutter is writing. Fixed when the shutter is pressed and carried to
     * the save, because a file that arrives late must not be named after the shot that came
     * after it, or given the orientation the phone has by then.
     */
    private class Shot(
        val id: Int,
        val baseName: String,
        val orientation: Int,
        val heic: Boolean,
        val raw: Boolean,
        val pose: Pose,
    )

    @Volatile private var shot: Shot? = null
    @Volatile private var capturing = false
    private var shotCount = 0

    /** What the shutter does, and so which streams the session has to be built with. */
    private var sequenceMode = SequenceMode.OFF
    /** The run the shutter started, while it is running. Camera thread only. */
    private var sequence: SequenceRun? = null
    /** The same run as the merge thread sees it, which stops taking frames a little later. */
    @Volatile private var mergingRun: SequenceRun? = null
    /** The bracket being taken, as each thread sees it, like the run above. */
    private var bracket: BracketRun? = null
    @Volatile private var mergingBracket: BracketRun? = null
    /** The panorama being swept, as each thread sees it. */
    private var panorama: PanoramaRun? = null
    @Volatile private var mergingPanorama: PanoramaRun? = null
    /** The run or bracket being written out, which is what the shutter is still waiting for. */
    private var savingRun: Any? = null

    /**
     * Which shot each still frame belongs to, by sensor timestamp. A frame that lands after the
     * delivery timeout has let go of the shutter may arrive while the next shot is running, and
     * must still be named after - and counted against - the press that made it.
     */
    private val shotsByTimestamp = object : LinkedHashMap<Long, Shot>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Shot>?) = size > 8
    }

    private fun shotFor(timestamp: Long): Shot? =
        synchronized(shotsByTimestamp) { shotsByTimestamp[timestamp] } ?: shot

    private val pendingSaves = AtomicInteger(0)
    private val rawPending = RawPending()

    // region public API

    fun open(lensId: String, texture: SurfaceTexture) {
        cameraHandler.post {
            cameraHandler.removeCallbacksAndMessages(OPEN_RETRY_TOKEN)
            openAttempts = 0
            currentLensId = lensId
            currentTexture = texture
            openInternal(lensId, texture)
        }
    }

    /**
     * @param then run once the lens is really shut, on the camera thread. Anything that owns the
     *   surface the camera was drawing into has to wait for this before letting go of it.
     */
    fun close(then: (() -> Unit)? = null) {
        cameraHandler.post {
            cameraHandler.removeCallbacksAndMessages(OPEN_RETRY_TOKEN)
            closeInternal()
            then?.invoke()
        }
    }

    fun updateSettings(newSettings: CaptureSettings) {
        cameraHandler.post {
            settings = newSettings

            // JPEG and HEIC come out of different readers, so changing between them means
            // building the session again rather than just changing a request key.
            val wanted = newSettings.format.stillFormat
            if (!capturing && wanted != null && configuredStillFormat != null &&
                wanted != configuredStillFormat && sequenceMode == SequenceMode.OFF
            ) {
                reconfigureForFormat()
                return@post
            }
            // A frame rate the size in use cannot keep up with needs a smaller size, and so a
            // session of its own.
            if (!capturing && sequenceMode.video && session != null && videoSize != null &&
                characteristics?.videoSize(videoFps()) != videoSize
            ) {
                reconfigureForFormat()
                return@post
            }
            if (!capturing || take != null) applyToPreview()
        }
    }

    fun capture() {
        cameraHandler.post { startCapture() }
    }

    /**
     * Choose what the shutter does. A frame to be merged comes out of a stream of its own, and a
     * session cannot grow one, so moving between a photograph and a run rebuilds the session.
     */
    fun setSequenceMode(mode: SequenceMode) {
        cameraHandler.post {
            val rebuild = streamsFor(mode) != streamsFor(sequenceMode)
            sequenceMode = mode
            // The sensor needs a moment to say anything, so it starts before the shutter is pressed.
            pose.holdMotion(mode.panorama)
            if (rebuild && device != null) reconfigureForFormat()
        }
    }

    /** A photograph, a video and frames to merge each want a session with different streams. */
    private fun streamsFor(mode: SequenceMode): Int = when {
        mode == SequenceMode.OFF -> 0
        mode.video -> 1
        else -> 2
    }

    /**
     * @param free whether sensitivity and shutter were both the meter's when the shutter was
     *   pressed, and so may be chosen again to suit the run; set by hand, they are kept.
     */
    fun startSequence(options: SequenceOptions, free: Boolean = false) {
        cameraHandler.post { startRun(options, free) }
    }

    /** End the run and write what it has gathered. */
    fun stopSequence() {
        cameraHandler.post {
            endRun()
            endVideo()
            endPanorama()
        }
    }

    /** Stop gathering light without ending the run, to walk through the frame unseen. */
    fun pauseSequence(paused: Boolean) {
        cameraHandler.post {
            val run = sequence ?: return@post
            run.paused = paused
            mergeHandler.post { run.publish() }
        }
    }

    /**
     * Pull focus to a spot: borrow autofocus for one shot, then keep the distance it found.
     */
    fun rackFocusAt(normalizedX: Float, normalizedY: Float) {
        cameraHandler.post {
            if (sequence != null || bracket != null || panorama != null) return@post
            if (!capabilities.hasAutoFocus) {
                listener.onStatus("This lens cannot search for focus")
                return@post
            }
            setMeteringPoint(normalizedX, normalizedY)
            startRack(byTap = true)
        }
    }

    /**
     * Follow a point: the lens keeps searching around it, wherever it is moved to.
     *
     * @param moved whether this is the same point having moved, which is not worth a new request
     *   every time, rather than a new point.
     */
    fun trackFocusAt(normalizedX: Float, normalizedY: Float, moved: Boolean) {
        cameraHandler.post {
            if (sequence != null || bracket != null || panorama != null) return@post
            val now = SystemClock.uptimeMillis()
            if (moved && now - trackSentMs < 300L) return@post
            trackSentMs = now
            setMeteringPoint(normalizedX, normalizedY)
        }
    }

    /** Forget where focus was pointed, so a search covers the frame again. */
    fun clearFocusPoint() {
        cameraHandler.post {
            meteringRegion = null
            subjectPoint = null
            applyToPreview()
        }
    }

    /** Meter one place and keep what the meter finds there. */
    fun lockExposureAt(normalizedX: Float, normalizedY: Float) {
        cameraHandler.post {
            if (sequence != null || bracket != null || panorama != null) return@post
            if (!capabilities.supportsManualSensor) {
                listener.onStatus("This lens cannot hold an exposure")
                return@post
            }
            exposureRegion = regionAt(normalizedX, normalizedY, 0.1f)
            lockAfterMeter = true
            metering = true
            meteringFrames = 0
            applyToPreview()
        }
    }

    /**
     * Let the lens search once and keep the distance it lands on. This is the only thing that
     * moves focus other than the slider: manual focus cannot search by itself, but it can be
     * told where to look - by a tap, or by the one look taken when a lens opens.
     */
    private fun startRack(byTap: Boolean) {
        rackingFocus = true
        rackAnnounces = byTap
        applyToPreview()

        val builder = previewBuilder ?: return
        val active = session ?: return
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
        runCatching { active.capture(builder.build(), previewCallback, cameraHandler) }
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
        cameraHandler.removeCallbacks(rackTimeout)
        cameraHandler.postDelayed(rackTimeout, RACK_TIMEOUT_MS)
    }

    private val rackTimeout = Runnable {
        if (rackingFocus) {
            rackingFocus = false
            applyToPreview()
            if (rackAnnounces) listener.onStatus("Focus did not find anything there")
        }
    }

    /**
     * Runs [action] once everything already handed to the writing threads is in the files. A lens
     * that closed in the middle of a merge has forgotten about it, so the busy flag cannot say so.
     */
    fun afterPendingWrites(action: () -> Unit) {
        mergeHandler.post { ioHandler.post(action) }
    }

    fun release() {
        cameraHandler.post {
            closeInternal()
            // Queued behind the run that closing just ended, so it is written out first.
            mergeHandler.post { mergeThread.quitSafely() }
            cameraThread.quitSafely()
        }
        ioHandler.post { ioThread.quitSafely() }
    }

    // endregion

    // region open / close

    @SuppressLint("MissingPermission")
    private fun openInternal(lensId: String, texture: SurfaceTexture) {
        closeInternal()
        val lens = lenses.firstOrNull { it.id == lensId }
        if (lens == null) {
            listener.onError("Lens $lensId is gone")
            return
        }
        try {
            val chars = manager.getCameraCharacteristics(lensId)
            val map = chars.streamMap() ?: throw IllegalStateException("no stream map")
            val stillFormat = settings.format.stillFormat ?: ImageFormat.JPEG
            val stillSize = chars.stillSize(stillFormat)
                ?: chars.jpegSize()
                ?: throw IllegalStateException("no still output")
            val rawSize = chars.rawSize()

            characteristics = chars
            capabilities = chars.capabilities()
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            facing = chars.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            shadingMapAvailable = chars
                .get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
                ?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true
            autoAfMode = pickAutoAfMode(chars)
            meteringRegion = null
            // Every lens is read once as it opens: the last lens's exposure says nothing about
            // the light this one sees, and its colour balance is another sensor's.
            metering = true
            lockAfterMeter = false
            exposureRegion = null
            meteringFrames = 0
            lookedOnce = false
            reportedGains = null
            reportedTransform = null
            openLens = lens
            fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList().orEmpty()
            previewSize = choosePreviewSize(
                map.getOutputSizes(SurfaceTexture::class.java),
                framedBy(chars, stillSize),
            )
            streamPlans = buildStreamPlans(chars, stillSize, rawSize)
            planIndex = 0

            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface = Surface(texture)

            // Written before the call that might not come back, so the next start knows.
            memory.beginOpen(lensId)
            manager.openCamera(lensId, cameraExecutor, deviceCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot open lens $lensId", e)
            retryOrFail(e.javaClass.simpleName)
        }
    }

    /** The camera can be busy for a moment after another lens on the same sensor is released. */
    private fun retryOrFail(reason: String) {
        val lensId = currentLensId
        val texture = currentTexture
        if (lensId != null && texture != null && openAttempts < MAX_OPEN_ATTEMPTS) {
            openAttempts++
            cameraHandler.postDelayed(
                { openInternal(lensId, texture) },
                OPEN_RETRY_TOKEN,
                OPEN_RETRY_DELAY_MS,
            )
        } else {
            lensId?.let { memory.openFailed(it) }
            listener.onError("Cannot open lens ${lensId ?: "?"} ($reason)")
        }
    }

    private fun closeInternal() {
        // A run cut short by the app going away is still a picture: it is written, not dropped.
        endRun()
        endVideo()
        endBracket()
        endPanorama()
        savingRun = null
        cameraHandler.removeCallbacks(convergenceTimeout)
        cameraHandler.removeCallbacks(deliveryTimeout)
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        closeReaders()
        runCatching { previewSurface?.release() }
        previewSurface = null
        previewBuilder = null
        rawPending.clear()
        pendingSaves.set(0)
        capturing = false
        state = State.PREVIEW
        // Nothing is being followed with the lens shut; leaving the last face on screen would
        // draw a sight over a preview that is no longer live.
        if (lastSubject != null) {
            lastSubject = null
            subjectPoint = null
            listener.onSubject(null)
        }
    }

    private fun closeReaders() {
        runCatching { stillReader?.close() }
        stillReader = null
        runCatching { rawReader?.close() }
        rawReader = null
        runCatching { mergeReader?.close() }
        mergeReader = null
        runCatching { recorderSurface?.release() }
        recorderSurface = null
        videoSize = null
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            device = camera
            openAttempts = 0
            configureCurrentPlan()
        }

        override fun onDisconnected(camera: CameraDevice) {
            closeInternal()
        }

        override fun onError(camera: CameraDevice, error: Int) {
            closeInternal()
            val busy = error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
                error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE
            if (busy) retryOrFail("in use") else listener.onError("Camera error $error")
        }
    }

    /**
     * What to ask the camera for, richest first. Only the main cameras are guaranteed to accept
     * preview + full size JPEG + full size RAW at once; the extra sensors frequently refuse, so
     * every simpler combination is tried before giving up on the lens.
     */
    private fun buildStreamPlans(
        characteristics: CameraCharacteristics,
        stillMax: Size?,
        rawMax: Size?,
    ): List<StreamPlan> {
        if (sequenceMode.video) {
            // The largest size that keeps up with the frame rate first, then the smaller ones.
            val sizes = characteristics.videoSizes()
            val wanted = characteristics.videoSize(videoFps())
            return sizes.dropWhile { it != wanted }.map { StreamPlan(null, null, null, it) } +
                StreamPlan(null, null)
        }
        if (sequenceMode != SequenceMode.OFF) {
            return mergeSizes(characteristics, stillMax).map { StreamPlan(null, null, it) } +
                StreamPlan(null, null)
        }
        val raw = rawMax?.takeIf {
            characteristics.hasCapability(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        }
        val stillFormat = settings.format.stillFormat ?: ImageFormat.JPEG
        val stillSmall = characteristics.streamMap()
            ?.getOutputSizes(stillFormat)
            ?.filter { it.width <= 1920 && it.height <= 1080 }
            ?.maxByOrNull { it.width.toLong() * it.height }

        return buildList {
            if (stillMax != null && raw != null) add(StreamPlan(stillMax, raw))
            if (raw != null) add(StreamPlan(null, raw))
            if (stillMax != null) add(StreamPlan(stillMax, null))
            if (stillSmall != null && stillSmall != stillMax) add(StreamPlan(stillSmall, null))
            // Last resort: a preview and nothing else, so the lens at least shows a picture.
            add(StreamPlan(null, null))
        }
    }

    /**
     * What to ask for frames to merge at, largest first: the biggest size that keeps up, then the
     * sizes a camera is more and more likely to accept beside a preview. All in the proportions of
     * the preview, so the picture being built lands on the frame it was composed in.
     */
    private fun mergeSizes(characteristics: CameraCharacteristics, target: Size?): List<Size> {
        val map = characteristics.streamMap() ?: return emptyList()
        val all = map.getOutputSizes(ImageFormat.YUV_420_888)
            ?.filter { it.width % 2 == 0 && it.height % 2 == 0 }
            .orEmpty()
        val ratio = target?.let { it.width.toFloat() / it.height }
        val pool = all
            .filter { ratio != null && abs(it.width.toFloat() / it.height - ratio) < 0.02f }
            .ifEmpty { all }
        fun largest(sizes: List<Size>) = sizes.maxByOrNull { it.width.toLong() * it.height }
        return listOfNotNull(
            largest(
                pool.filter {
                    it.width.toLong() * it.height <= MAX_MERGE_PIXELS &&
                        map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it) <=
                        MERGE_FRAME_DURATION_NS
                }
            ),
            largest(pool.filter { it.width <= 3840 && it.height <= 2160 }),
            largest(pool.filter { it.width <= 1920 && it.height <= 1080 }),
        ).distinct()
    }

    private fun configureCurrentPlan() {
        val camera = device ?: return
        val preview = previewSurface ?: return
        val plan = streamPlans.getOrNull(planIndex)
        if (plan == null) {
            listener.onError("Lens ${openLens?.id} rejected every stream combination")
            return
        }

        closeReaders()
        val stillFormat = settings.format.stillFormat ?: ImageFormat.JPEG
        configuredStillFormat = stillFormat
        plan.still?.let { size ->
            stillReader = ImageReader.newInstance(size.width, size.height, stillFormat, 2)
                .apply { setOnImageAvailableListener(stillAvailable, ioHandler) }
        }
        plan.raw?.let { size ->
            rawReader = ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 2)
                .apply { setOnImageAvailableListener(rawAvailable, ioHandler) }
        }
        plan.merge?.let { size ->
            mergeReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
                .apply { setOnImageAvailableListener(mergeAvailable, mergeHandler) }
        }

        // A view sets its texture to its own size in pixels whenever it is laid out, and a session
        // takes whatever size the texture has when it is built: said again every time, or the lens
        // is asked for the shape of the screen and answers with the nearest stream it has.
        currentTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)

        try {
            plan.video?.let { size ->
                recorderSurface = MediaCodec.createPersistentInputSurface().also { prime(it, size) }
                videoSize = size
            }
            val outputs = mutableListOf(OutputConfiguration(preview))
            stillReader?.let { outputs += OutputConfiguration(it.surface) }
            rawReader?.let { outputs += OutputConfiguration(it.surface) }
            mergeReader?.let { outputs += OutputConfiguration(it.surface) }
            recorderSurface?.let { outputs += OutputConfiguration(it) }
            camera.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    cameraExecutor,
                    sessionCallback,
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Stream plan $planIndex could not be submitted", e)
            tryNextPlan()
        }
    }

    /** Rebuild the session because the still format changed under it. */
    private fun reconfigureForFormat() {
        val chars = characteristics ?: return
        runCatching { session?.close() }
        session = null
        previewBuilder = null
        val stillFormat = settings.format.stillFormat ?: ImageFormat.JPEG
        val stillSize = chars.stillSize(stillFormat) ?: chars.jpegSize()
        // A video is wider than a photograph, and the preview has to show the frame being taken.
        val framed = stillSize?.let { framedBy(chars, it) }
        val wanted = framed?.let {
            choosePreviewSize(chars.streamMap()?.getOutputSizes(SurfaceTexture::class.java), it)
        }
        if (wanted != null && wanted != previewSize) {
            previewSize = wanted
            currentTexture?.setDefaultBufferSize(wanted.width, wanted.height)
        }
        streamPlans = buildStreamPlans(chars, stillSize, chars.rawSize())
        planIndex = 0
        configureCurrentPlan()
    }

    /** The size whose proportions the preview takes: the video's in video, the photograph's otherwise. */
    private fun framedBy(chars: CameraCharacteristics, stillSize: Size): Size =
        if (sequenceMode.video) chars.videoSize(videoFps()) ?: stillSize else stillSize

    /** Frames a second, as the settings have it; thirty until video has set one. */
    private fun videoFps(): Int {
        val frame = settings.frameDurationNs
        return if (frame > 0L) (1_000_000_000.0 / frame).roundToInt() else 30
    }

    private fun tryNextPlan() {
        planIndex++
        if (planIndex < streamPlans.size) {
            configureCurrentPlan()
        } else {
            listener.onError("Lens ${openLens?.id} rejected every stream combination")
        }
    }

    private val sessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(configured: CameraCaptureSession) {
            session = configured
            // Report what the lens actually granted, not what its metadata promised: a lens can
            // advertise RAW and still refuse to deliver it alongside a preview.
            openLens?.let { lens -> memory.openSucceeded(lens.id) }
            openLens?.let { lens ->
                listener.onLensOpened(
                    lens,
                    // A session built to merge frames has no RAW stream, but the lens still does.
                    if (sequenceMode != SequenceMode.OFF) capabilities
                    else capabilities.copy(supportsRaw = rawReader != null),
                    previewSize,
                    describeStreams(),
                )
            }
            startPreview()
        }

        override fun onConfigureFailed(configured: CameraCaptureSession) {
            Log.w(TAG, "Stream plan $planIndex rejected by lens ${openLens?.id}")
            runCatching { configured.close() }
            tryNextPlan()
        }
    }

    /** What the lens actually granted, for the diagnostics report. */
    private fun describeStreams(): String = buildString {
        append("preview ${previewSize.width}x${previewSize.height}")
        stillReader?.let {
            append(", ${if (settings.format.usesHeic) "heic" else "jpeg"} ${it.width}x${it.height}")
        }
        rawReader?.let { append(", raw ${it.width}x${it.height}") }
        mergeReader?.let { append(", merge ${it.width}x${it.height}") }
        videoSize?.let { append(", video ${it.width}x${it.height}") }
        if (stillReader == null && rawReader == null && mergeReader == null && videoSize == null) {
            append(", no capture stream")
        }
        append(" (plan ${planIndex + 1} of ${streamPlans.size})")
    }

    private fun startPreview() {
        val camera = device ?: return
        val active = session ?: return
        val preview = previewSurface ?: return
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            previewBuilder = builder
            applySettings(builder)
            state = State.PREVIEW
            active.setRepeatingRequest(builder.build(), previewCallback, cameraHandler)

            // One look as the lens opens, so it holds the distance to what is in front of it
            // rather than to infinity. Nothing after this moves focus on its own.
            // Only as the lens opens: rebuilding the session must not move a focus that was set.
            if (!lookedOnce && capabilities.supportsManualFocus && capabilities.hasAutoFocus) {
                startRack(byTap = false)
            }
            lookedOnce = true
        } catch (e: Exception) {
            listener.onError("Preview failed: ${e.javaClass.simpleName}")
        }
    }

    private fun applyToPreview() {
        // The running request carries the frames being merged; a preview request would stop them.
        if (sequence != null || bracket != null || panorama != null) return
        // A video takes changes as it runs, through the request that also feeds the recorder.
        val builder = (if (take != null) recordBuilder else previewBuilder) ?: return
        val active = session ?: return
        applySettings(builder)
        runCatching { active.setRepeatingRequest(builder.build(), previewCallback, cameraHandler) }
            .onFailure { listener.onError("Cannot apply settings: ${it.javaClass.simpleName}") }
    }

    // endregion

    // region request building

    private fun applySettings(builder: CaptureRequest.Builder) {
        val current = settings
        val caps = capabilities
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        // Exposure is set, not chosen. The exceptions are the opening frames, where the meter runs
        // once so the sliders start from the light in the room, a lens that cannot be told its
        // sensitivity at all, and both values handed to the camera by name.
        if (caps.supportsManualSensor && !metering && !current.autoExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            caps.isoRange?.let { builder.set(CaptureRequest.SENSOR_SENSITIVITY, it.clamp(current.iso)) }
            caps.exposureTimeRange?.let { range ->
                // For video a frame lasts what the frame rate says, and the shutter fits inside it.
                val frame = current.frameDurationNs
                val exposure = range.clamp(current.exposureTimeNs)
                    .let { if (frame > 0L) minOf(it, frame) else it }
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, if (frame > 0L) frame else exposure)
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            fpsRange(current.frameDurationNs)?.let {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
            exposureRegion?.takeIf { maxAeRegions > 0 }?.let {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it))
            }
        }

        if (caps.hasFlash) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (current.torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF,
            )
        }

        // Looking for faces costs nothing while nothing is being followed, so it is only asked
        // for while it is being used.
        val faces = current.eyeFocus && caps.supportsFaceFocus
        val following = current.autoFocus && caps.hasAutoFocus
        if (caps.maxFaces > 0) {
            builder.set(
                CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                if (faces) caps.bestFaceDetectMode
                else CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF,
            )
        }

        // Following an eye or a tapped point is what moves focus by itself, and only while it is
        // switched on: the lens stays on the subject rather than on a distance.
        if (following) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, autoAfMode)
            subjectRegion()?.takeIf { maxAfRegions > 0 }?.let {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it))
            }
        } else if (rackingFocus && caps.hasAutoFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            meteringRegion?.takeIf { maxAfRegions > 0 }?.let {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it))
            }
        } else if (caps.supportsManualFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                current.focusDiopters.coerceIn(0f, caps.minFocusDistance),
            )
        } else if (caps.hasAutoFocus) {
            // A lens that cannot be given a distance can only be asked to find one.
            builder.set(CaptureRequest.CONTROL_AF_MODE, autoAfMode)
        }

        val gains = reportedGains
        val transform = reportedTransform
        if (current.whiteBalance == WhiteBalance.CUSTOM &&
            caps.supportsManualWhiteBalance && gains != null && transform != null
        ) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
            )
            builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, transform)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_GAINS,
                shiftedGains(gains, reportedGainsKelvin, current.kelvin, current.tint),
            )
        } else {
            // The camera's own fixed illuminant, which is calibrated for this sensor. Naming a
            // temperature and converting it to gains here is what made tungsten and daylight green.
            val preset = current.whiteBalance.takeIf { it != WhiteBalance.CUSTOM }
                ?: caps.whiteBalancePresets.firstOrNull()
                ?: WhiteBalance.DAYLIGHT
            builder.set(CaptureRequest.CONTROL_AWB_MODE, preset.awbMode)
        }

        if (caps.supportsManualAperture) {
            current.aperture?.let { builder.set(CaptureRequest.LENS_APERTURE, it) }
        }

        // Straightening the lens is the camera's own job: it knows its distortion coefficients,
        // and the block that applies them sits before the JPEG encoder. It never touches RAW -
        // a DNG is the sensor's own pixels, and carries the coefficients for a converter to use.
        if (caps.supportsUndistort) {
            builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, distortionMode(current))
        }

        // A curve of ours replaces the phone's on everything it develops - the preview, so it
        // shows what the file will hold, as much as the shot. The meter is moved down with it:
        // the stop of highlights the curve has room for only exists if it was not burnt out. An
        // exposure set by hand is left where it was put.
        if (caps.supportsToneCurve) {
            val curve = ToneCurve.points(current.toneProfile, caps.maxCurvePoints)
            if (curve != null) {
                builder.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                builder.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(curve, curve, curve))
            }
            caps.compensationRange?.let { range ->
                val metered =
                    builder.get(CaptureRequest.CONTROL_AE_MODE) == CameraMetadata.CONTROL_AE_MODE_ON
                builder.set(
                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    if (curve != null && metered) {
                        ToneCurve.compensationSteps(caps.compensationStepEv, range.lower, range.upper)
                    } else 0,
                )
            }
        }

        // DngCreator turns the lens shading map in the capture result into the DNG's shading
        // opcode. Without it a converter renders the corners uncorrected, so ask for the map
        // whenever a RAW file is going to be written.
        if (current.format.writesRaw && shadingMapAvailable) {
            builder.set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON,
            )
        }
    }

    /** The rate the camera's own meter is held to: exactly the one asked for where it has it. */
    private fun fpsRange(frameNs: Long): Range<Int>? {
        if (frameNs <= 0L) return null
        val fps = (1_000_000_000.0 / frameNs).roundToInt()
        return fpsRanges.filter { it.lower <= fps && fps <= it.upper }
            .minWithOrNull(compareBy({ it.upper - it.lower }, { it.upper - fps }))
    }

    /**
     * OFF, or the strongest correction this camera offers - on the preview as much as on the shot.
     *
     * FAST is not a weaker version of the same picture: the platform defines it as correction
     * "without reducing frame rate", and explicitly allows a device to do nothing at all under
     * that name. A preview on FAST can therefore stay bent while the shot comes out straight,
     * which is the one thing a viewfinder must never do. HIGH_QUALITY is asked for everywhere and
     * may cost frames; switching UNDISTORT off is how to get them back.
     */
    private fun distortionMode(current: CaptureSettings): Int {
        if (!current.undistort) return CameraMetadata.DISTORTION_CORRECTION_MODE_OFF
        val modes = capabilities.distortionModes
        val high = CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY
        val fast = CameraMetadata.DISTORTION_CORRECTION_MODE_FAST
        return when {
            high in modes -> high
            fast in modes -> fast
            else -> CameraMetadata.DISTORTION_CORRECTION_MODE_OFF
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        // Partial results carry only whatever the camera has decided so far; every other key
        // reads back null. They are fine for watching the focus and exposure state machines,
        // but publishing values from them makes the readout blink on and off.
        override fun onCaptureProgressed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            partialResult: CaptureResult,
        ) = advance(partialResult)

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            observe(result)
            readSubject(result)
            publishLiveValues(result)
            advance(result)
        }
    }

    private fun advance(result: CaptureResult) {

        if (rackingFocus) {
            val af = result.get(CaptureResult.CONTROL_AF_STATE)
            if (af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            ) {
                rackingFocus = false
                cameraHandler.removeCallbacks(rackTimeout)
                val distance = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                if (distance != null) listener.onFocusRacked(distance) else applyToPreview()
            }
        }
        when (state) {
            State.PREVIEW, State.CAPTURING -> Unit

            State.WAIT_FOCUS -> {
                val af = result.get(CaptureResult.CONTROL_AF_STATE)
                val settled = af == null ||
                    af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
                    af == CameraMetadata.CONTROL_AF_STATE_INACTIVE
                if (settled) {
                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                    val exposureIsSet = capabilities.supportsManualSensor && !metering &&
                        !settings.autoExposure
                    if (exposureIsSet || ae == null ||
                        ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED
                    ) {
                        captureStill()
                    } else {
                        runPrecapture()
                    }
                }
            }

            State.WAIT_PRECAPTURE -> {
                val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                if (ae == null ||
                    ae == CameraMetadata.CONTROL_AE_STATE_PRECAPTURE ||
                    ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED ||
                    ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED
                ) {
                    state = State.WAIT_EXPOSURE
                }
            }

            State.WAIT_EXPOSURE -> {
                val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                if (ae == null || ae != CameraMetadata.CONTROL_AE_STATE_PRECAPTURE) captureStill()
            }
        }
    }

    /**
     * What the camera says about itself, taken once each.
     *
     * The exposure is read on the opening frames so the manual sliders start from the light in
     * the room; after that the meter is off and nothing moves them but the user. The channel
     * gains are read whenever a named illuminant is selected, because those gains are the
     * sensor's own balance for that light - and a custom temperature is a shift away from them
     * rather than a number invented here.
     */
    private fun observe(result: CaptureResult) {
        // Read from whichever named light the camera was actually on - which, for a lens just
        // opened in ADJ, is the stand-in light until this first reading arrives.
        val awbMode = result.get(CaptureResult.CONTROL_AWB_MODE)
        val light = WhiteBalance.entries.firstOrNull {
            it != WhiteBalance.CUSTOM && it != WhiteBalance.AUTO && it.awbMode == awbMode
        }
        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val transform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        if (light != null && gains != null && transform != null) {
            val first = reportedGains == null
            reportedGains = gains
            reportedTransform = transform
            reportedGainsKelvin = light.kelvin
            if (first && settings.whiteBalance == WhiteBalance.CUSTOM && !capturing) {
                applyToPreview()
            }
        }

        if (!metering) return
        // Wait for the meter to settle before taking its word for it: the opening frames are
        // whatever the camera started at, not what it decided. If it never converges, take what
        // it has rather than metering forever.
        meteringFrames++
        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
        val settled = ae == null ||
            ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED ||
            ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED ||
            meteringFrames > METERING_FRAME_LIMIT
        // A meter just pointed somewhere new still says it has settled, about the old place.
        if (!settled || (lockAfterMeter && meteringFrames < LOCK_SETTLE_FRAMES)) return

        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        metering = false
        if (lockAfterMeter) {
            lockAfterMeter = false
            exposureRegion = null
            listener.onExposureLocked(iso, exposure)
        } else {
            listener.onMeteredExposure(iso, exposure)
        }
    }

    /**
     * The face to follow, and the point on it to focus. The biggest face wins: in a photograph of
     * several people the one nearest the camera is the one being photographed.
     *
     * Where the camera reports eyes, focus goes on an eye - the near one, which is the one a
     * portrait is judged by. Where it only reports a rectangle, focus goes a third of the way
     * down it, which is roughly where eyes are in a face.
     */
    private fun readSubject(result: CaptureResult) {
        if (!settings.eyeFocus || !capabilities.supportsFaceFocus) {
            if (lastSubject != null) {
                lastSubject = null
                subjectPoint = null
                listener.onSubject(null)
            }
            return
        }
        val array = regionArray() ?: return
        val faces = result.get(CaptureResult.STATISTICS_FACES)
            ?.filter { it.bounds.width() > 0 && it.bounds.height() > 0 }
            .orEmpty()
        val face = faces.maxByOrNull { it.bounds.width().toLong() * it.bounds.height() }
        if (face == null) {
            if (lastSubject != null) {
                lastSubject = null
                listener.onSubject(null)
            }
            return
        }

        fun sensorX(value: Int) = (value - array.left).toFloat() / array.width().coerceAtLeast(1)
        fun sensorY(value: Int) = (value - array.top).toFloat() / array.height().coerceAtLeast(1)

        val corners = listOf(
            sensorToView(sensorX(face.bounds.left), sensorY(face.bounds.top)),
            sensorToView(sensorX(face.bounds.right), sensorY(face.bounds.bottom)),
        )
        val left = minOf(corners[0].first, corners[1].first)
        val right = maxOf(corners[0].first, corners[1].first)
        val top = minOf(corners[0].second, corners[1].second)
        val bottom = maxOf(corners[0].second, corners[1].second)

        // Both eyes are reported in sensor coordinates; the nearer one is the one that looks
        // bigger, which is not something the camera says, so the eye closer to the edge of the
        // frame the face is turned towards is used - in practice, the one further from centre.
        val eyes = listOfNotNull(face.leftEyePosition, face.rightEyePosition)
        val focus = if (eyes.isNotEmpty()) {
            val picked = eyes.maxByOrNull {
                val point = sensorToView(sensorX(it.x), sensorY(it.y))
                kotlin.math.abs(point.first - 0.5f)
            }!!
            sensorToView(sensorX(picked.x), sensorY(picked.y))
        } else {
            ((left + right) / 2f) to (top + (bottom - top) / 3f)
        }

        val subject = Subject(
            left = left.coerceIn(0f, 1f),
            top = top.coerceIn(0f, 1f),
            right = right.coerceIn(0f, 1f),
            bottom = bottom.coerceIn(0f, 1f),
            focusX = focus.first.coerceIn(0f, 1f),
            focusY = focus.second.coerceIn(0f, 1f),
            onEye = eyes.isNotEmpty(),
        )
        lastSubject = subject
        listener.onSubject(subject)
        retargetFocus(subject)
    }

    /**
     * Move the focus region onto the subject, but not on every frame: each change rebuilds the
     * repeating request, and a face that twitches by a pixel is not worth that.
     */
    private fun retargetFocus(subject: Subject) {
        if (maxAfRegions <= 0) return
        val now = SystemClock.uptimeMillis()
        val previous = subjectPoint
        val moved = previous == null ||
            kotlin.math.abs(previous.first - subject.focusX) > 0.03f ||
            kotlin.math.abs(previous.second - subject.focusY) > 0.03f
        if (!moved || now - subjectRegionSentMs < 300L) return
        subjectPoint = subject.focusX to subject.focusY
        subjectRegionSentMs = now
        setMeteringPoint(subject.focusX, subject.focusY, halfSize = 0.03f, apply = false)
        applyToPreview()
    }

    /** The focus region for the face being followed, in the array the camera reads regions in. */
    private fun subjectRegion(): MeteringRectangle? = meteringRegion

    private fun publishLiveValues(result: CaptureResult) {
        val now = SystemClock.uptimeMillis()
        if (now - lastPublishMs < 200L) return
        lastPublishMs = now
        listener.onLiveValues(
            result.get(CaptureResult.SENSOR_SENSITIVITY),
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            result.get(CaptureResult.LENS_FOCUS_DISTANCE),
            result.get(CaptureResult.LENS_APERTURE),
        )
    }

    // endregion

    // region capture

    private fun startCapture() {
        if (capturing) return
        val active = session ?: return
        val current = settings
        val willWriteJpeg = current.format.writesStill && stillReader != null
        val willWriteRaw = current.format.writesRaw && rawReader != null
        if (!willWriteJpeg && !willWriteRaw) {
            listener.onError(
                if (current.format.writesRaw) "This lens gave no RAW stream"
                else "This lens gave no capture stream"
            )
            return
        }
        capturing = true
        listener.onCaptureBusy(true)
        baseName = PhotoStore.newBaseName(System.currentTimeMillis())
        pendingOrientation = outputOrientation()
        // Read once, here: the phone keeps moving while the file is being written.
        val here = if (current.recordPose) pose.current() else Pose.NONE
        shot = Shot(
            id = ++shotCount,
            baseName = baseName,
            orientation = pendingOrientation,
            heic = current.format.usesHeic,
            raw = willWriteRaw,
            pose = here,
        )
        pendingSaves.set((if (willWriteJpeg) 1 else 0) + (if (willWriteRaw) 1 else 0))
        cameraHandler.postDelayed(convergenceTimeout, CONVERGENCE_TIMEOUT_MS)

        // Nothing to converge: the exposure and the focus distance are already what they will
        // be. Only a lens that cannot be told either has to be waited for.
        when {
            !capabilities.supportsManualFocus && capabilities.hasAutoFocus -> lockFocus(active)
            !capabilities.supportsManualSensor || metering -> runPrecapture()
            else -> captureStill()
        }
    }

    /**
     * Start taking frames. The camera runs on the settings it already has, with nothing left to
     * decide: exposure, focus and white balance are what make frames add up to one picture, so a
     * lens that cannot hold them still cannot do this at all.
     */
    private fun startRun(options: SequenceOptions, free: Boolean) {
        if (capturing || sequenceMode == SequenceMode.OFF) return
        if (sequenceMode.video) {
            startVideo()
            return
        }
        val camera = device
        val active = session
        val preview = previewSurface
        val reader = mergeReader
        if (camera == null || active == null || preview == null || reader == null) {
            listener.onError("This lens gave no stream to merge")
            return
        }
        if (!capabilities.supportsManualSensor) {
            listener.onError("This lens cannot hold its exposure still")
            return
        }
        if (metering) {
            listener.onStatus("Still reading the light")
            return
        }
        if (rackingFocus) {
            rackingFocus = false
            cameraHandler.removeCallbacks(rackTimeout)
        }
        if (sequenceMode.bracket) {
            startBracket(options, camera, active, reader)
            return
        }
        if (sequenceMode.panorama) {
            startPanorama(options, camera, active, preview, reader)
            return
        }

        val current = settings
        val mode = sequenceMode
        val plan = SequencePlan(
            mode = mode,
            baseName = PhotoStore.newBaseName(System.currentTimeMillis()),
            orientation = outputOrientation(),
            pose = if (current.recordPose) pose.current() else Pose.NONE,
            iso = capabilities.isoRange?.clamp(current.iso) ?: current.iso,
            exposureNs = capabilities.exposureTimeRange?.clamp(current.exposureTimeNs)
                ?: current.exposureTimeNs,
            targetNs = if (mode == SequenceMode.LONG) options.longSeconds * 1_000_000_000L else null,
            video = options.buildUpVideo || mode.timelapse,
            sensorOrientation = sensorOrientation,
            mirrored = facing == CameraCharacteristics.LENS_FACING_FRONT,
            lapseIntervalNs = options.lapseSeconds * 1_000_000_000L,
            lapseBlurNs = (options.lapseSeconds * 1_000_000_000L * (options.lapseAngle / 360.0)).toLong(),
            // A timelapse picks its frames by the clock, so it has no pace of its own to find.
            measures = !mode.timelapse,
        )
        val run = try {
            SequenceRun(
                context = appContext,
                width = reader.width,
                height = reader.height,
                plan = plan,
                film = { film },
                onProgress = listener::onSequence,
                onSaved = { listener.onStatus("Saved $it") },
                onProblem = listener::onError,
                onMeasured = { cost -> cameraHandler.post { sequence?.let { aimRun(it, cost) } } },
            )
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "No room for a run at ${reader.width}x${reader.height}", e)
            listener.onError("Not enough memory to merge frames this size")
            return
        }

        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            builder.addTarget(reader.surface)
            applySettings(builder)
            lockForRun(builder)
            if (plan.measures) {
                // These frames are only timed, so they need not take as long as the ones that count.
                val brief = minOf(plan.exposureNs, MEASURE_EXPOSURE_NS)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, brief)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, brief)
            }
            sequence = run
            mergingRun = run
            runPlan = plan
            runFree = free
            runAimed = !plan.measures
            capturing = true
            active.setRepeatingRequest(builder.build(), runCallback, cameraHandler)
            mergeHandler.post { run.publish() }
            if (plan.measures) {
                // A camera that gives no frames to time must not leave the run waiting for a goal.
                cameraHandler.postDelayed({ if (sequence === run) aimRun(run, 0L) }, RUN_AIM_TOKEN, MEASURE_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cannot start the run", e)
            sequence = null
            mergingRun = null
            capturing = false
            listener.onError("Cannot start: ${e.javaClass.simpleName}")
        }
    }

    private var runPlan: SequencePlan? = null
    private var runFree = false
    private var runAimed = true

    /**
     * What every request of a run has on top of the settings, so that nothing the camera decides
     * for itself can change between two frames. Sensitivity, shutter and focus are already numbers
     * by now. On a tripod a stabiliser has nothing to correct, and its drift would blur the sum; a
     * white balance still being worked out would tint the frames differently, so it keeps what it
     * had arrived at; and nothing looks for faces.
     */
    private fun lockForRun(builder: CaptureRequest.Builder) {
        builder.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
        )
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        builder.set(
            CaptureRequest.STATISTICS_FACE_DETECT_MODE,
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF,
        )
    }

    /**
     * Give the run its goal, now that it is known what a frame costs this phone, and ask the camera
     * for exactly that from here to the end of the run.
     *
     * @param mergeCostNs how long a frame took to read and merge, or nought if none could be timed.
     */
    private fun aimRun(run: SequenceRun, mergeCostNs: Long) {
        if (sequence !== run || runAimed) return
        runAimed = true
        cameraHandler.removeCallbacksAndMessages(RUN_AIM_TOKEN)
        val plan = runPlan ?: return
        val camera = device
        val active = session
        val preview = previewSurface
        val reader = mergeReader
        if (camera == null || active == null || preview == null || reader == null) return
        val isos = capabilities.isoRange
        val times = capabilities.exposureTimeRange
        val fastest = characteristics?.streamMap()
            ?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, Size(reader.width, reader.height))
            ?.takeIf { it > 0L } ?: MERGE_FRAME_DURATION_NS
        val goal = runGoal(
            mode = plan.mode,
            iso = plan.iso,
            exposureNs = plan.exposureNs,
            free = runFree,
            limits = RunLimits(
                isoMin = isos?.lower ?: plan.iso,
                isoMax = isos?.upper ?: plan.iso,
                exposureMinNs = times?.lower ?: plan.exposureNs,
                exposureMaxNs = times?.upper ?: plan.exposureNs,
                sensorFrameNs = fastest,
                mergeCostNs = mergeCostNs,
            ),
            targetNs = plan.targetNs,
        )
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            builder.addTarget(reader.surface)
            applySettings(builder)
            lockForRun(builder)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, goal.iso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, goal.exposureNs)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, goal.framePeriodNs)
            // The tag is how the first frame taken this way is told from the ones before it.
            builder.setTag(run)
            active.setRepeatingRequest(builder.build(), runCallback, cameraHandler)
            mergeHandler.post { run.begin(goal) }
        } catch (e: Exception) {
            Log.e(TAG, "Cannot set the run's goal", e)
            listener.onError("Cannot start: ${e.javaClass.simpleName}")
            endRun()
        }
    }

    /**
     * Back to the preview, and write out what was gathered. Frames already on their way are still
     * merged: the camera thread only stops asking, and the merge thread finishes after them.
     */
    private fun endRun() {
        val run = sequence ?: return
        sequence = null
        cameraHandler.removeCallbacksAndMessages(RUN_AIM_TOKEN)
        savingRun = run
        listener.onCaptureBusy(true)
        resumePreview()
        mergeHandler.post {
            mergingRun = null
            listener.onSequence(null)
            try {
                run.finish()
            } catch (t: Throwable) {
                Log.e(TAG, "Cannot finish the run", t)
                listener.onError("Cannot save the picture: ${t.javaClass.simpleName}")
            }
            whenWritten(run)
        }
    }

    /**
     * A recorder set up for one take. The same call, pointed at a file nobody keeps, is what gives
     * the surface its size before a session is built on it.
     */
    private fun newRecorder(
        surface: Surface,
        size: Size,
        fps: Int,
        output: FileDescriptor,
        orientation: Int,
        sound: Boolean,
    ): MediaRecorder {
        @Suppress("DEPRECATION")
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(appContext)
        else MediaRecorder()
        return recorder.apply {
            if (sound) setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(output)
            setVideoSize(size.width, size.height)
            setVideoFrameRate(fps)
            // A quarter of a bit a pixel: about 50 Mbit/s for 4K at 24, 12 for 1080p.
            setVideoEncodingBitRate(
                (size.width.toLong() * size.height * fps / 4).coerceIn(4_000_000L, 100_000_000L).toInt()
            )
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (sound) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(48_000)
                setAudioEncodingBitRate(192_000)
                setAudioChannels(2)
            }
            setOrientationHint(orientation)
            setInputSurface(surface)
        }
    }

    private fun prime(surface: Surface, size: Size) {
        val scratch = File(appContext.cacheDir, "recorder-prime.mp4")
        try {
            RandomAccessFile(scratch, "rw").use { file ->
                newRecorder(surface, size, 30, file.fd, 0, sound = false).apply {
                    try {
                        prepare()
                    } finally {
                        release()
                    }
                }
            }
        } finally {
            scratch.delete()
        }
    }

    /**
     * Record what the preview shows. Unlike a run of frames to merge, nothing is held still: focus
     * and exposure go on being whatever they are set to, or follow if they were following.
     */
    private fun startVideo() {
        val camera = device
        val active = session
        val preview = previewSurface
        val surface = recorderSurface
        val size = videoSize
        if (camera == null || active == null || preview == null || surface == null || size == null) {
            listener.onError("This lens gave no stream to record")
            return
        }
        val sound = appContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        var file: PhotoStore.VideoFile? = null
        var recorder: MediaRecorder? = null
        try {
            file = PhotoStore.newVideo(
                appContext, PhotoStore.newBaseName(System.currentTimeMillis()) + ".mp4",
            )
            recorder = newRecorder(surface, size, videoFps(), file.descriptor, outputOrientation(), sound)
            recorder.prepare()
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            builder.addTarget(preview)
            builder.addTarget(surface)
            applySettings(builder)
            active.setRepeatingRequest(builder.build(), previewCallback, cameraHandler)
            recorder.start()
            recordBuilder = builder
            take = VideoTake(recorder, file, SystemClock.elapsedRealtime())
            capturing = true
            if (!sound) listener.onStatus("Recording without sound: the microphone is not allowed")
            videoTick.run()
        } catch (e: Exception) {
            Log.e(TAG, "Cannot start recording", e)
            runCatching { recorder?.release() }
            file?.discard()
            resumePreview()
            listener.onError("Cannot record: ${e.javaClass.simpleName}")
        }
    }

    /** The counter on screen, while a video runs. */
    private val videoTick = object : Runnable {
        override fun run() {
            val running = take ?: return
            listener.onSequence(
                SequenceProgress(
                    mode = SequenceMode.VIDEO,
                    frames = 0,
                    exposedNs = (SystemClock.elapsedRealtime() - running.startedMs) * 1_000_000L,
                    targetNs = null,
                    paused = false,
                    picture = null,
                    sensorOrientation = sensorOrientation,
                    mirrored = facing == CameraCharacteristics.LENS_FACING_FRONT,
                    holds = false,
                )
            )
            cameraHandler.postDelayed(this, 200L)
        }
    }

    /** Close the file and go back to the preview. */
    private fun endVideo() {
        val running = take ?: return
        take = null
        recordBuilder = null
        cameraHandler.removeCallbacks(videoTick)
        listener.onCaptureBusy(true)
        // A recorder that was given no frame at all has nothing to close, and says so by throwing.
        val written = try {
            running.recorder.stop()
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "The recording held nothing", e)
            false
        }
        runCatching { running.recorder.release() }
        resumePreview()
        listener.onSequence(null)
        if (written) {
            runCatching { running.file.commit() }
                .onSuccess { listener.onStatus("Saved ${running.file.name}") }
                .onFailure { listener.onError("The video could not be saved") }
        } else {
            running.file.discard()
            listener.onStatus("Too short to keep")
        }
        finishCapture()
    }

    /** Let go of the shutter, once the run that was holding it is in the files. */
    private fun whenWritten(run: Any) {
        cameraHandler.post {
            if (savingRun === run) {
                savingRun = null
                finishCapture()
            } else {
                // The lens shut while this was being written, and the state went with it.
                listener.onCaptureBusy(capturing)
            }
        }
    }

    /**
     * A few frames at different exposures, one straight after the other. The preview waits: frames
     * this far apart in brightness are not something to show, and nothing should come between them.
     */
    private fun startBracket(
        options: SequenceOptions,
        camera: CameraDevice,
        active: CameraCaptureSession,
        reader: ImageReader,
    ) {
        val current = settings
        val iso = capabilities.isoRange?.clamp(current.iso) ?: current.iso
        val exposure = capabilities.exposureTimeRange?.clamp(current.exposureTimeNs)
            ?: current.exposureTimeNs
        val stops = bracketStops(options.hdrFrames, options.hdrSpread.toFloat())
        val run = BracketRun(
            context = appContext,
            width = reader.width,
            height = reader.height,
            plan = BracketPlan(
                baseName = PhotoStore.newBaseName(System.currentTimeMillis()),
                orientation = outputOrientation(),
                pose = if (current.recordPose) pose.current() else Pose.NONE,
                iso = iso,
                exposureNs = exposure,
                frames = stops.size,
                keepFrames = options.hdrKeepFrames,
                ultraHdr = options.ultraHdr,
            ),
            film = { film },
            onSaved = { listener.onStatus("Saved $it") },
            onProblem = listener::onError,
        )
        try {
            var totalNs = 0L
            val requests = stops.map { stop ->
                val isos = capabilities.isoRange
                val times = capabilities.exposureTimeRange
                val (frameIso, frameExposure) = bracketExposure(
                    iso, exposure, stop,
                    isos?.lower ?: iso, isos?.upper ?: iso,
                    times?.lower ?: exposure, times?.upper ?: exposure,
                )
                totalNs += frameExposure
                camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).run {
                    addTarget(reader.surface)
                    applySettings(this)
                    set(CaptureRequest.SENSOR_SENSITIVITY, frameIso)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, frameExposure)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, frameExposure)
                    setTag(run)
                    build()
                }
            }
            bracket = run
            mergingBracket = run
            capturing = true
            state = State.CAPTURING
            listener.onCaptureBusy(true)
            active.stopRepeating()
            active.captureBurst(requests, bracketCallback, cameraHandler)
            cameraHandler.postDelayed(bracketTimeout, totalNs / 1_000_000L + DELIVERY_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot start the bracket", e)
            bracket = null
            mergingBracket = null
            listener.onError("Cannot start: ${e.javaClass.simpleName}")
            finishCapture()
            resumePreview()
        }
    }

    /** Back to the preview, and write out whatever arrived. */
    private fun endBracket() {
        val run = bracket ?: return
        bracket = null
        cameraHandler.removeCallbacks(bracketTimeout)
        savingRun = run
        resumePreview()
        listener.onStatus("Merging the bracket")
        mergeHandler.post {
            mergingBracket = null
            try {
                run.finish()
            } catch (t: Throwable) {
                Log.e(TAG, "Cannot finish the bracket", t)
                listener.onError("Cannot save the picture: ${t.javaClass.simpleName}")
            }
            whenWritten(run)
        }
    }

    private val bracketTimeout = Runnable { endBracket() }

    private fun endBracketIfDone(run: BracketRun, done: Boolean) {
        if (done) cameraHandler.post { if (bracket === run) endBracket() }
    }

    private val bracketCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val run = request.tag as? BracketRun ?: return
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                ?: request.get(CaptureRequest.SENSOR_SENSITIVITY) ?: return
            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                ?: request.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: return
            mergeHandler.post { endBracketIfDone(run, run.offerReading(timestamp, iso, exposure)) }
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure,
        ) {
            val run = request.tag as? BracketRun ?: return
            mergeHandler.post { endBracketIfDone(run, run.offerFailure()) }
        }
    }

    /**
     * A panorama led from target to target. The preview goes on as it was, and each of its frames
     * is a moment to look at where the phone is pointing; when the lens rests on a target the
     * camera is asked for that target's frames by themselves. Everything about the exposure stays
     * as set, which is what lets the frames join without any evening out.
     */
    private fun startPanorama(
        options: SequenceOptions,
        camera: CameraDevice,
        active: CameraCaptureSession,
        preview: Surface,
        reader: ImageReader,
    ) {
        if (facing != CameraCharacteristics.LENS_FACING_BACK) {
            listener.onError("A panorama needs a lens on the back of the phone")
            return
        }
        if (!pose.canSenseMotion) {
            listener.onError("This phone has no motion sensor to follow the lens with")
            return
        }
        val focal = focalInPixels(reader.width, reader.height)
        val previewFocal = focalInPixels(previewSize.width, previewSize.height)
        if (focal == null || previewFocal == null) {
            listener.onError("This lens does not say how wide it is")
            return
        }
        pose.holdMotion(true)
        if (!pose.attitude(panoramaAttitude)) {
            listener.onStatus("The motion sensor is still starting; try again")
            return
        }
        val current = settings
        val exposure = capabilities.exposureTimeRange?.clamp(current.exposureTimeNs)
            ?: current.exposureTimeNs
        val sphere = options.panoKind == PanoramaKind.SPHERE
        // The preview as the phone's own axes have it: the sensor's long side lies along y on a
        // phone whose sensor is turned a quarter, which is nearly every one.
        val quarter = sensorOrientation % 180 != 0
        val previewAlongX = if (quarter) previewSize.height else previewSize.width
        val previewAlongY = if (quarter) previewSize.width else previewSize.height
        val run = PanoramaRun(
            context = appContext,
            width = reader.width,
            height = reader.height,
            plan = PanoramaPlan(
                baseName = PhotoStore.newBaseName(System.currentTimeMillis()),
                kind = options.panoKind,
                turnDegrees = outputOrientation(),
                pose = if (current.recordPose) pose.current() else Pose.NONE,
                iso = capabilities.isoRange?.clamp(current.iso) ?: current.iso,
                exposureNs = exposure,
                focal = focal,
                sensorOrientation = sensorOrientation,
                stops = if (sphere) bracketStops(options.hdrFrames, options.hdrSpread.toFloat()) else listOf(0f),
                previewTanHalfX = previewAlongX / 2f / previewFocal,
                previewTanHalfY = previewAlongY / 2f / previewFocal,
                knownCurve = sphere && canPresetToneCurve(),
            ),
            film = { film },
            onProgress = listener::onSequence,
            onStatus = listener::onStatus,
            onSaved = { listener.onStatus("Saved $it") },
            onProblem = listener::onError,
        )
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            applySettings(builder)
            holdForPanorama(builder)
            panorama = run
            mergingPanorama = run
            capturing = true
            active.setRepeatingRequest(builder.build(), panoramaPreviewCallback, cameraHandler)
            mergeHandler.post { run.publish() }
            if (exposure > SWEEP_BLUR_NS) {
                listener.onStatus("A shutter this long will smear unless the phone is on a tripod")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cannot start the panorama", e)
            panorama = null
            mergingPanorama = null
            capturing = false
            listener.onError("Cannot start: ${e.javaClass.simpleName}")
        }
    }

    /**
     * What every request of a panorama has on top of the settings. A stabiliser would shift each
     * frame by an amount nobody reports, and a white balance still being worked out would give each
     * target a colour of its own; locked, it keeps what it had arrived at when the shutter was
     * pressed. Focus and exposure were already taken off auto before the run began.
     */
    private fun holdForPanorama(builder: CaptureRequest.Builder) {
        builder.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
        )
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
    }

    /** Whether this lens can be told which tone curve to develop a frame with. */
    private fun canPresetToneCurve(): Boolean =
        characteristics?.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
            ?.contains(CameraMetadata.TONEMAP_MODE_PRESET_CURVE) == true

    /**
     * The frames for the target the lens is resting on: one at the exposure set for a cylinder, a
     * bracket around it for a sphere, straight after each other and to the merge stream alone, so
     * the preview only misses them. A sphere's are asked for in sRGB's own tone curve where the
     * lens allows it, because that curve is the one undone to get back to light, and a camera's
     * own choice of curve is not something it tells anybody.
     */
    private fun shootPanorama(run: PanoramaRun, plan: PanoramaPlan) {
        if (panorama !== run) return
        val camera = device
        val active = session
        val reader = mergeReader
        if (camera == null || active == null || reader == null) return
        try {
            val isos = capabilities.isoRange
            val times = capabilities.exposureTimeRange
            val requests = plan.stops.map { stop ->
                val (frameIso, frameExposure) = bracketExposure(
                    plan.iso, plan.exposureNs, stop,
                    isos?.lower ?: plan.iso, isos?.upper ?: plan.iso,
                    times?.lower ?: plan.exposureNs, times?.upper ?: plan.exposureNs,
                )
                camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).run {
                    addTarget(reader.surface)
                    applySettings(this)
                    holdForPanorama(this)
                    set(CaptureRequest.SENSOR_SENSITIVITY, frameIso)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, frameExposure)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, frameExposure)
                    if (plan.knownCurve) {
                        set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
                        set(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
                    }
                    setTag(run)
                    build()
                }
            }
            active.captureBurst(requests, panoramaCallback, cameraHandler)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot take a frame of the panorama", e)
            mergeHandler.post { run.shotRefused() }
        }
    }

    private val panoramaAttitude = FloatArray(9)
    private val panoramaLooking = AtomicBoolean(false)

    /** Every frame of the preview is a look at where the phone is, on the thread the run lives on. */
    private val panoramaPreviewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            publishLiveValues(result)
            val run = panorama ?: return
            // One look at a time: a run busy writing a frame must not find a queue of them after.
            if (!panoramaLooking.compareAndSet(false, true)) return
            mergeHandler.post {
                panoramaLooking.set(false)
                if (mergingPanorama !== run || !pose.attitude(panoramaAttitude)) return@post
                when (run.tick(panoramaAttitude, pose.turnRate, SystemClock.uptimeMillis())) {
                    PanoramaRun.Step.SHOOT -> cameraHandler.post { shootPanorama(run, run.plan) }
                    PanoramaRun.Step.DONE -> endPanoramaIfDone(run, true)
                    PanoramaRun.Step.WAIT -> Unit
                }
            }
        }
    }

    private fun endPanoramaIfDone(run: PanoramaRun, done: Boolean) {
        if (done) cameraHandler.post { if (panorama === run) endPanorama() }
    }

    private val panoramaCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val run = request.tag as? PanoramaRun ?: return
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                ?: request.get(CaptureRequest.SENSOR_SENSITIVITY) ?: return
            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                ?: request.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: return
            mergeHandler.post {
                if (mergingPanorama === run) endPanoramaIfDone(run, run.offerReading(timestamp, iso, exposure))
            }
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure,
        ) {
            val run = request.tag as? PanoramaRun ?: return
            mergeHandler.post { if (mergingPanorama === run) endPanoramaIfDone(run, run.offerFailure()) }
        }
    }

    /** Back to the preview, and stitch what was gathered. */
    private fun endPanorama() {
        val run = panorama ?: return
        panorama = null
        savingRun = run
        listener.onCaptureBusy(true)
        resumePreview()
        mergeHandler.post {
            mergingPanorama = null
            listener.onSequence(null)
            try {
                run.finish()
            } catch (t: Throwable) {
                Log.e(TAG, "Cannot finish the panorama", t)
                listener.onError("Cannot save the panorama: ${t.javaClass.simpleName}")
            }
            whenWritten(run)
        }
    }

    /**
     * The focal length in pixels of a stream this size. The camera's own calibration if it has one,
     * else its focal length in millimetres over the size of its sensor. Both are about the active
     * array, which a stream is a centred crop of and then a scale.
     */
    private fun focalInPixels(width: Int, height: Int): Float? {
        val chars = characteristics ?: return null
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val scale = maxOf(width.toFloat() / active.width(), height.toFloat() / active.height())
        val calibrated = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.firstOrNull()
        if (calibrated != null && calibrated > 0f) return calibrated * scale
        val millimetres = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull() ?: return null
        val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val pixels = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return null
        if (sensor.width <= 0f) return null
        return millimetres / sensor.width * pixels.width * scale
    }

    private val runCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            publishLiveValues(result)
            val run = request.tag as? SequenceRun ?: return
            result.get(CaptureResult.SENSOR_TIMESTAMP)?.let(run::goalFrame)
        }
    }

    private val mergeAvailable = ImageReader.OnImageAvailableListener { reader ->
        // A bracket and a panorama asked for each of their frames and need every one. A run takes
        // what comes: if frames have piled up while one was being merged, the newest is taken and
        // the rest are let go, so the run is never further behind than one frame. It counts what
        // went missing from the times of the frames it did get.
        val every = mergingBracket != null || mergingPanorama != null
        val image = runCatching { if (every) reader.acquireNextImage() else reader.acquireLatestImage() }
            .getOrNull() ?: return@OnImageAvailableListener
        try {
            val taking = mergingBracket
            val sweeping = mergingPanorama
            val run = mergingRun
            if (taking != null) {
                endBracketIfDone(taking, taking.offer(image))
            } else if (sweeping != null) {
                endPanoramaIfDone(sweeping, sweeping.offer(image))
            } else if (run != null && run.offer(image)) {
                cameraHandler.post { if (sequence === run) endRun() }
            }
        } catch (t: Throwable) {
            // A lens shutting under a frame lands here too; either way what has been gathered is
            // still good, so a run out of memory ends and writes it.
            Log.e(TAG, "Dropped a frame from the run", t)
            val run = mergingRun
            val sweeping = mergingPanorama
            cameraHandler.post {
                // Storage that cannot take this frame will not take the next one either.
                if (sweeping != null && panorama === sweeping) endPanorama()
                if (t is OutOfMemoryError && sequence === run) endRun()
            }
        } finally {
            runCatching { image.close() }
        }
    }

    private fun lockFocus(active: CameraCaptureSession) {
        val builder = previewBuilder ?: return captureStill()
        state = State.WAIT_FOCUS
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
        runCatching { active.capture(builder.build(), previewCallback, cameraHandler) }
            .onFailure { captureStill() }
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
    }

    private fun runPrecapture() {
        val builder = previewBuilder ?: return captureStill()
        val active = session ?: return captureStill()
        state = State.WAIT_PRECAPTURE
        builder.set(
            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
            CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START,
        )
        runCatching { active.capture(builder.build(), previewCallback, cameraHandler) }
            .onFailure { captureStill() }
        builder.set(
            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
            CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
        )
    }

    private val convergenceTimeout = Runnable {
        if (capturing && state != State.CAPTURING) captureStill()
    }

    /**
     * The camera never delivered. Let go of the shutter so the app is usable again, but leave any
     * half-finished pairing alone: throwing the frame away here is how a slow DNG write turned
     * into a photograph that was taken and never written.
     */
    private val deliveryTimeout = Runnable {
        if (capturing) {
            listener.onError("The camera did not deliver the frame")
            finishCapture(dropPending = false)
        }
    }

    private fun captureStill() {
        cameraHandler.removeCallbacks(convergenceTimeout)
        state = State.CAPTURING
        val camera = device
        val active = session
        if (camera == null || active == null) {
            finishCapture()
            return
        }
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            applySettings(builder)
            if (settings.format.writesStill) stillReader?.let { builder.addTarget(it.surface) }
            if (settings.format.writesRaw) rawReader?.let { builder.addTarget(it.surface) }
            builder.set(CaptureRequest.JPEG_ORIENTATION, pendingOrientation)
            builder.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            // The encoder writes the position into the file's own EXIF; nothing else here can
            // reach inside a HEIC to add it afterwards.
            shot?.pose?.location?.let { builder.set(CaptureRequest.JPEG_GPS_LOCATION, it) }
            builder.setTag(shot)
            active.stopRepeating()
            active.capture(builder.build(), stillCallback, cameraHandler)
            // From here on the wait is on the camera and the encoder. The convergence clock is
            // done; this one only exists so a camera that never delivers cannot leave the shutter
            // stuck, and it is deliberately long - a full size DNG takes seconds to write.
            cameraHandler.removeCallbacks(deliveryTimeout)
            cameraHandler.postDelayed(deliveryTimeout, DELIVERY_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.e(TAG, "Still capture failed", e)
            listener.onError("Capture failed: ${e.javaClass.simpleName}")
            finishCapture()
            resumePreview()
        }
    }

    private val stillCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long,
        ) {
            val owner = request.tag as? Shot ?: return
            synchronized(shotsByTimestamp) { shotsByTimestamp[timestamp] = owner }
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val owner = request.tag as? Shot
            if (owner?.raw == true) rawPending.offerResult(result, owner)
            releaseFocusLock()
            resumePreview()
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure,
        ) {
            listener.onError("Capture failed (reason ${failure.reason})")
            finishCapture()
            releaseFocusLock()
            resumePreview()
        }
    }

    private fun releaseFocusLock() {
        val builder = previewBuilder ?: return
        val active = session ?: return
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
        runCatching { active.capture(builder.build(), previewCallback, cameraHandler) }
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
    }

    private fun resumePreview() {
        val builder = previewBuilder ?: return
        val active = session ?: return
        state = State.PREVIEW
        applySettings(builder)
        runCatching { active.setRepeatingRequest(builder.build(), previewCallback, cameraHandler) }
    }

    /**
     * @param dropPending whether to discard a RAW frame still waiting for its capture result.
     *   True when the shot is over for good; false when the app is only letting go of the shutter
     *   and a late frame should still be allowed to land.
     */
    private fun finishCapture(dropPending: Boolean = true) {
        cameraHandler.removeCallbacks(convergenceTimeout)
        cameraHandler.removeCallbacks(deliveryTimeout)
        pendingSaves.set(0)
        if (dropPending) rawPending.clear()
        capturing = false
        state = State.PREVIEW
        listener.onCaptureBusy(false)
    }

    /**
     * Only the shot the file belongs to is finished by it. A late file from a shot the delivery
     * timeout already let go of must not end the one running now, or count against its saves.
     */
    private fun onFileSaved(name: String, shotId: Int?) {
        listener.onStatus("Saved $name")
        cameraHandler.post {
            if (isCurrentShot(shotId) && pendingSaves.decrementAndGet() <= 0) finishCapture()
        }
    }

    private fun onSaveFailed(what: String, error: Throwable, shotId: Int?) {
        Log.e(TAG, "Cannot save $what", error)
        listener.onError("Cannot save $what: ${error.message ?: error.javaClass.simpleName}")
        cameraHandler.post { if (isCurrentShot(shotId)) finishCapture() }
    }

    private fun isCurrentShot(shotId: Int?): Boolean =
        capturing && (shotId == null || shotId == shot?.id)

    private val stillAvailable = ImageReader.OnImageAvailableListener { reader ->
        val image = reader.acquireNextImage() ?: return@OnImageAvailableListener
        // The shot this frame belongs to, not whatever the app is set to by the time it lands.
        val pending = shotFor(image.timestamp)
        val name = pending?.baseName ?: baseName
        val heic = pending?.heic ?: settings.format.usesHeic
        val here = pending?.pose ?: Pose.NONE
        try {
            val buffer = image.planes[0].buffer
            val raw = ByteArray(buffer.remaining())
            buffer.get(raw)
            image.close()
            // A simulation that cannot be applied leaves the photograph as the camera made it.
            val graded = film?.let { StillGrader.grade(raw, heic, it) }
            val saved = PhotoStore.saveStill(
                appContext, graded ?: raw, name, heic, here,
                // Re-encoding drops the camera's EXIF; the original still has it to copy from.
                exifSource = if (graded != null) raw else null,
            )
            onFileSaved(saved, pending?.id)
        } catch (t: Throwable) {
            runCatching { image.close() }
            onSaveFailed(if (heic) "HEIC" else "JPEG", t, pending?.id)
        }
    }

    private val rawAvailable = ImageReader.OnImageAvailableListener { reader ->
        val image = reader.acquireNextImage() ?: return@OnImageAvailableListener
        rawPending.offerImage(image)
    }

    /**
     * Pairs a RAW frame with the capture result that describes it; DngCreator needs both. They
     * are matched by sensor timestamp, so a late frame cannot be written with the next shot's
     * metadata.
     */
    private inner class RawPending {
        private var image: Image? = null
        private val results = LinkedHashMap<Long, Pair<TotalCaptureResult, Shot>>()

        @Synchronized fun offerImage(newImage: Image) {
            // The reader holds two frames; an unpaired older one must not starve it.
            image?.let { runCatching { it.close() } }
            image = newImage
            emitIfReady()
        }

        @Synchronized fun offerResult(newResult: TotalCaptureResult, owner: Shot) {
            val timestamp = newResult.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            results[timestamp] = newResult to owner
            while (results.size > 4) results.remove(results.keys.first())
            emitIfReady()
        }

        @Synchronized fun clear() {
            image?.let { runCatching { it.close() } }
            image = null
            results.clear()
        }

        private fun emitIfReady() {
            val readyImage = image ?: return
            val (readyResult, pending) = results.remove(readyImage.timestamp) ?: return
            image = null
            val chars = characteristics ?: run {
                runCatching { readyImage.close() }
                return
            }
            val name = pending.baseName
            val orientation = pending.orientation
            val here = pending.pose
            ioHandler.post {
                try {
                    val saved = PhotoStore.saveDng(
                        appContext, chars, readyResult, readyImage, orientation, name, here
                    )
                    onFileSaved(saved, pending.id)
                } catch (t: Throwable) {
                    onSaveFailed("DNG", t, pending.id)
                } finally {
                    runCatching { readyImage.close() }
                }
            }
        }
    }

    // endregion

    // region geometry

    /**
     * The coordinate space the camera reads focus and metering rectangles in, and reports faces
     * in: the corrected array while the distortion block is running, the pre-correction one while
     * it is not. Using the wrong one puts the rectangle slightly off, most visibly at the edges.
     */
    private fun regionArray(): Rect? {
        val chars = characteristics ?: return null
        val corrected = capabilities.supportsUndistort &&
            distortionMode(settings) != CameraMetadata.DISTORTION_CORRECTION_MODE_OFF
        return if (corrected) {
            chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        } else {
            chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
                ?: chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        }
    }

    /**
     * @param halfSize how much of the frame the rectangle covers either side of the point. A tap
     *   is a rough gesture and gets a generous box; an eye is a small thing and gets a tight one.
     * @param apply whether to push the change to the preview, or leave that to the caller.
     */
    private fun setMeteringPoint(
        normalizedX: Float,
        normalizedY: Float,
        halfSize: Float = 0.075f,
        apply: Boolean = true,
    ) {
        if (maxAfRegions <= 0 && maxAeRegions <= 0) return
        meteringRegion = regionAt(normalizedX, normalizedY, halfSize) ?: return
        if (apply) applyToPreview()
    }

    /** A rectangle round a point of the picture, in the array the camera reads regions in. */
    private fun regionAt(normalizedX: Float, normalizedY: Float, halfSize: Float): MeteringRectangle? {
        val array = regionArray() ?: return null

        val (sensorX, sensorY) = viewToSensor(normalizedX, normalizedY)
        val halfWidth = (array.width() * halfSize).roundToInt().coerceAtLeast(1)
        val halfHeight = (array.height() * halfSize).roundToInt().coerceAtLeast(1)
        val centerX = (array.left + sensorX * array.width()).roundToInt()
        val centerY = (array.top + sensorY * array.height()).roundToInt()
        val rect = Rect(
            (centerX - halfWidth).coerceIn(array.left, array.right - 1),
            (centerY - halfHeight).coerceIn(array.top, array.bottom - 1),
            (centerX + halfWidth).coerceIn(array.left + 1, array.right),
            (centerY + halfHeight).coerceIn(array.top + 1, array.bottom),
        )
        return MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    /** The preview is the sensor image rotated by [sensorOrientation]; undo that rotation. */
    private fun viewToSensor(x: Float, y: Float): Pair<Float, Float> = when (sensorOrientation) {
        90 -> y to (1f - x)
        180 -> (1f - x) to (1f - y)
        270 -> (1f - y) to x
        else -> x to y
    }

    /** The way back, for drawing something the camera found at a place on the preview. */
    private fun sensorToView(x: Float, y: Float): Pair<Float, Float> = when (sensorOrientation) {
        90 -> (1f - y) to x
        180 -> (1f - x) to (1f - y)
        270 -> y to (1f - x)
        else -> x to y
    }

    /** Rotation to store in the file, from the sensor mounting plus how the phone is held. */
    private fun outputOrientation(): Int {
        val rotation = ((settings.deviceRotation + 45) / 90 * 90) % 360
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation - rotation + 360) % 360
        } else {
            (sensorOrientation + rotation) % 360
        }
    }

    // endregion

    private fun pickAutoAfMode(chars: CameraCharacteristics): Int {
        val modes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        return when {
            modes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ->
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            modes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) -> CameraMetadata.CONTROL_AF_MODE_AUTO
            else -> CameraMetadata.CONTROL_AF_MODE_OFF
        }
    }

    /**
     * Largest preview no bigger than 1080p that matches the still aspect ratio - the stream
     * combination "preview + JPEG max + RAW max" is only guaranteed while the preview stays
     * within that bound.
     */
    private fun choosePreviewSize(candidates: Array<Size>?, captureSize: Size): Size {
        val options = candidates?.filter { it.width <= 1920 && it.height <= 1080 }.orEmpty()
        if (options.isEmpty()) return previewSize
        val targetRatio = captureSize.width.toFloat() / captureSize.height
        val matching = options.filter {
            abs(it.width.toFloat() / it.height - targetRatio) < 0.02f
        }
        val pool = matching.ifEmpty { options }
        return pool.maxByOrNull { it.width.toLong() * it.height } ?: previewSize
    }
}
