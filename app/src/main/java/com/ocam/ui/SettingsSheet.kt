package com.ocam.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ocam.CameraUiState
import android.os.Build
import com.ocam.CameraViewModel
import com.ocam.appVersion
import com.ocam.camera.CropFrame
import com.ocam.camera.GridMode
import com.ocam.camera.Lens
import com.ocam.camera.SelfTimer
import com.ocam.camera.ToneProfile
import com.ocam.sequence.HDR_FRAMES
import com.ocam.sequence.HDR_SPREADS
import com.ocam.camera.VolumeKeys
import com.ocam.sequence.LONG_EXPOSURE_SECONDS

/**
 * The standing choices: which file types to write, what to do about the lens, and what to make of
 * this phone's cameras. The per-shot choice stays on the camera screen; this only decides what it
 * may offer.
 */
@Composable
fun SettingsSheet(state: CameraUiState, viewModel: CameraViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    // The location prompt appears when the owner asks for the feature, not when the app starts.
    val askForLocation = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { viewModel.onLocationPermissionResult() }
    val pickLut = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(viewModel::importLut) }
    BackHandler(onBack = onClose)
    var tab by rememberSaveable { mutableStateOf(SettingsTab.FILES) }
    // The whole screen, over the camera: nothing behind it takes a touch meant for a setting.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0C0C0C))
            .pointerInput(Unit) { detectTapGestures { } }
            .safeDrawingPadding(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "Settings", color = Color.White, fontSize = 17.sp, modifier = Modifier.weight(1f))
            FlatButton(label = "CLOSE", active = false, onClick = onClose)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SettingsTab.entries.forEach { entry ->
                FlatButton(label = entry.label, active = entry == tab, onClick = { tab = entry })
            }
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(Color(0x22FFFFFF)))
        // Keyed by the tab, so each one opens at its top rather than where the last was left.
        key(tab) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                when (tab) {
                    SettingsTab.FILES -> {
                    Text(
                        text = "Formats to save",
                        color = Color.White,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(bottom = 10.dp),
                    )

                    ToggleRow(
                        name = "JPEG",
                        note = "Works everywhere",
                        enabled = state.saveJpeg,
                        available = true,
                        onChange = viewModel::setSaveJpeg,
                    )
                    ToggleRow(
                        name = "HEIC",
                        note = if (state.capabilities.supportsHeic) {
                            "Half the size of JPEG, 10 bit"
                        } else {
                            "This lens cannot encode it"
                        },
                        enabled = state.saveHeic,
                        available = state.capabilities.supportsHeic,
                        onChange = viewModel::setSaveHeic,
                    )
                    ToggleRow(
                        name = "DNG",
                        note = if (state.capabilities.supportsRaw) {
                            "Raw sensor data, large"
                        } else {
                            "This lens has no raw output"
                        },
                        enabled = state.saveRaw,
                        available = state.capabilities.supportsRaw,
                        onChange = viewModel::setSaveRaw,
                    )

                    Text(
                        text = "The shutter button on the camera screen steps through the combinations " +
                            "these allow: " +
                            state.formatChoices.joinToString(", ") { it.label },
                        color = Color(0x88FFFFFF),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 12.dp),
                    )

                    Text(
                        text = "Geometry",
                        color = Color.White,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(top = 22.dp, bottom = 4.dp),
                    )
                    ToggleRow(
                        name = "UNDISTORT",
                        note = if (state.capabilities.supportsUndistort) {
                            "Straightens the lens, on the preview as well as on JPEG and HEIC. " +
                                "DNG always keeps the raw geometry."
                        } else {
                            "This lens has no correction block"
                        },
                        enabled = state.settings.undistort,
                        available = state.capabilities.supportsUndistort,
                        onChange = viewModel::setUndistort,
                    )

                    Text(
                        text = "Tone",
                        color = Color.White,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(top = 22.dp, bottom = 4.dp),
                    )
                    if (state.capabilities.supportsToneCurve) {
                        ChoiceRow(
                            name = "PROFILE",
                            options = ToneProfile.entries,
                            label = { it.label },
                            selected = state.settings.toneProfile,
                            onSelect = viewModel::setToneProfile,
                        )
                    }
                    Text(
                        text = when {
                            !state.capabilities.supportsToneCurve ->
                                "This lens develops with its own curve only"
                            state.settings.toneProfile == ToneProfile.WIDE ->
                                "Exposed a stop darker and developed back to an ordinary picture, " +
                                    "with the extra stop of highlights rolled off. A film simulation " +
                                    "goes on top as usual. DNG is not affected."
                            state.settings.toneProfile == ToneProfile.LOG ->
                                "Exposed a stop darker and kept flat, on the preview as well as in " +
                                    "JPEG and HEIC. A film simulation is applied to the flat picture, " +
                                    "so it has to be one made for log. DNG is not affected."
                            else -> "The phone's own development"
                        },
                        color = Color(0x77FFFFFF),
                        fontSize = 10.sp,
                    )

                    Text(
                        text = "Where and which way",
                        color = Color.White,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(top = 22.dp, bottom = 4.dp),
                    )
                    ToggleRow(
                        name = "GPS & COMPASS",
                        note = when {
                            !state.settings.recordPose ->
                                "Photographs carry no position and no heading"
                            state.locationAllowed ->
                                "Position in every file; heading and tilt in JPEG and DNG"
                            else ->
                                "Heading and tilt only - switch on again to allow location"
                        },
                        enabled = state.settings.recordPose,
                        available = true,
                        onChange = { wanted ->
                            viewModel.setRecordPose(wanted)
                            if (wanted && !state.locationAllowed) {
                                askForLocation.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                    )
                                )
                            }
                        },
                    )
                    }
                    SettingsTab.MODES -> {
                    Text(
                        text = "Many frames, one picture",
                        color = Color.White,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    Text(
                        text = "The bar of modes moves the shutter between ONE, HDR, VIDEO, PANO, PAINT, " +
                            "LONG, TRAIL and LAPSE. HDR to TRAIL write a JPEG made from the camera's own " +
                            "frames of up to 13 megapixels, at the ISO and shutter set. VIDEO and LAPSE " +
                            "write an MP4; their frame rate, interval and shutter angle are set over the " +
                            "picture, with the other values.",
                        color = Color(0x88FFFFFF),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    val sequence = state.sequenceOptions
                    ChoiceRow(
                        name = "LONG EXPOSURE",
                        options = LONG_EXPOSURE_SECONDS,
                        label = { "${it}s" },
                        selected = sequence.longSeconds,
                        onSelect = { seconds ->
                            viewModel.updateSequenceOptions { it.copy(longSeconds = seconds) }
                        },
                    )
                    ToggleRow(
                        name = "BUILD-UP VIDEO",
                        note = "PAINT and TRAIL also write an MP4 of the picture appearing, without the " +
                            "film simulation",
                        enabled = sequence.buildUpVideo,
                        available = true,
                        onChange = { on -> viewModel.updateSequenceOptions { it.copy(buildUpVideo = on) } },
                    )
                    ChoiceRow(
                        name = "HDR FRAMES",
                        options = HDR_FRAMES,
                        label = { "$it" },
                        selected = sequence.hdrFrames,
                        onSelect = { frames -> viewModel.updateSequenceOptions { it.copy(hdrFrames = frames) } },
                    )
                    ChoiceRow(
                        name = "HDR REACH",
                        options = HDR_SPREADS,
                        label = { "±$it" },
                        selected = sequence.hdrSpread,
                        onSelect = { stops -> viewModel.updateSequenceOptions { it.copy(hdrSpread = stops) } },
                    )
                    ToggleRow(
                        name = "KEEP HDR FRAMES",
                        note = "Also write each exposure as its own JPEG, without the film simulation",
                        enabled = sequence.hdrKeepFrames,
                        available = true,
                        onChange = { on -> viewModel.updateSequenceOptions { it.copy(hdrKeepFrames = on) } },
                    )
                    ToggleRow(
                        name = "ULTRA HDR",
                        note = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            "HDR pictures carry a gain map, so a screen with the range shows the bright parts brighter"
                        } else {
                            "Needs Android 14"
                        },
                        enabled = sequence.ultraHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                        available = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                        onChange = { on -> viewModel.updateSequenceOptions { it.copy(ultraHdr = on) } },
                    )
                    }
                    SettingsTab.AIDS -> {
                    Text(
                        text = "Shooting aids",
                        color = Color.White,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    Text(
                        text = "Drawn over the preview only - nothing here reaches the file or moves a " +
                            "setting.",
                        color = Color(0x88FFFFFF),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    val aids = state.aids
                    ToggleRow(
                        name = "FALSE COLOUR",
                        note = "Purple crushed, blue deep shadow, green mid grey, pink one stop over, " +
                            "yellow last highlight, red clipped",
                        enabled = aids.falseColor,
                        available = true,
                        onChange = { on -> viewModel.updateAids { it.copy(falseColor = on) } },
                    )
                    ToggleRow(
                        name = "LEVEL",
                        note = "A horizon that stays level with the world",
                        enabled = aids.level,
                        available = true,
                        onChange = { on -> viewModel.updateAids { it.copy(level = on) } },
                    )
                    ToggleRow(
                        name = "METER",
                        note = "Average brightness against mid grey, in stops, read from the preview - " +
                            "a film simulation is part of what it reads",
                        enabled = aids.meter,
                        available = true,
                        onChange = { on -> viewModel.updateAids { it.copy(meter = on) } },
                    )
                    ChoiceRow(
                        name = "GRID",
                        options = GridMode.entries,
                        label = { it.label },
                        selected = aids.grid,
                        onSelect = { grid -> viewModel.updateAids { it.copy(grid = grid) } },
                    )
                    ChoiceRow(
                        name = "FRAME",
                        options = CropFrame.entries,
                        label = { it.label },
                        selected = aids.frame,
                        onSelect = { frame -> viewModel.updateAids { it.copy(frame = frame) } },
                    )
                    ChoiceRow(
                        name = "TIMER",
                        options = SelfTimer.entries,
                        label = { it.label },
                        selected = aids.timer,
                        onSelect = { timer -> viewModel.updateAids { it.copy(timer = timer) } },
                    )
                    ChoiceRow(
                        name = "VOLUME KEYS",
                        options = VolumeKeys.entries,
                        label = { it.label },
                        selected = aids.volumeKeys,
                        onSelect = viewModel::setVolumeKeys,
                    )
                    }
                    SettingsTab.LOOK -> {
                    Text(
                        text = "Film simulation",
                        color = Color.White,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    Text(
                        text = "A .cube lookup table, on the preview and on the JPEG. DNG is never " +
                            "graded - it is the sensor's own pixels - and nor is HEIC, which Android " +
                            "can decode but has no public way to write back.",
                        color = Color(0x88FFFFFF),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FlatButton(
                            label = "NONE",
                            active = state.lutName == null,
                            onClick = { viewModel.setLut(null) },
                        )
                        FlatButton(
                            label = "ADD",
                            active = false,
                            // Anything, because a .cube has no mime type of its own and filtering by one
                            // hides the file on most phones.
                            onClick = { pickLut.launch(arrayOf("*/*")) },
                        )
                    }
                    state.luts.forEach { lut ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FlatButton(
                                label = if (state.lutName == lut.name) "ON" else "OFF",
                                active = state.lutName == lut.name,
                                onClick = {
                                    viewModel.setLut(if (state.lutName == lut.name) null else lut.name)
                                },
                            )
                            Text(
                                text = lut.label,
                                color = if (state.lutName == lut.name) Color.White else Color(0xAAFFFFFF),
                                fontSize = 13.sp,
                                modifier = Modifier.weight(1f).padding(start = 12.dp),
                            )
                            FlatButton(
                                label = "DEL",
                                active = false,
                                onClick = { viewModel.deleteLut(lut.name) },
                            )
                        }
                    }
                    if (state.luts.isEmpty()) {
                        Text(
                            text = "No tables yet. ADD picks one, or drop .cube files into\n" +
                                viewModel.lutFolder(),
                            color = Color(0x77FFFFFF),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    }
                    SettingsTab.LENSES -> {
                    Text(
                        text = "Lenses",
                        color = Color.White,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    Text(
                        text = "Every camera this phone answers for, including the ones that are not " +
                            "photo cameras. Switch off what does not belong in the picker and name the " +
                            "rest whatever you call them.",
                        color = Color(0x88FFFFFF),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                    val lastOneLeft = state.lenses.count { it.id !in state.hiddenLenses } <= 1
                    state.lenses.forEach { lens ->
                        val hidden = lens.id in state.hiddenLenses
                        LensRow(
                            lens = lens,
                            name = state.lensNames[lens.id].orEmpty(),
                            hidden = hidden,
                            // Something has to stay in the picker, so the last one left cannot go.
                            canHide = hidden || !lastOneLeft,
                            troubled = lens.id in state.troubled,
                            onHidden = { wanted -> viewModel.setLensHidden(lens.id, wanted) },
                            onName = { name -> viewModel.setLensName(lens.id, name) },
                        )
                    }
                    }
                    SettingsTab.APP -> {
                        UpdateSection(state, viewModel)
                        // Which build this is, on the phone itself: the version and the commit it
                        // was built from, the same string the downloaded file is named after.
                        Text(
                            text = "oCam ${appVersion(context)}",
                            color = Color(0x88FFFFFF),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 14.dp),
                        )
                    }
                }
            }
        }
    }
}

/** The pages of the settings, in the order of their tabs. */
enum class SettingsTab(val label: String) {
    FILES("FILES"),
    MODES("MODES"),
    AIDS("AIDS"),
    LOOK("LOOK"),
    LENSES("LENSES"),
    APP("APP"),
}

@Composable
private fun ToggleRow(
    name: String,
    note: String,
    enabled: Boolean,
    available: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FlatButton(
            label = if (enabled && available) "ON" else "OFF",
            active = enabled && available,
            enabled = available,
            onClick = { onChange(!enabled) },
        )
        Column(modifier = Modifier.padding(start = 12.dp)) {
            Text(
                text = name,
                color = if (available) Color.White else Color(0x66FFFFFF),
                fontSize = 13.sp,
            )
            Text(text = note, color = Color(0x77FFFFFF), fontSize = 10.sp)
        }
    }
}

/** One of a few fixed choices, all on show, the chosen one lit. */
@Composable
private fun <T> ChoiceRow(
    name: String,
    options: List<T>,
    label: (T) -> String,
    selected: T,
    onSelect: (T) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(text = name, color = Color.White, fontSize = 13.sp)
        Row(
            modifier = Modifier.padding(top = 4.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            options.forEach { option ->
                FlatButton(
                    label = label(option),
                    active = option == selected,
                    onClick = { onSelect(option) },
                )
            }
        }
    }
}

/**
 * One camera, as the owner may redefine it: a switch that decides whether the picker offers it
 * at all, and a name to replace what the phone calls it. Everything the app knows about it stays
 * on the line underneath, because that is what tells a wide-angle lens from a depth sensor.
 */
@Composable
private fun LensRow(
    lens: Lens,
    name: String,
    hidden: Boolean,
    canHide: Boolean,
    troubled: Boolean,
    onHidden: (Boolean) -> Unit,
    onName: (String) -> Unit,
) {
    // Held locally while typing. Keyed on the lens rather than on the stored name, because
    // re-keying on what was just typed would move the cursor back to the end on every letter.
    var draft by remember(lens.id) { mutableStateOf(name) }

    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FlatButton(
            label = if (hidden) "OFF" else "ON",
            active = !hidden,
            enabled = canHide,
            onClick = { onHidden(!hidden) },
        )
        Column(modifier = Modifier.padding(start = 12.dp)) {
            BasicTextField(
                value = draft,
                onValueChange = { typed ->
                    draft = typed.take(16)
                    onName(draft)
                },
                singleLine = true,
                textStyle = TextStyle(
                    color = if (hidden) Color(0x66FFFFFF) else Color.White,
                    fontSize = 13.sp,
                ),
                cursorBrush = SolidColor(Color.White),
                decorationBox = { field ->
                    Box(
                        modifier = Modifier
                            // Wide enough to aim at when it is still empty.
                            .widthIn(min = 130.dp)
                            .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(2.dp))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    ) {
                        if (draft.isEmpty()) {
                            Text(
                                text = lens.zoomLabel,
                                color = Color(0x55FFFFFF),
                                fontSize = 13.sp,
                            )
                        }
                        field()
                    }
                },
            )
            Text(
                text = buildString {
                    append(lens.facingLabel).append(" · id ").append(lens.id)
                    append(" · ").append(lens.detailLabel.substringBefore(" · "))
                    if (lens.supportsRaw) append(" · raw")
                    if (troubled) append(" · went wrong here")
                    lens.warning?.let { append(" · ").append(it) }
                },
                color = Color(0x77FFFFFF),
                fontSize = 10.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}
