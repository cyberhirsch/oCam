package com.ocam.ui

import android.view.Surface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ocam.CameraUiState
import com.ocam.CameraViewModel
import com.ocam.camera.GridMode
import com.ocam.camera.VolumeKeys
import com.ocam.camera.WhiteBalance
import com.ocam.camera.isoStops
import com.ocam.camera.kelvinStops
import com.ocam.camera.nearestStop
import kotlin.math.roundToInt
import com.ocam.camera.shutterStopsNs
import com.ocam.sequence.LAPSE_SECONDS
import com.ocam.sequence.SHUTTER_ANGLES
import com.ocam.sequence.PanoramaKind
import com.ocam.sequence.SequenceMode
import com.ocam.sequence.angleExposureNs
import com.ocam.sequence.exposureAngle
import com.ocam.sequence.formatAngle
import com.ocam.sequence.framePeriodNs
import java.util.Locale

// The cinema monitor: values across the top of the picture, a solid column of tools around a red
// shutter, and the modes as tabs at the edge. Blue marks what is chosen, red what is running.

internal val CinemaBlue = Color(0xFF1F7FD6)
internal val CinemaInk = Color(0xFF4AA8FF)
private val CinemaTile = Color(0xFF12324F)
internal val CinemaRed = Color(0xFFFF2A1F)
internal val ToolGround = Color(0xFF0B0B0C)
internal val ModeGround = Color(0xFF161719)
private val PanelGround = Color(0xB826262A)
private val PanelEdge = Color(0x73FFFFFF)
private val StripGround = Color(0xE60C0C0D)
private val Idle = Color(0xFFC8C9CB)

/** A value along the top that opens its presets. */
enum class ValueKind(val label: String) {
    LENS("LENS"),
    SPEED("SHUTTER"),
    ISO("ISO"),
    WHITE("WB"),
    FOCUS("FOCUS"),
    /**
     * What a mode has beside its shutter: frames a second in video, seconds between pictures in a
     * timelapse, and which kind of panorama in PANO.
     */
    RATE("FPS"),
}

internal fun modeTitle(mode: SequenceMode): String = when (mode) {
    SequenceMode.OFF -> "Photo"
    SequenceMode.HDR -> "HDR"
    SequenceMode.VIDEO -> "Video"
    SequenceMode.PANO -> "Pano"
    SequenceMode.PAINT -> "Paint"
    SequenceMode.BULB -> "Bulb"
    SequenceMode.LONG -> "Long"
    SequenceMode.TRAILS -> "Trails"
    SequenceMode.LAPSE -> "Lapse"
}

/** Line drawings on a 24 unit square, as in the mock-ups. */
private fun modeIcon(mode: SequenceMode): String = when (mode) {
    SequenceMode.OFF -> "M4 8h4l2-3h4l2 3h4v11H4z M12 10.5a3.2 3.2 0 1 0 0 6.4a3.2 3.2 0 1 0 0-6.4"
    SequenceMode.HDR -> "M4 9h12v11H4z M8 9V5h12v11h-4"
    SequenceMode.VIDEO -> "M3 7h12v10H3z M15 10.5l6-3v9l-6-3"
    SequenceMode.PANO -> "M3 7q9 3 18 0v10q-9-3-18 0z"
    SequenceMode.PAINT -> "M4 18c3-9 6 5 8-3s5-9 8-9"
    SequenceMode.BULB -> "M9 17h6 M10 20h4 M9 17c0-3-3-4-3-8a6 6 0 0 1 12 0c0 4-3 5-3 8"
    SequenceMode.LONG -> "M12 4a8 8 0 1 0 0 16a8 8 0 1 0 0-16 M12 8v4l3 2"
    SequenceMode.TRAILS -> "M3 19a9 9 0 0 1 18 0 M7 19a5 5 0 0 1 10 0 M11 19a1 1 0 0 1 2 0"
    SequenceMode.LAPSE -> "M8 3h8 M8 21h8 M9 3c0 5 6 6 6 9s-6 4-6 9 M15 3c0 5-6 6-6 9s6 4 6 9"
}

private const val ICON_GRID = "M4 8V4h4 M16 4h4v4 M20 16v4h-4 M8 20H4v-4"
private const val ICON_EYE = "M3 12s3.5-6 9-6 9 6 9 6-3.5 6-9 6-9-6-9-6z M12 9.5a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5"
private const val ICON_MAG = "M10.5 4a6.5 6.5 0 1 0 0 13a6.5 6.5 0 1 0 0-13 M15.5 15.5L21 21 M10.5 8v5 M8 10.5h5"
private const val ICON_QR = "M4 4h6v6H4z M14 4h6v6h-6z M4 14h6v6H4z M14 14h2v2h-2z M18 18h2v2h-2z"
private const val ICON_TORCH = "M8 3h8v3l-2.5 3.5V21h-3V9.5L8 6z M8 6h8 M12 13v2"
private const val ICON_FLIP = "M4 11a8 8 0 0 1 14.5-4 M19 3v4h-4 M20 13a8 8 0 0 1-14.5 4 M5 21v-4h4"
private const val ICON_SETTINGS = "M12 8.5a3.5 3.5 0 1 0 0 7a3.5 3.5 0 1 0 0-7 M12 3v3 M12 18v3 M3 12h3 M18 12h3 " +
    "M5.6 5.6l2.1 2.1 M16.3 16.3l2.1 2.1 M5.6 18.4l2.1-2.1 M16.3 7.7l2.1-2.1"

@Composable
fun LineIcon(path: String, color: Color, modifier: Modifier = Modifier, size: Dp = 22.dp) {
    val parsed = remember(path) { PathParser().parsePathString(path).toPath() }
    Canvas(modifier = modifier.size(size)) {
        val scale = this.size.minDimension / 24f
        withTransform({ scale(scale, scale, Offset.Zero) }) {
            drawPath(
                parsed, color,
                style = Stroke(width = 1.6f, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}

/** Sensor time as a timecode, at 24 frames to the second. */
private fun timecode(nanos: Long): String {
    val seconds = nanos / 1_000_000_000L
    val frames = (nanos % 1_000_000_000L) * 24 / 1_000_000_000L
    return String.format(
        Locale.US, "%02d:%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60, frames,
    )
}

/**
 * The values across the top. Upright they take a row and the counter sits under them; on its side
 * the counter goes between them, as on a monitor.
 */
@Composable
fun ValueBar(
    state: CameraUiState,
    viewModel: CameraViewModel,
    open: ValueKind?,
    onOpen: (ValueKind) -> Unit,
    wide: Boolean,
    modifier: Modifier = Modifier,
    /** Room for the status bar and the cutout, inside the shade so that it runs to the edge. */
    inset: Modifier = Modifier,
) {
    val caps = state.capabilities
    val lens = state.selectedLens
    val settings = state.settings
    @Composable
    fun RowScope.Cell(kind: ValueKind, value: String, available: Boolean, auto: Boolean = false) {
        ValueCell(
            // "A" marks a value the camera is setting by itself.
            label = if (auto) "${kind.label} A" else kind.label,
            value = value,
            chosen = open == kind,
            available = available,
            onClick = { onOpen(kind) },
        )
    }
    val iris = formatAperture(state.liveAperture ?: state.settings.aperture)?.removePrefix("f/")?.let { "f$it" } ?: "--"

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xB0000000), Color.Transparent)))
            .then(inset)
            .padding(start = 10.dp, end = 8.dp, bottom = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Cell(ValueKind.LENS, lens?.let { state.lensLabel(it) } ?: "--", state.visibleLenses.size > 1)
            // With both handed over the camera's own meter runs, and only it knows the values.
            val shutter = if (settings.autoExposure) state.liveExposureNs ?: settings.exposureTimeNs
            else settings.exposureTimeNs
            val iso = if (settings.autoExposure) state.liveIso ?: settings.iso else settings.iso
            // Video counts its shutter in degrees of the frame, a timelapse in degrees of its
            // interval; either way the cell beside it says how often.
            val mode = state.sequenceMode
            val options = state.sequenceOptions
            when {
                mode.video -> {
                    val angle = if (settings.autoShutter) {
                        exposureAngle(shutter, framePeriodNs(options.videoFps)).roundToInt().toFloat()
                    } else {
                        options.videoAngle
                    }
                    Cell(ValueKind.SPEED, formatAngle(angle), caps.supportsManualShutter, settings.autoShutter)
                    ValueCell(
                        label = "FPS", value = options.videoFps.toString(),
                        chosen = open == ValueKind.RATE, available = true,
                        onClick = { onOpen(ValueKind.RATE) },
                    )
                }
                mode.timelapse -> {
                    Cell(ValueKind.SPEED, formatAngle(options.lapseAngle), true)
                    ValueCell(
                        label = "EVERY", value = "${options.lapseSeconds}s",
                        chosen = open == ValueKind.RATE, available = true,
                        onClick = { onOpen(ValueKind.RATE) },
                    )
                }
                mode.panorama -> {
                    Cell(ValueKind.SPEED, formatShutter(shutter), caps.supportsManualShutter, settings.autoShutter)
                    ValueCell(
                        label = "KIND", value = options.panoKind.label,
                        chosen = open == ValueKind.RATE, available = true,
                        onClick = { onOpen(ValueKind.RATE) },
                    )
                }
                else -> {
                    Cell(ValueKind.SPEED, formatShutter(shutter), caps.supportsManualShutter, settings.autoShutter)
                    ValueCell(label = "IRIS", value = iris, chosen = false, available = false, onClick = null)
                }
            }
            if (wide) Counter(state, viewModel, Modifier.weight(1f))
            Cell(ValueKind.ISO, iso.toString(), caps.supportsManualIso, settings.autoIso)
            Cell(ValueKind.WHITE, whiteBalanceLabel(state), true, settings.whiteBalance == WhiteBalance.AUTO)
            Cell(
                ValueKind.FOCUS, focusLabel(state),
                caps.supportsManualFocus || caps.hasAutoFocus, settings.autoFocus,
            )
            if (wide) {
                FlipButton(state, viewModel)
                TorchButton(state, viewModel)
                FormatBadge(state, viewModel, Modifier.padding(top = 2.dp))
            }
        }
        if (!wide) {
            Box(modifier = Modifier.fillMaxWidth()) {
                FlipButton(state, viewModel, Modifier.align(Alignment.CenterStart))
                Counter(state, viewModel, Modifier.align(Alignment.Center))
                Row(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TorchButton(state, viewModel)
                    FormatBadge(state, viewModel)
                }
            }
        }
    }
}

/** A small drawing among the values that does one thing when tapped. */
@Composable
private fun BarIcon(
    path: String,
    description: String,
    ink: Color,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .size(44.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { LineIcon(path, if (enabled) ink else Color(0x55FFFFFF)) }
}

/** Turns to the phone's other side, and the lens last used there. */
@Composable
private fun FlipButton(state: CameraUiState, viewModel: CameraViewModel, modifier: Modifier = Modifier) {
    val facing = state.selectedLens?.facing
    val free = !state.busy && state.sequence == null && state.countdown == null
    BarIcon(
        path = ICON_FLIP,
        description = "Front or back camera",
        ink = Color.White,
        enabled = free && state.visibleLenses.any { it.facing != facing },
        modifier = modifier,
        onClick = viewModel::flipCamera,
    )
}

/** The lamp beside the lens, lit while this is yellow. */
@Composable
private fun TorchButton(state: CameraUiState, viewModel: CameraViewModel, modifier: Modifier = Modifier) {
    BarIcon(
        path = ICON_TORCH,
        description = "Flashlight",
        ink = if (state.settings.torch) TorchLit else Color.White,
        enabled = state.capabilities.hasFlash,
        modifier = modifier,
        onClick = viewModel::toggleTorch,
    )
}

/**
 * Tiny marks at the edge of the screen beside the volume keys, saying what each one does: a ring
 * for a photo, a red dot for recording. The keys are taken to be on the phone's right edge with
 * up nearer the top, which is where most phones have them.
 */
@Composable
fun KeyMarks(keys: VolumeKeys, rotation: Int, modifier: Modifier = Modifier) {
    if (keys == VolumeKeys.OFF) return
    Canvas(modifier = modifier.fillMaxSize()) {
        val inset = 7.dp.toPx()
        val gap = 26.dp.toPx()
        val radius = 3.5.dp.toPx()
        val line = Stroke(1.5.dp.toPx())
        val sideways = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        val middle = (if (sideways) size.width else size.height) * KEY_POSITION
        // [along] runs down the phone's right edge from its top, wherever that edge now is.
        fun at(along: Float): Offset = when (rotation) {
            Surface.ROTATION_90 -> Offset(along, inset)
            Surface.ROTATION_270 -> Offset(size.width - along, size.height - inset)
            else -> Offset(size.width - inset, along)
        }
        val up = at(middle - gap)
        val down = at(middle + gap)
        listOf(up, down).forEach { drawCircle(Color(0x99000000), radius + 2.dp.toPx(), it) }
        drawCircle(Color.White, radius, up, style = line)
        if (keys == VolumeKeys.SPLIT) drawCircle(CinemaRed, radius, down)
        else drawCircle(Color.White, radius, down, style = line)
    }
}

/** How far down the phone's edge the volume keys are taken to sit. */
private const val KEY_POSITION = 0.30f

private val TorchLit = Color(0xFFFFD54A)

/** The patch focus is following since it was tapped. */
@Composable
fun FocusMark(point: Pair<Float, Float>, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val half = 22.dp.toPx()
        val centre = Offset(point.first * size.width, point.second * size.height)
        drawRect(
            color = Color.White,
            topLeft = Offset(centre.x - half, centre.y - half),
            size = Size(half * 2, half * 2),
            style = Stroke(1.5.dp.toPx()),
        )
        drawCircle(Color.White, 1.5.dp.toPx(), centre)
    }
}

@Composable
private fun ValueCell(label: String, value: String, chosen: Boolean, available: Boolean, onClick: (() -> Unit)?) {
    val colour = when {
        chosen -> CinemaInk
        available -> Color.White
        else -> Color(0xA6FFFFFF)
    }
    Column(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(4.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .semantics { contentDescription = "$label $value" },
    ) {
        Text(text = label, color = colour, fontSize = 10.sp, fontWeight = FontWeight.Medium)
        Text(text = value, color = colour, fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

/** The mode in blue over the time the run has gathered, red while it runs. */
@Composable
private fun Counter(state: CameraUiState, viewModel: CameraViewModel, modifier: Modifier = Modifier) {
    val run = state.sequence
    Column(
        modifier = modifier
            // Hidden on purpose: a long press is out of the way in normal use, and the report is
            // only ever needed when something has gone wrong.
            .pointerInput(Unit) { detectTapGestures(onLongPress = { viewModel.openDiagnostics() }) },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = modeTitle(state.sequenceMode),
            color = Color.White,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .padding(top = 4.dp)
                .background(CinemaBlue, RoundedCornerShape(2.dp))
                .padding(horizontal = 12.dp, vertical = 1.dp),
        )
        Text(
            text = timecode(run?.exposedNs ?: 0L),
            color = if (run != null) CinemaRed else Color.White,
            fontSize = 26.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** A run writes a JPEG whatever this is set to, so while one is chosen it says that and rests. */
@Composable
private fun FormatBadge(state: CameraUiState, viewModel: CameraViewModel, modifier: Modifier = Modifier) {
    val single = state.sequenceMode == SequenceMode.OFF
    val label = when {
        single -> state.settings.format.label
        state.sequenceMode.timelapse || state.sequenceMode.video -> "MP4"
        else -> "JPEG"
    }
    Box(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clickable(enabled = single, onClick = viewModel::cycleFormat)
            .padding(horizontal = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (single) Color.White else Color(0x99FFFFFF),
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .border(1.dp, if (single) Color.White else Color(0x66FFFFFF), RoundedCornerShape(3.dp))
                .padding(horizontal = 5.dp, vertical = 3.dp),
        )
    }
}

private fun whiteBalanceLabel(state: CameraUiState): String {
    val settings = state.settings
    return when (settings.whiteBalance) {
        WhiteBalance.CUSTOM -> formatKelvin(settings.kelvin)
        WhiteBalance.AUTO -> "AUTO"
        else -> formatKelvin(settings.whiteBalance.kelvin)
    }
}

private fun focusLabel(state: CameraUiState): String = when {
    state.settings.autoFocus -> state.liveFocusDiopters?.let(::formatFocus)
        ?: if (state.settings.eyeFocus) "eye" else "track"
    !state.capabilities.supportsManualFocus -> "fixed"
    else -> formatFocus(state.settings.focusDiopters)
}

/** The presets of the value that was tapped, in a strip over the picture. Every one is a single tap. */
@Composable
fun PresetStrip(state: CameraUiState, viewModel: CameraViewModel, kind: ValueKind, modifier: Modifier = Modifier) {
    val caps = state.capabilities
    val settings = state.settings
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(StripGround)
            // On its side the camera's cutout is at one end; the ground runs under it, the scale does not.
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .height(48.dp),
    ) {
        when (kind) {
            ValueKind.FOCUS -> Row(
                modifier = Modifier.fillMaxSize().padding(start = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("âˆž", color = Idle, fontSize = 13.sp)
                val closest = caps.minFocusDistance
                // While the lens is searching by itself the slider shows where it has got to, and
                // moving it takes focus back.
                val distance = if (settings.autoFocus) state.liveFocusDiopters ?: settings.focusDiopters
                else settings.focusDiopters
                ThinSlider(
                    progress = if (closest > 0f) (distance / closest).coerceIn(0f, 1f) else 0f,
                    enabled = caps.supportsManualFocus,
                    onProgress = { viewModel.setFocusDiopters(it * closest) },
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                )
                Text(
                    text = if (closest > 0f) formatFocus(closest) else "--",
                    color = Idle,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(end = 8.dp),
                )
                Chip("AUTO", settings.autoFocus, viewModel::setFocusAuto)
            }
            ValueKind.LENS -> Chips(
                labels = state.visibleLenses.map { lens ->
                    state.lensLabel(lens) + if (lens.warning != null || lens.id in state.troubled) " !" else ""
                },
                selected = state.visibleLenses.indexOfFirst { it.id == state.selectedLensId },
                onPick = { viewModel.selectLens(state.visibleLenses[it].id) },
            )
            ValueKind.ISO -> {
                val range = caps.isoRange
                if (range == null || !caps.supportsManualIso) {
                    StripNote("This lens sets its own sensitivity")
                } else {
                    val stops = remember(range) { isoStops(range.lower, range.upper) }
                    StopSlider(
                        low = stops.first().toString(),
                        high = stops.last().toString(),
                        count = stops.size,
                        index = nearestStop(stops, (state.liveIso?.takeIf { settings.autoIso } ?: settings.iso).toDouble()),
                        auto = settings.autoIso,
                        onIndex = { viewModel.setIso(stops[it]) },
                        onAuto = { if (settings.autoIso) viewModel.setIso(settings.iso) else viewModel.setAutoIso() },
                    )
                }
            }
            ValueKind.SPEED -> {
                val range = caps.exposureTimeRange
                val options = state.sequenceOptions
                val angles = SHUTTER_ANGLES
                if (state.sequenceMode.timelapse) {
                    // Part of each interval, and what that comes to in seconds.
                    val gathered = angleExposureNs(options.lapseAngle, options.lapseSeconds * 1_000_000_000L)
                    StopSlider(
                        low = formatAngle(angles.first()),
                        high = formatAngle(angles.last()),
                        count = angles.size,
                        index = nearestStop(angles, options.lapseAngle.toDouble()),
                        auto = false,
                        onIndex = { viewModel.setShutterAngle(angles[it]) },
                        onAuto = null,
                        info = formatSeconds(gathered),
                    )
                } else if (state.sequenceMode.video && range != null && caps.supportsManualShutter) {
                    val period = framePeriodNs(options.videoFps)
                    val exposure = state.liveExposureNs?.takeIf { settings.autoShutter }
                        ?: angleExposureNs(options.videoAngle, period)
                    StopSlider(
                        low = formatAngle(angles.first()),
                        high = formatAngle(angles.last()),
                        count = angles.size,
                        index = nearestStop(angles, exposureAngle(exposure, period).toDouble()),
                        auto = settings.autoShutter,
                        onIndex = { viewModel.setShutterAngle(angles[it]) },
                        onAuto = {
                            if (settings.autoShutter) viewModel.setShutterAngle(options.videoAngle)
                            else viewModel.setAutoShutter()
                        },
                        info = formatShutter(exposure),
                    )
                } else if (range == null || !caps.supportsManualShutter) {
                    StripNote("This lens sets its own shutter")
                } else {
                    val stops = remember(range) { shutterStopsNs(range.lower, range.upper) }
                    StopSlider(
                        low = formatShutter(stops.first()),
                        high = formatShutter(stops.last()),
                        count = stops.size,
                        index = nearestStop(stops, (state.liveExposureNs?.takeIf { settings.autoShutter } ?: settings.exposureTimeNs).toDouble()),
                        auto = settings.autoShutter,
                        onIndex = { viewModel.setExposureTime(stops[it]) },
                        onAuto = {
                            if (settings.autoShutter) viewModel.setExposureTime(settings.exposureTimeNs)
                            else viewModel.setAutoShutter()
                        },
                    )
                }
            }
            ValueKind.RATE -> {
                val options = state.sequenceOptions
                when {
                    state.sequenceMode.video -> {
                        val rates = caps.videoRates.ifEmpty { listOf(24, 25, 30) }
                        Chips(
                            labels = rates.map { "$it" },
                            selected = rates.indexOf(options.videoFps),
                            onPick = { viewModel.setVideoFps(rates[it]) },
                        )
                    }
                    state.sequenceMode.timelapse -> Chips(
                        labels = LAPSE_SECONDS.map { "${it}s" },
                        selected = LAPSE_SECONDS.indexOf(options.lapseSeconds),
                        onPick = { viewModel.setLapseSeconds(LAPSE_SECONDS[it]) },
                    )
                    state.sequenceMode.panorama -> {
                        val kinds = PanoramaKind.entries
                        Chips(
                            labels = kinds.map {
                                when (it) {
                                    PanoramaKind.CYLINDER -> "CYLINDER"
                                    PanoramaKind.SPHERE -> "SPHERE · HDRI"
                                }
                            },
                            selected = kinds.indexOf(options.panoKind),
                            onPick = { viewModel.setPanoramaKind(kinds[it]) },
                        )
                    }
                    else -> StripNote("Only video, a timelapse and a panorama have this")
                }
            }
            ValueKind.WHITE -> {
                // Laid out like the other scales: temperatures of our own on the slider, then the two
                // lights the camera knows by name, then AUTO.
                val kelvins = remember { kelvinStops(2500, 10000) }
                val manual = caps.supportsManualWhiteBalance
                val custom = settings.whiteBalance == WhiteBalance.CUSTOM
                val last = kelvins.lastIndex
                // On a named light or on AUTO the slider rests at that light's temperature.
                val index = nearestStop(
                    kelvins,
                    (if (custom) settings.kelvin else settings.whiteBalance.kelvin).toDouble(),
                )
                Row(
                    modifier = Modifier.fillMaxSize().padding(start = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(formatKelvin(kelvins.first()), color = Idle, fontSize = 13.sp)
                    ThinSlider(
                        progress = index / last.toFloat(),
                        enabled = manual,
                        onProgress = {
                            val picked = (it * last).roundToInt().coerceIn(0, last)
                            if (!custom || picked != index) viewModel.setKelvin(kelvins[picked])
                        },
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                    )
                    Text(
                        formatKelvin(kelvins.last()),
                        color = Idle,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    for (light in listOf(WhiteBalance.DAYLIGHT, WhiteBalance.TUNGSTEN)) {
                        if (light in caps.whiteBalancePresets) {
                            Chip(light.label, settings.whiteBalance == light) { viewModel.setWhiteBalance(light) }
                        }
                    }
                    if (caps.supportsAutoWhiteBalance) {
                        val auto = settings.whiteBalance == WhiteBalance.AUTO
                        Chip("AUTO", auto) {
                            // A second tap takes it back, as on the other scales.
                            if (auto && manual) viewModel.setKelvin(settings.kelvin)
                            else viewModel.setWhiteBalance(WhiteBalance.AUTO)
                        }
                    }
                }
            }
        }
    }
}

/** A scale as wide as the screen, laid out like focus: its two ends, a slider between, AUTO last. */
@Composable
private fun StopSlider(
    low: String,
    high: String,
    count: Int,
    index: Int,
    auto: Boolean,
    onIndex: (Int) -> Unit,
    /** Null for a scale the camera cannot be handed. */
    onAuto: (() -> Unit)?,
    /** What the value chosen comes to, where the scale itself does not say. */
    info: String? = null,
) {
    val last = (count - 1).coerceAtLeast(1)
    Row(
        modifier = Modifier.fillMaxSize().padding(start = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(low, color = Idle, fontSize = 13.sp)
        ThinSlider(
            progress = index / last.toFloat(),
            enabled = true,
            onProgress = {
                val picked = (it * last).roundToInt().coerceIn(0, count - 1)
                if (auto || picked != index) onIndex(picked)
            },
            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
        )
        Text(high, color = Idle, fontSize = 13.sp, modifier = Modifier.padding(end = 8.dp))
        if (info != null) {
            Text(
                info, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(end = 10.dp),
            )
        }
        if (onAuto != null) Chip("AUTO", auto, onAuto)
    }
}

@Composable
private fun Chips(labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
    // Opens with the chosen one in view rather than at the start of a long list.
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (selected - 3).coerceAtLeast(0))
    LazyRow(state = list, modifier = Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        itemsIndexed(labels) { index, label -> Chip(label, index == selected) { onPick(index) } }
    }
}

@Composable
private fun Chip(label: String, on: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .widthIn(min = 54.dp)
            .background(if (on) Color(0xFFE8E8E8) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (on) Color(0xFF111111) else Idle,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun StripNote(text: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = Idle, fontSize = 12.sp)
    }
}

/** The histogram and the meter, each on its own small panel in a bottom corner of the picture. */
@Composable
fun ScopePanel(content: @Composable () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(5.dp)
    Box(
        modifier = modifier
            .width(128.dp)
            .clip(shape)
            .background(PanelGround)
            .border(1.dp, PanelEdge, shape)
            .padding(5.dp),
    ) { content() }
}

/** A tool beside the shutter: an icon, blue while it is on. */
@Composable
private fun Tool(
    path: String,
    description: String,
    active: Boolean,
    size: Dp,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) CinemaTile else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        LineIcon(
            path = path,
            color = when {
                !enabled -> Color(0x40FFFFFF)
                active -> CinemaInk
                else -> Color.White
            },
        )
    }
}

/** The tools either side of the shutter, as a row upright and a column on its side. */
@Composable
fun ToolStrip(
    state: CameraUiState,
    viewModel: CameraViewModel,
    vertical: Boolean,
    review: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (vertical) {
        // Six tools and the shutter need 360 dp. A phone on its side may have less, so they give
        // up a little size each rather than lose the ones at the ends.
        BoxWithConstraints(modifier = modifier.background(ToolGround)) {
            val shutter = if (maxHeight < 372.dp) 60.dp else 72.dp
            val tool = ((maxHeight - shutter) / 6).coerceIn(38.dp, 48.dp)
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.SpaceEvenly,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) { Tools(state, viewModel, tool, shutter, review) }
        }
    } else {
        Row(
            modifier = modifier.background(ToolGround),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) { Tools(state, viewModel, 48.dp, 72.dp, review) }
    }
}

@Composable
private fun Tools(
    state: CameraUiState,
    viewModel: CameraViewModel,
    tool: Dp,
    shutter: Dp,
    review: @Composable () -> Unit,
) {
    val caps = state.capabilities
    val items: List<@Composable () -> Unit> = listOf(
        {
            Tool(ICON_GRID, "Grid", state.aids.grid != GridMode.OFF, tool) {
                val grids = GridMode.entries
                viewModel.updateAids { it.copy(grid = grids[(grids.indexOf(it.grid) + 1) % grids.size]) }
            }
        },
        {
            Tool(ICON_EYE, "Eye focus", state.settings.eyeFocus, tool, enabled = caps.supportsFaceFocus) {
                viewModel.toggleEyeFocus()
            }
        },
        {
            CinemaShutter(
                busy = state.busy || state.countdown != null,
                enabled = state.selectedLensId != null,
                running = state.sequence != null,
                onClick = viewModel::shutter,
                diameter = shutter,
            )
        },
        { Tool(ICON_MAG, "Magnifier", state.magnify, tool, onClick = viewModel::toggleMagnify) },
        { Tool(ICON_QR, "Read a QR code", state.qrScan, tool, onClick = viewModel::toggleQrScan) },
        { Box(modifier = Modifier.size(tool), contentAlignment = Alignment.Center) { review() } },
    )
    items.forEach { it() }
}

/** A grey ring round a red dot, which turns into a square while a run is going. */
@Composable
fun CinemaShutter(
    busy: Boolean,
    enabled: Boolean,
    running: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    diameter: Dp = 72.dp,
) {
    Box(
        modifier = modifier
            .size(diameter)
            .clip(CircleShape)
            .clickable(enabled = enabled && !busy, onClick = onClick)
            .semantics { contentDescription = if (running) "Stop" else "Shutter" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = 3.dp.toPx()
            drawCircle(
                color = if (enabled) Color(0xFFD7D8DA) else Color(0x4DD7D8DA),
                radius = (size.minDimension - stroke) / 2f,
                style = Stroke(stroke),
            )
            val ink = if (enabled && !busy) CinemaRed else CinemaRed.copy(alpha = 0.4f)
            if (running) {
                val side = size.minDimension * 0.36f
                drawRoundRect(
                    color = ink,
                    topLeft = Offset((size.width - side) / 2f, (size.height - side) / 2f),
                    size = Size(side, side),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()),
                )
            } else {
                drawCircle(color = ink, radius = size.minDimension * 0.36f)
            }
        }
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(26.dp), color = Color.White, strokeWidth = 2.dp)
        }
    }
}

/** Every mode one tap away, with Settings as the last tab. Resting while a run or a countdown is going. */
@Composable
fun ModeBar(
    state: CameraUiState,
    viewModel: CameraViewModel,
    vertical: Boolean,
    modifier: Modifier = Modifier,
    settings: Boolean = true,
) {
    val free = !state.busy && state.sequence == null && state.countdown == null
    @Composable
    fun Tab(icon: String, title: String, chosen: Boolean, enabled: Boolean, tabModifier: Modifier, onClick: () -> Unit) {
        Column(
            modifier = tabModifier
                .clip(RoundedCornerShape(7.dp))
                .background(if (chosen) CinemaTile else Color.Transparent)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics { contentDescription = title },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            val ink = when {
                chosen -> CinemaInk
                enabled -> Idle
                else -> Color(0x55C8C9CB)
            }
            // On its side a tab is a small square, so the drawing and its name sit close together.
            LineIcon(icon, ink, size = if (vertical) 18.dp else 20.dp)
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                title, color = ink, fontSize = 9.sp, lineHeight = 11.sp,
                fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false,
            )
        }
    }
    @Composable
    fun Tabs(tabModifier: Modifier) {
        SequenceMode.entries.forEach { mode ->
            Tab(
                icon = modeIcon(mode),
                title = modeTitle(mode),
                chosen = mode == state.sequenceMode,
                enabled = free || mode == state.sequenceMode,
                tabModifier = tabModifier,
            ) { viewModel.selectSequenceMode(mode) }
        }
        if (settings) {
            Tab(ICON_SETTINGS, "Settings", state.settingsOpen, true, tabModifier, viewModel::openSettings)
        }
    }
    if (vertical) {
        Column(
            modifier = modifier.background(ModeGround).padding(horizontal = 4.dp, vertical = 3.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Squares, as tall as the screen leaves room for, with a sliver between them.
            Tabs(Modifier.weight(1f).padding(vertical = 1.dp).aspectRatio(1f, matchHeightConstraintsFirst = true))
        }
    } else {
        Row(modifier = modifier.background(ModeGround).padding(horizontal = 3.dp, vertical = 6.dp)) {
            Tabs(Modifier.weight(1f).height(54.dp))
        }
    }
}
