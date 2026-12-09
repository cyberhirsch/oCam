package com.ocam.camera

import android.media.MediaRecorder
import com.ocam.sequence.VIDEO_RATES
import com.ocam.sequence.framePeriodNs
import kotlin.math.abs
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Range
import android.util.Size
import kotlin.math.hypot
import kotlin.math.roundToInt

/** How a camera turned up, which is also roughly how likely it is to open cleanly. */
enum class LensOrigin {
    /** Advertised by getCameraIdList - the ones every app sees. */
    LISTED,

    /** A physical sub-camera of a logical multi-camera. */
    PHYSICAL,

    /** Not advertised anywhere; found by asking for the id directly. */
    HIDDEN,
}

/** How far to probe for ids the system does not advertise. */
private const val PROBE_LIMIT = 100

/**
 * A camera the app can actually open. Phones expose their extra sensors in three different ways
 * and plenty use only the last one, so all three are searched: the public id list, the physical
 * sub-cameras of a logical multi-camera, and ids that answer only when asked for by name.
 */
data class Lens(
    val id: String,
    val facing: Int,
    val focalLengthMm: Float,
    /** Diagonal-equivalent focal length on 35mm film, 0 when the sensor size is unknown. */
    val equivalent35mm: Int,
    /** Focal length relative to the default lens on the same side, e.g. 0.5x, 1x, 3x. */
    val zoom: Float,
    val origin: LensOrigin,
    val supportsRaw: Boolean,
    val supportsManualSensor: Boolean,
    /** Non-null when this looks like a helper sensor rather than a camera worth opening. */
    val warning: String? = null,
) {
    val facingLabel: String
        get() = when (facing) {
            CameraCharacteristics.LENS_FACING_FRONT -> "Front"
            CameraCharacteristics.LENS_FACING_BACK -> "Back"
            else -> "Ext"
        }

    val zoomLabel: String
        get() {
            val rounded = (zoom * 10f).roundToInt() / 10f
            return if (rounded % 1f == 0f) "${rounded.toInt()}x" else "${rounded}x"
        }

    val detailLabel: String
        get() = buildString {
            if (equivalent35mm > 0) append("${equivalent35mm}mm") else append("%.1fmm".format(focalLengthMm))
            append(" · id ").append(id)
            when (origin) {
                LensOrigin.PHYSICAL -> append(" · sub")
                LensOrigin.HIDDEN -> append(" · hidden")
                LensOrigin.LISTED -> Unit
            }
        }
}

/** Everything the UI needs to know about what this lens can be told to do. */
data class LensCapabilities(
    val isoRange: Range<Int>?,
    val exposureTimeRange: Range<Long>?,
    /** Closest focus in diopters (1/m). 0 means the lens is fixed focus. */
    val minFocusDistance: Float,
    val apertures: List<Float>,
    val supportsManualSensor: Boolean,
    val supportsManualWhiteBalance: Boolean,
    /** The CONTROL_AWB_MODE values this camera accepts - its own fixed illuminants. */
    val awbModes: Set<Int>,
    /** The DISTORTION_CORRECTION_MODE values this camera accepts. */
    val distortionModes: Set<Int>,
    /** The STATISTICS_FACE_DETECT_MODE values this camera accepts. */
    val faceDetectModes: Set<Int>,
    /** How many faces it will report at once; zero means it does not look. */
    val maxFaces: Int,
    val supportsRaw: Boolean,
    val supportsHeic: Boolean,
    val hasAutoFocus: Boolean,
    val hasFlash: Boolean,
    /** The frame rates this lens records video at, at some size or other. */
    val videoRates: List<Int> = emptyList(),
    /** The TONEMAP_MODE values this camera accepts. */
    val toneMapModes: Set<Int> = emptySet(),
    /** How many points a tone curve handed to it may have. */
    val maxCurvePoints: Int = 0,
    /** One step of the meter's compensation, in stops, and how many steps it allows either way. */
    val compensationStepEv: Float = 0f,
    val compensationRange: Range<Int>? = null,
) {
    /** Whether this camera develops a frame with a curve it is handed, rather than only its own. */
    val supportsToneCurve: Boolean
        get() = CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in toneMapModes && maxCurvePoints >= 2

    /** The named illuminants this camera offers, in the order they are shown. */
    val whiteBalancePresets: List<WhiteBalance>
        get() = WhiteBalance.entries.filter {
            it != WhiteBalance.CUSTOM && it != WhiteBalance.AUTO && it.awbMode in awbModes
        }

    val supportsAutoWhiteBalance: Boolean
        get() = CameraMetadata.CONTROL_AWB_MODE_AUTO in awbModes

    /** Whether this camera can straighten its own lens, rather than only report that it cannot. */
    val supportsUndistort: Boolean
        get() = distortionModes.any { it != CameraMetadata.DISTORTION_CORRECTION_MODE_OFF }

    /**
     * Whether this camera reports where the eyes are, rather than only where a face is. FULL
     * detection carries eye and mouth positions; SIMPLE gives a rectangle and nothing inside it.
     */
    val reportsEyes: Boolean
        get() = maxFaces > 0 &&
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL in faceDetectModes

    /** Whether focus can be put on a face at all - with eyes if it has them, the face if not. */
    val supportsFaceFocus: Boolean
        get() = hasAutoFocus && maxFaces > 0 && faceDetectModes.any {
            it != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
        }

    /** The best face detection this camera offers. */
    val bestFaceDetectMode: Int
        get() = when {
            reportsEyes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE in faceDetectModes ->
                CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
            else -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
        }

    val supportsManualIso: Boolean get() = supportsManualSensor && isoRange != null
    val supportsManualShutter: Boolean get() = supportsManualSensor && exposureTimeRange != null
    val supportsManualFocus: Boolean get() = minFocusDistance > 0f
    val supportsManualAperture: Boolean get() = apertures.size > 1

    companion object {
        val EMPTY = LensCapabilities(
            isoRange = null,
            exposureTimeRange = null,
            minFocusDistance = 0f,
            apertures = emptyList(),
            supportsManualSensor = false,
            supportsManualWhiteBalance = false,
            awbModes = emptySet(),
            distortionModes = emptySet(),
            faceDetectModes = emptySet(),
            maxFaces = 0,
            supportsRaw = false,
            supportsHeic = false,
            hasAutoFocus = false,
            hasFlash = false,
        )
    }
}

fun CameraCharacteristics.hasCapability(capability: Int): Boolean =
    get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(capability) == true

fun CameraCharacteristics.capabilities(): LensCapabilities {
    val afModes = get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
    return LensCapabilities(
        isoRange = get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
        exposureTimeRange = get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
        minFocusDistance = get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
        apertures = get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList().orEmpty(),
        supportsManualSensor = hasCapability(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
        ),
        supportsManualWhiteBalance = hasCapability(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING
        ),
        awbModes = get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            ?.toList()?.toSet().orEmpty(),
        distortionModes = get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
            ?.toList()?.toSet().orEmpty(),
        faceDetectModes = get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
            ?.toList()?.toSet().orEmpty(),
        maxFaces = get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0,
        supportsRaw = hasCapability(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
            rawSize() != null,
        supportsHeic = supportsHeic(),
        hasAutoFocus = afModes.any { it != CameraMetadata.CONTROL_AF_MODE_OFF },
        hasFlash = get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
        videoRates = VIDEO_RATES.filter { fps -> videoSizes().any { keepsUp(it, fps) } },
        toneMapModes = get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
            ?.toList()?.toSet().orEmpty(),
        maxCurvePoints = get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0,
        compensationStepEv = get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f,
        compensationRange = get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE),
    )
}

/**
 * The sizes video is recorded at, largest first: 4K, then 1080p, then whatever is left - all 16:9
 * where the lens has it, which is the shape a video is expected to have.
 */
fun CameraCharacteristics.videoSizes(): List<Size> {
    val all = runCatching { streamMap()?.getOutputSizes(MediaRecorder::class.java) }.getOrNull()
        ?.filter { it.width <= 3840 && it.height <= 2160 }
        .orEmpty()
    val wide = all.filter { abs(it.width.toFloat() / it.height - 16f / 9f) < 0.02f }.ifEmpty { all }
    fun largest(sizes: List<Size>) = sizes.maxByOrNull { it.width.toLong() * it.height }
    return listOfNotNull(
        largest(wide),
        largest(wide.filter { it.width <= 1920 && it.height <= 1080 }),
        largest(wide.filter { it.width <= 1280 && it.height <= 720 }),
    ).distinct()
}

/** Whether frames of this size can come [fps] times a second. */
private fun CameraCharacteristics.keepsUp(size: Size, fps: Int): Boolean {
    val shortest = runCatching {
        streamMap()?.getOutputMinFrameDuration(MediaRecorder::class.java, size)
    }.getOrNull() ?: 0L
    // A camera that says nothing is taken at its word for the ordinary rates only.
    return if (shortest <= 0L) fps <= 30 else shortest <= framePeriodNs(fps) + 100_000L
}

/** The largest size this lens records at [fps], or its smallest if none keeps up. */
fun CameraCharacteristics.videoSize(fps: Int): Size? {
    val sizes = videoSizes()
    return sizes.firstOrNull { keepsUp(it, fps) } ?: sizes.lastOrNull()
}

fun CameraCharacteristics.streamMap(): StreamConfigurationMap? =
    get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

fun CameraCharacteristics.rawSize(): Size? =
    streamMap()?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }

fun CameraCharacteristics.jpegSize(): Size? = stillSize(ImageFormat.JPEG)

fun CameraCharacteristics.stillSize(format: Int): Size? =
    runCatching { streamMap()?.getOutputSizes(format) }.getOrNull()
        ?.maxByOrNull { it.width.toLong() * it.height }

/** Whether the camera itself can encode HEIC; not every device's firmware offers it. */
fun CameraCharacteristics.supportsHeic(): Boolean = stillSize(ImageFormat.HEIC) != null

/**
 * Every openable camera on the device, main lenses first and then the physical sub-cameras that
 * a logical camera hides. Cameras that are not backward compatible (depth/IR helpers) are skipped
 * because they cannot serve a preview.
 */
fun enumerateLenses(manager: CameraManager): List<Lens> {
    val found = LinkedHashMap<String, Pair<CameraCharacteristics, LensOrigin>>()

    fun consider(id: String, origin: LensOrigin) {
        if (found.containsKey(id)) return
        val characteristics =
            runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return
        if (characteristics.skipReason(origin) != null) return
        found[id] = characteristics to origin
    }

    // 1. What the system advertises - usually just one camera per side.
    val topLevelIds = runCatching { manager.cameraIdList }.getOrDefault(emptyArray())
    topLevelIds.forEach { consider(it, LensOrigin.LISTED) }

    // 2. Physical sub-cameras, on the devices that declare a logical multi-camera.
    for (id in topLevelIds) {
        val logical = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
        runCatching { logical.physicalCameraIds }.getOrDefault(emptySet())
            .forEach { consider(it, LensOrigin.PHYSICAL) }
    }

    // 3. The ones the system hides. Plenty of phones keep their extra sensors out of
    //    getCameraIdList() and out of any logical camera: the id answers only if asked for
    //    directly. Probing is the only way to find them.
    for (id in 0 until PROBE_LIMIT) consider(id.toString(), LensOrigin.HIDDEN)

    val raw = found.map { (id, entry) ->
        val (characteristics, origin) = entry
        val focal = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.minOrNull() ?: 0f
        Lens(
            id = id,
            facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_EXTERNAL,
            focalLengthMm = focal,
            equivalent35mm = characteristics.equivalent35mm(focal),
            zoom = 1f,
            origin = origin,
            supportsRaw = characteristics.hasCapability(
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW
            ) && characteristics.rawSize() != null,
            supportsManualSensor = characteristics.hasCapability(
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
            ),
            warning = characteristics.helperSensorWarning(),
        )
    }

    // The first camera the system lists for a side is its default lens, so everything else is
    // expressed as a zoom factor against that one - which is how phone cameras are labelled.
    return raw
        .map { lens ->
            val reference = raw.firstOrNull { it.facing == lens.facing }
            val referenceFocal = reference?.equivalent35mm?.takeIf { it > 0 }
                ?: reference?.focalLengthMm?.takeIf { it > 0f }?.roundToInt()
            val own = lens.equivalent35mm.takeIf { it > 0 }
                ?: lens.focalLengthMm.takeIf { it > 0f }?.roundToInt()
            if (referenceFocal != null && own != null) {
                lens.copy(zoom = own.toFloat() / referenceFocal.toFloat())
            } else {
                lens
            }
        }
        .sortedWith(compareBy({ facingOrder(it.facing) }, { it.zoom }, { it.id }))
}

/**
 * Why this camera is not offered, or null when it is.
 *
 * How hard the test is depends on how the camera was found. One the system advertises is one the
 * system means for apps, so it is taken at its word unless it says outright that it is something
 * else. One found only by probing ids has made no such claim, and on these phones that is where
 * the depth and assist sensors live - the ones that take the camera service down with them - so
 * it has to look like a photo camera before it is offered: a real focal length, no depth or
 * motion-tracking role, and an image big enough to be a picture.
 */
fun CameraCharacteristics.skipReason(origin: LensOrigin): String? {
    if (!hasCapability(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) {
        return "not backward compatible"
    }
    if (streamMap() == null) return "no stream map"
    // Reserved for privileged apps: a normal app is not allowed to open it, and some firmware
    // handles the refusal badly.
    if (hasCapability(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA)) {
        return "reserved for system apps"
    }
    // An infrared sensor is not a photo camera, whatever else it claims.
    if (get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ==
        CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_NIR
    ) {
        return "infrared sensor"
    }
    // Nothing that cannot produce a still image is a camera for this app's purposes.
    val jpeg = jpegSize() ?: return "no still image output"

    if (origin != LensOrigin.HIDDEN) return null

    if (hasCapability(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT)) {
        return "hidden and reports itself as a depth sensor"
    }
    if (hasCapability(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING)) {
        return "hidden and reports itself as a motion tracking sensor"
    }
    if (get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.isNotEmpty() != true) {
        return "hidden and reports no focal length"
    }
    // Even a phone's macro camera is a couple of megapixels; an assist sensor is a fraction of one.
    if (jpeg.width.toLong() * jpeg.height < 1_500_000L) {
        return "hidden and its largest image is only ${jpeg.width}x${jpeg.height}"
    }
    return null
}

/**
 * Softer signals: these lenses are still offered, because the guesses are not certain enough to
 * hide a camera someone might want, but they are worth a warning before opening.
 */
private fun CameraCharacteristics.helperSensorWarning(): String? {
    if (hasCapability(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT)) {
        return "reports itself as a depth sensor"
    }
    if (hasCapability(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING)) {
        return "reports itself as a motion tracking sensor"
    }
    val jpeg = jpegSize() ?: return null
    if (jpeg.width.toLong() * jpeg.height < 1_000_000L) {
        return "largest image is only ${jpeg.width}x${jpeg.height}"
    }
    return null
}

private fun CameraCharacteristics.equivalent35mm(focalLengthMm: Float): Int {
    val sensor = get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0
    val diagonal = hypot(sensor.width, sensor.height)
    if (diagonal <= 0f || focalLengthMm <= 0f) return 0
    return (focalLengthMm * 43.267f / diagonal).roundToInt()
}

private fun facingOrder(facing: Int): Int = when (facing) {
    CameraCharacteristics.LENS_FACING_BACK -> 0
    CameraCharacteristics.LENS_FACING_FRONT -> 1
    else -> 2
}
