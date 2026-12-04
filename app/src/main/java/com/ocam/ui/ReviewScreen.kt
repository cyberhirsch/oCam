package com.ocam.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ocam.io.PhotoDetails
import com.ocam.io.PhotoLibrary
import com.ocam.io.PhotoRow
import com.ocam.io.ReviewShot
import com.ocam.io.formatName
import com.ocam.lut.CubeLut
import com.ocam.lut.LutrRepo
import com.ocam.lut.applyTo
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.max

/** What a texture can be counted on to hold, and what is worth keeping in memory per picture. */
private const val REVIEW_LONG_SIDE = 4096
private const val REVIEW_MAX_PIXELS = 16_000_000L

/** What a look is tried out on: enough to judge it by, little enough to redo at each swipe. */
private const val LOOK_PREVIEW_PIXELS = 1_500_000f

/** How far a picture can be enlarged, and how far a double tap goes. */
private const val MOST_ZOOM = 8f
private const val DOUBLE_TAP_ZOOM = 3f

/** The shot that opens review: the newest one, small, where the eye goes after the shutter. */
@Composable
fun ReviewThumbnail(shot: ReviewShot, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val picture by produceState<Bitmap?>(null, shot.primary.id) {
        value = withContext(Dispatchers.IO) { PhotoLibrary.thumbnail(context, shot.primary, 144) }
    }
    Box(
        modifier = modifier
            .size(44.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0xFF1A1A1A))
            .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(4.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        picture?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = "Review photos",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * The shots in the album, newest first, each one a swipe from the next. It sits over the camera rather
 * than in a window of its own, so the volume keys still reach the app and take it straight back to
 * shooting. A picture is looked at no larger than [REVIEW_LONG_SIDE], so a 50 megapixel still can be
 * enlarged but stops short of its last pixel.
 */
@Composable
fun ReviewScreen(
    shots: List<ReviewShot>,
    onDelete: (ReviewShot) -> Unit,
    onClose: () -> Unit,
    lutrHost: LutrHost,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    BackHandler(onBack = onClose)

    val lutr = rememberLutrState()
    val lutrRepo = remember { LutrRepo(context) }
    val looks = remember(lutr.set, lutr.catalog, lutrHost.luts) { lookItems(lutr, lutrHost) }
    val look = if (looks.isEmpty()) null else looks[lutr.index.mod(looks.size)]
    LutrLoader(lutr, lutrHost, lutrRepo, look)
    val swipe = with(LocalDensity.current) { 40.dp.toPx() }

    val pager = rememberPagerState { shots.size }
    var zoomed by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf("") }
    var histogram by remember { mutableStateOf(FrameStats.EMPTY) }
    var deleting by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ReviewShot?>(null) }
    val current = shots.getOrNull(pager.currentPage)
    // Which file of a shot is being looked at, where it wrote more than one. By the shot, so that
    // going to its neighbour and back does not forget.
    val shown = remember { mutableStateMapOf<String, Long>() }
    val rowOf = { shot: ReviewShot -> shot.rows.firstOrNull { it.id == shown[shot.key] } ?: shot.primary }
    // The shot as edit, LUTr and share are to see it: the file chosen is the one they work on.
    val chosen = current?.let { shot ->
        val row = rowOf(shot)
        if (row.id == shot.primary.id) shot else ReviewShot(shot.baseName, row, shot.rows)
    }

    LaunchedEffect(current?.key) {
        zoomed = false
        deleting = false
        details = ""
        histogram = FrameStats.EMPTY
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            // Nothing on this screen may fall through to the sliders under it.
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        HorizontalPager(
            state = pager,
            // While a picture is enlarged a drag moves around in it.
            userScrollEnabled = !zoomed,
            key = { shots[it].key },
            // With LUTr on, a swipe up or down on the picture is the next or the last look. The
            // pager still takes the sideways ones, and an enlarged picture takes them all.
            modifier = Modifier.fillMaxSize().pointerInput(lutr.on, looks.size) {
                if (!lutr.on) return@pointerInput
                var moved = 0f
                detectVerticalDragGestures(
                    onDragStart = { moved = 0f },
                    onVerticalDrag = { change, amount ->
                        change.consume()
                        moved += amount
                    },
                    onDragEnd = {
                        if (moved <= -swipe) lutr.step(1, looks.size)
                        if (moved >= swipe) lutr.step(-1, looks.size)
                    },
                )
            },
        ) { page ->
            val shot = shots[page]
            val isCurrent = page == pager.currentPage
            val onLoaded = { text: String, stats: FrameStats ->
                if (shots.getOrNull(pager.currentPage)?.key == shot.key) {
                    details = text
                    histogram = stats
                }
            }
            if (shot.isVideo) {
                // Only the clip being looked at holds a player; and none while a picture is edited over it.
                VideoPage(shot = shot, isCurrent = isCurrent && editing == null, onLoaded = { onLoaded(it, FrameStats.EMPTY) })
            } else {
                ReviewPage(
                    row = rowOf(shot),
                    onZoomed = { if (isCurrent) zoomed = it },
                    onLoaded = onLoaded,
                    isCurrent = isCurrent,
                    look = lutr.cube.takeIf { lutr.on && isCurrent },
                )
            }
        }

        Column(modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlatButton(label = "BACK", active = false, onClick = onClose)
                FlatButton(
                    // A clip is trimmed where it plays; this is for pictures.
                    label = "EDIT",
                    active = false,
                    enabled = current != null && !current.isVideo,
                    onClick = { editing = chosen },
                )
                FlatButton(
                    label = "LUTR",
                    active = lutr.on,
                    enabled = current != null && !current.isVideo,
                    onClick = {
                        lutr.on = !lutr.on
                        lutr.note = ""
                    },
                )
                FlatButton(
                    label = "SHARE",
                    active = false,
                    enabled = current != null,
                    onClick = { chosen?.let { sharePhoto(context, it) } },
                )
                FlatButton(
                    // Nothing brings a deleted file back, so it takes a second press to say so.
                    label = if (deleting) "DELETE FOR GOOD" else "DELETE",
                    active = deleting,
                    enabled = current != null,
                    onClick = {
                        if (deleting) {
                            deleting = false
                            current?.let(onDelete)
                        } else {
                            deleting = true
                        }
                    },
                )
                FlatButton(label = "FILES", active = false, onClick = { openPhotoFolder(context) })
            }

            Box(modifier = Modifier.weight(1f))

            // One press of the shutter can have written a JPEG or HEIC and a DNG: this says which is shown.
            val pictures = current?.pictures.orEmpty()
            if (current != null && pictures.size > 1) {
                Row(
                    modifier = Modifier.padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val showing = rowOf(current)
                    pictures.forEach { row ->
                        FlatButton(
                            label = formatName(row.mime),
                            active = row.id == showing.id,
                            onClick = { shown[current.key] = row.id },
                        )
                    }
                }
            }

            if (lutr.on && current?.isVideo != true) {
                LutrBar(lutr, lutrHost, lutrRepo, looks, look, chosen, Modifier.padding(bottom = 6.dp))
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0x99000000), RoundedCornerShape(4.dp))
                    .padding(6.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (shots.isEmpty()) "Nothing here yet" else
                            "${pager.currentPage + 1} of ${shots.size}" +
                                (current?.let { " · ${it.baseName} · ${it.formats}" } ?: ""),
                        color = Color.White,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (details.isNotEmpty()) {
                        Text(text = details, color = Color(0xBBFFFFFF), fontSize = 10.sp, maxLines = 3)
                    }
                }
                if (current?.isVideo != true) Histogram(stats = histogram, modifier = Modifier.width(96.dp))
            }
        }

        editing?.let { shot -> EditScreen(shot = shot, onClose = { editing = null }) }
    }
}

@Composable
private fun ReviewPage(
    /** The file of the shot to show. */
    row: PhotoRow,
    isCurrent: Boolean,
    onZoomed: (Boolean) -> Unit,
    onLoaded: (String, FrameStats) -> Unit,
    /** A look to show the picture through, without touching the file. */
    look: CubeLut? = null,
) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    val loaded by produceState<LoadedPicture?>(null, row.id) {
        value = withContext(Dispatchers.IO) {
            try {
                val bitmap = PhotoLibrary.picture(context, row, REVIEW_LONG_SIDE, REVIEW_MAX_PIXELS)
                if (bitmap == null) {
                    null
                } else {
                    val small = Bitmap.createScaledBitmap(bitmap, 120, 90, true)
                    val stats = analyseFrame(small)
                    if (small !== bitmap) small.recycle()
                    LoadedPicture(
                        bitmap,
                        describe(PhotoLibrary.details(context, row), bitmap),
                        stats,
                    )
                }
            } catch (e: OutOfMemoryError) {
                null
            }
        }
        failed = value == null
    }

    // Asked for again as a page becomes the current one: a neighbour loads before it is looked at.
    LaunchedEffect(loaded, isCurrent) {
        val picture = loaded
        if (isCurrent && picture != null) onLoaded(picture.details, picture.stats)
    }

    // Kept until the next look is ready, so a swipe goes from one to the other and not through plain.
    val graded by produceState<Bitmap?>(null, loaded, look) {
        val picture = loaded
        if (picture == null || look == null) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.Default) {
            runCatching {
                val from = picture.bitmap
                val scale = min(1f, sqrt(LOOK_PREVIEW_PIXELS / (from.width.toFloat() * from.height)))
                val width = (from.width * scale).roundToInt().coerceAtLeast(1)
                val height = (from.height * scale).roundToInt().coerceAtLeast(1)
                val small = if (scale < 1f) Bitmap.createScaledBitmap(from, width, height, true) else from
                val pixels = IntArray(width * height)
                small.getPixels(pixels, 0, width, 0, 0, width, height)
                if (small !== from) small.recycle()
                look.applyTo(pixels)
                Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            }.getOrNull()
        } ?: value
    }

    Box(modifier = Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
        val picture = loaded
        when {
            picture != null -> ZoomablePicture(graded?.takeIf { look != null } ?: picture.bitmap, onZoomed)
            failed -> Text("This file cannot be shown here", color = Color(0x99FFFFFF), fontSize = 12.sp)
            else -> Text("…", color = Color(0x99FFFFFF), fontSize = 12.sp)
        }
    }
}

private class LoadedPicture(val bitmap: Bitmap, val details: String, val stats: FrameStats)

private fun describe(exif: PhotoDetails?, bitmap: Bitmap): String {
    val parts = listOfNotNull(
        "${bitmap.width}×${bitmap.height} shown",
        exif?.iso?.let { "ISO $it" },
        exif?.exposureNs?.let(::formatShutter),
        formatAperture(exif?.aperture),
    )
    val line = parts.joinToString(" · ")
    return exif?.description?.takeIf { it.isNotBlank() }?.let { String.format(Locale.US, "%s\n%s", line, it) } ?: line
}

/**
 * One finger on a picture at its normal size belongs to the pager, so it is left alone. Two fingers,
 * or any finger once enlarged, belong to the picture.
 */
@Composable
private fun ZoomablePicture(bitmap: Bitmap, onZoomed: (Boolean) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }

    Image(
        bitmap = remember(bitmap) { bitmap.asImageBitmap() },
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { tap ->
                        if (scale > 1f) {
                            scale = 1f
                            panX = 0f
                            panY = 0f
                        } else {
                            scale = DOUBLE_TAP_ZOOM
                            panX = panToKeep(tap.x, scale, size.width.toFloat())
                            panY = panToKeep(tap.y, scale, size.height.toFloat())
                        }
                        onZoomed(scale > 1f)
                    },
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.size > 1 || scale > 1f) {
                            val next = (scale * event.calculateZoom()).coerceIn(1f, MOST_ZOOM)
                            val move = event.calculatePan()
                            val grew = next / scale
                            scale = next
                            panX = clampPan(panX * grew + move.x, scale, size.width.toFloat())
                            panY = clampPan(panY * grew + move.y, scale, size.height.toFloat())
                            onZoomed(scale > 1f)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = panX
                translationY = panY
            },
    )
}

/** The file to look at, which for RAW+JPEG is the JPEG: most apps cannot show a DNG. */
private fun sharePhoto(context: Context, shot: ReviewShot) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = shot.primary.mime
        putExtra(Intent.EXTRA_STREAM, PhotoLibrary.uri(shot.primary))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(Intent.createChooser(send, shot.baseName)) }
}
