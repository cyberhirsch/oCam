package com.ocam.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ocam.edit.Adjustment
import com.ocam.edit.CropGrip
import com.ocam.edit.CropRect
import com.ocam.edit.EditRenderer
import com.ocam.edit.Look
import com.ocam.edit.PhotoEdit
import com.ocam.edit.cropToRatio
import com.ocam.edit.dragCrop
import com.ocam.io.PhotoLibrary
import com.ocam.io.ReviewShot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/** What the edit is tried out on. Small enough to redraw as a slider moves. */
private const val PREVIEW_LONG_SIDE = 1280
private const val PREVIEW_MAX_PIXELS = 1_300_000L

/** How far the horizon can be levelled, either way. */
private const val MOST_STRAIGHTEN = 15f

private enum class EditTool(val label: String) { CROP("CROP"), LIGHT("LIGHT"), LOOK("LOOK") }

/** A shape to crop to: width over height for a frame lying on its side, nought for any. */
private class Shape(val label: String, val ratio: Float)

private val SHAPES = listOf(
    Shape("FREE", 0f),
    Shape("1:1", 1f),
    Shape("4:3", 4f / 3f),
    Shape("3:2", 3f / 2f),
    Shape("16:9", 16f / 9f),
)

/**
 * A picture being changed. Nothing here touches the file: the sliders move a small copy, and SAVE
 * COPY makes the same changes to the real thing and writes them as a new picture beside it.
 */
@Composable
fun EditScreen(shot: ReviewShot, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onClose)

    var edit by remember { mutableStateOf(PhotoEdit()) }
    var tool by remember { mutableStateOf(EditTool.LIGHT) }
    var adjustment by remember { mutableStateOf(Adjustment.EXPOSURE) }
    var shape by remember { mutableFloatStateOf(0f) }
    var saving by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }

    var failed by remember { mutableStateOf(false) }
    val source by produceState<Bitmap?>(null, shot.key) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                PhotoLibrary.picture(context, shot.primary, PREVIEW_LONG_SIDE, PREVIEW_MAX_PIXELS)
            }.getOrNull()
        }
        failed = value == null
    }

    // The whole frame with everything but the crop done to it; the crop is drawn, not cut, so it
    // can be dragged without drawing the picture again.
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(source) {
        val small = source ?: return@LaunchedEffect
        snapshotFlow { edit.copy(crop = CropRect.FULL) }.conflate().collect { wanted ->
            preview = withContext(Dispatchers.Default) {
                runCatching { EditRenderer.render(small, wanted, cropped = false) }.getOrNull()
            } ?: preview
        }
    }

    val frameRatio = source?.let {
        EditRenderer.frameWidth(it, edit).toFloat() / EditRenderer.frameHeight(it, edit)
    } ?: 1f
    // A shape is named lying down; on an upright frame it stands up.
    fun ratioFor(named: Float): Float = if (named > 0f && frameRatio < 1f) 1f / named else named

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        Column(modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlatButton(label = "CANCEL", active = false, enabled = !saving, onClick = onClose)
                FlatButton(
                    label = "RESET",
                    active = false,
                    enabled = !saving && !edit.isIdentity,
                    onClick = {
                        edit = PhotoEdit()
                        shape = 0f
                    },
                )
                Box(modifier = Modifier.weight(1f)) {
                    if (note.isNotEmpty()) Text(note, color = Color(0xBBFFFFFF), fontSize = 10.sp, maxLines = 1)
                }
                FlatButton(
                    label = if (saving) "SAVING…" else "SAVE COPY",
                    active = !saving && !edit.isIdentity,
                    enabled = !saving && !edit.isIdentity && source != null,
                    onClick = {
                        saving = true
                        note = ""
                        val wanted = edit
                        scope.launch {
                            val name = withContext(Dispatchers.IO) {
                                EditRenderer.saveCopy(context, shot.primary, shot.baseName, wanted)
                            }
                            saving = false
                            if (name != null) onClose() else note = "Could not save the copy"
                        }
                    },
                )
            }

            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                val picture = preview
                when {
                    picture != null -> EditCanvas(
                        picture = picture,
                        crop = edit.crop,
                        cropping = tool == EditTool.CROP && !saving,
                        onDrag = { grip, dx, dy ->
                            edit = edit.copy(crop = dragCrop(edit.crop, grip, dx, dy, ratioFor(shape), frameRatio))
                        },
                    )
                    failed -> Text("This file cannot be edited here", color = Color(0x99FFFFFF), fontSize = 12.sp)
                    else -> Text("…", color = Color(0x99FFFFFF), fontSize = 12.sp)
                }
            }

            when (tool) {
                EditTool.CROP -> {
                    ScrollRow {
                        FlatButton(
                            label = "ROTATE",
                            active = false,
                            enabled = !saving,
                            onClick = {
                                // The frame changes shape, so the crop starts again inside the new one.
                                edit = edit.copy(turns = (edit.turns + 1) % 4, crop = CropRect.FULL)
                                shape = 0f
                            },
                        )
                        for (option in SHAPES) {
                            FlatButton(
                                label = option.label,
                                active = shape == option.ratio,
                                enabled = !saving,
                                onClick = {
                                    shape = option.ratio
                                    edit = edit.copy(
                                        crop = if (option.ratio == 0f) CropRect.FULL
                                        else cropToRatio(ratioFor(option.ratio), frameRatio),
                                    )
                                },
                            )
                        }
                    }
                    SliderRow(
                        label = "LEVEL",
                        value = String.format(Locale.US, "%+.1f°", edit.straighten),
                        amount = edit.straighten / MOST_STRAIGHTEN,
                        enabled = !saving,
                        onAmount = { edit = edit.copy(straighten = (it * MOST_STRAIGHTEN * 10f).roundToInt() / 10f) },
                    )
                }
                EditTool.LIGHT -> {
                    ScrollRow {
                        for (option in Adjustment.entries) {
                            val changed = option.of(edit) != 0f
                            FlatButton(
                                label = option.label + if (changed) " •" else "",
                                active = adjustment == option,
                                enabled = !saving,
                                onClick = { adjustment = option },
                            )
                        }
                    }
                    SliderRow(
                        label = adjustment.label,
                        value = String.format(Locale.US, "%+d", (adjustment.of(edit) * 100f).roundToInt()),
                        amount = adjustment.of(edit),
                        enabled = !saving,
                        onAmount = { edit = adjustment.set(edit, (it * 100f).roundToInt() / 100f) },
                    )
                }
                EditTool.LOOK -> {
                    ScrollRow {
                        for (option in Look.entries) {
                            FlatButton(
                                label = option.label,
                                active = edit.look == option,
                                enabled = !saving,
                                onClick = { edit = edit.copy(look = option) },
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            ) {
                for (option in EditTool.entries) {
                    FlatButton(label = option.label, active = tool == option, enabled = !saving, onClick = { tool = option })
                }
            }
        }
    }
}

@Composable
private fun ScrollRow(content: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

/** A slider that rests in the middle. [amount] runs from -1 to 1; a tap on the name puts it back. */
@Composable
private fun SliderRow(label: String, value: String, amount: Float, enabled: Boolean, onAmount: (Float) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FlatButton(label = label, active = false, enabled = enabled && amount != 0f, onClick = { onAmount(0f) })
        ThinSlider(
            progress = (amount + 1f) / 2f,
            enabled = enabled,
            onProgress = {
                val wanted = it * 2f - 1f
                // The middle holds on a little, so nought can be found again by hand.
                onAmount(if (abs(wanted) < 0.03f) 0f else wanted)
            },
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
        )
        Text(
            text = value,
            color = Color.White,
            fontSize = 12.sp,
            modifier = Modifier.width(48.dp),
        )
    }
}

/** Where a picture of the given shape sits when fitted into a box, with room left to grab its corners. */
private fun fitInside(box: Size, pictureRatio: Float, margin: Float): Rect {
    val width = (box.width - 2f * margin).coerceAtLeast(1f)
    val height = (box.height - 2f * margin).coerceAtLeast(1f)
    val scale = min(width / pictureRatio, height)
    val w = scale * pictureRatio
    return Rect(Offset((box.width - w) / 2f, (box.height - scale) / 2f), Size(w, scale))
}

/**
 * The picture as it stands. While cropping, all of it with the crop drawn over; otherwise only what
 * the crop keeps.
 */
@Composable
private fun EditCanvas(
    picture: Bitmap,
    crop: CropRect,
    cropping: Boolean,
    onDrag: (CropGrip, Float, Float) -> Unit,
) {
    val image = remember(picture) { picture.asImageBitmap() }
    val frameRatio = picture.width.toFloat() / picture.height
    val currentCrop by rememberUpdatedState(crop)
    val onDragLatest by rememberUpdatedState(onDrag)
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(cropping, frameRatio) {
                if (!cropping) return@pointerInput
                val margin = 18.dp.toPx()
                val reach = 44.dp.toPx()
                var grip: CropGrip? = null
                var frame = Rect.Zero
                detectDragGestures(
                    onDragStart = { at ->
                        frame = fitInside(Size(size.width.toFloat(), size.height.toFloat()), frameRatio, margin)
                        // Read as the finger lands, not as this was set up: the crop has moved since.
                        val now = currentCrop
                        val left = frame.left + now.left * frame.width
                        val right = frame.left + now.right * frame.width
                        val top = frame.top + now.top * frame.height
                        val bottom = frame.top + now.bottom * frame.height
                        val corners = listOf(
                            CropGrip.TOP_LEFT to Offset(left, top),
                            CropGrip.TOP_RIGHT to Offset(right, top),
                            CropGrip.BOTTOM_LEFT to Offset(left, bottom),
                            CropGrip.BOTTOM_RIGHT to Offset(right, bottom),
                        )
                        val nearest = corners.minByOrNull { hypot(it.second.x - at.x, it.second.y - at.y) }!!
                        grip = when {
                            hypot(nearest.second.x - at.x, nearest.second.y - at.y) <= reach -> nearest.first
                            at.x in left..right && at.y in top..bottom -> CropGrip.MOVE
                            else -> null
                        }
                    },
                    onDrag = { change, amount ->
                        val held = grip
                        if (held != null && frame.width > 0f) {
                            change.consume()
                            onDragLatest(held, amount.x / frame.width, amount.y / frame.height)
                        }
                    },
                    onDragEnd = { grip = null },
                    onDragCancel = { grip = null },
                )
            },
    ) {
        if (cropping) {
            val frame = fitInside(size, frameRatio, 18.dp.toPx())
            drawImage(
                image = image,
                dstOffset = IntOffset(frame.left.roundToInt(), frame.top.roundToInt()),
                dstSize = IntSize(frame.width.roundToInt(), frame.height.roundToInt()),
                filterQuality = FilterQuality.Medium,
            )
            val kept = Rect(
                frame.left + crop.left * frame.width,
                frame.top + crop.top * frame.height,
                frame.left + crop.right * frame.width,
                frame.top + crop.bottom * frame.height,
            )
            val shade = Color(0xB0000000)
            drawRect(shade, frame.topLeft, Size(frame.width, kept.top - frame.top))
            drawRect(shade, Offset(frame.left, kept.bottom), Size(frame.width, frame.bottom - kept.bottom))
            drawRect(shade, Offset(frame.left, kept.top), Size(kept.left - frame.left, kept.height))
            drawRect(shade, Offset(kept.right, kept.top), Size(frame.right - kept.right, kept.height))

            val thin = Color(0x66FFFFFF)
            for (i in 1..2) {
                val x = kept.left + kept.width * i / 3f
                val y = kept.top + kept.height * i / 3f
                drawLine(thin, Offset(x, kept.top), Offset(x, kept.bottom), 1.dp.toPx())
                drawLine(thin, Offset(kept.left, y), Offset(kept.right, y), 1.dp.toPx())
            }
            drawRect(Color.White, kept.topLeft, kept.size, style = Stroke(1.5.dp.toPx()))
            val arm = 16.dp.toPx()
            val thick = 4.dp.toPx()
            for ((corner, dx, dy) in listOf(
                Triple(kept.topLeft, 1f, 1f),
                Triple(kept.topRight, -1f, 1f),
                Triple(kept.bottomLeft, 1f, -1f),
                Triple(kept.bottomRight, -1f, -1f),
            )) {
                drawLine(Color.White, corner, corner + Offset(arm * dx, 0f), thick)
                drawLine(Color.White, corner, corner + Offset(0f, arm * dy), thick)
            }
        } else {
            val left = (crop.left * picture.width).roundToInt().coerceIn(0, picture.width - 1)
            val top = (crop.top * picture.height).roundToInt().coerceIn(0, picture.height - 1)
            val width = (crop.width * picture.width).roundToInt().coerceIn(1, picture.width - left)
            val height = (crop.height * picture.height).roundToInt().coerceIn(1, picture.height - top)
            val frame = fitInside(size, width.toFloat() / height, 0f)
            drawImage(
                image = image,
                srcOffset = IntOffset(left, top),
                srcSize = IntSize(width, height),
                dstOffset = IntOffset(frame.left.roundToInt(), frame.top.roundToInt()),
                dstSize = IntSize(frame.width.roundToInt(), frame.height.roundToInt()),
                filterQuality = FilterQuality.Medium,
            )
        }
    }
}
