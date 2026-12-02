package com.ocam.ui

import android.graphics.Bitmap
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.ocam.edit.VideoTrimmer
import com.ocam.edit.clampTrim
import com.ocam.io.PhotoLibrary
import com.ocam.io.ReviewShot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Minutes, seconds and tenths: fine enough to place a cut by. */
private fun clock(ms: Long): String {
    val tenths = (ms.coerceAtLeast(0L) / 100L)
    return String.format(Locale.US, "%d:%02d.%d", tenths / 600, tenths / 10 % 60, tenths % 10)
}

/**
 * A clip in review. Its neighbours in the pager are only a still, so one player exists at a time.
 * Trimming is done here, where the clip can be watched: IN and OUT each show the frame they are on.
 */
@Composable
fun VideoPage(shot: ReviewShot, isCurrent: Boolean, onLoaded: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uri = remember(shot.key) { PhotoLibrary.uri(shot.primary) }

    val still by produceState<Bitmap?>(null, shot.key) {
        value = withContext(Dispatchers.IO) { PhotoLibrary.thumbnail(context, shot.primary, 1024) }
    }

    var player by remember { mutableStateOf<VideoView?>(null) }
    var duration by remember { mutableLongStateOf(0L) }
    var position by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var broken by remember { mutableStateOf(false) }
    var trimming by remember { mutableStateOf(false) }
    var start by remember { mutableLongStateOf(0L) }
    var end by remember { mutableLongStateOf(0L) }
    var saving by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }

    LaunchedEffect(isCurrent) {
        if (!isCurrent) {
            player = null
            playing = false
            trimming = false
            position = 0L
        }
    }
    LaunchedEffect(isCurrent, duration) {
        if (isCurrent) onLoaded(if (duration > 0L) "Clip · ${clock(duration)}" else "Clip")
    }
    // The player does not say where it is; it has to be asked.
    LaunchedEffect(playing, player) {
        val view = player ?: return@LaunchedEffect
        while (playing) {
            position = view.currentPosition.toLong()
            if (trimming && position >= end) {
                view.pause()
                playing = false
            }
            delay(50)
        }
    }

    fun seek(ms: Long) {
        position = ms
        player?.seekTo(ms.toInt())
    }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (isCurrent && !broken) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { viewContext ->
                    val video = VideoView(viewContext)
                    video.setOnPreparedListener { media ->
                        duration = media.duration.toLong().coerceAtLeast(0L)
                        start = 0L
                        end = duration
                        // Without this the view stays black until play is pressed.
                        video.seekTo(1)
                    }
                    video.setOnCompletionListener {
                        playing = false
                        position = duration
                    }
                    video.setOnErrorListener { _, _, _ ->
                        broken = true
                        playing = false
                        true
                    }
                    video.setVideoURI(uri)
                    player = video
                    // The view sizes itself to the clip's shape; the frame keeps it in the middle.
                    FrameLayout(viewContext).apply {
                        addView(
                            video,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                Gravity.CENTER,
                            ),
                        )
                    }
                },
                onRelease = {
                    (it.getChildAt(0) as? VideoView)?.stopPlayback()
                },
            )
        } else {
            still?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (broken) Text("This clip cannot be played here", color = Color(0x99FFFFFF), fontSize = 12.sp)
        }

        if (isCurrent && !broken) {
            fun toggle() {
                val view = player ?: return
                if (playing) {
                    view.pause()
                    playing = false
                } else {
                    // Play from the cut when trimming, and again from the top once at the end.
                    val from = if (trimming) start else 0L
                    val until = if (trimming) end else duration
                    if (position >= until - 50L || position < from) seek(from)
                    view.start()
                    playing = true
                }
            }

            Box(modifier = Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { toggle() } })

            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .safeDrawingPadding()
                    // Clear of the line of text review keeps at the very bottom.
                    .padding(start = 8.dp, end = 8.dp, bottom = 72.dp)
                    .background(Color(0x99000000), RoundedCornerShape(4.dp))
                    .padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FlatButton(label = if (playing) "PAUSE" else "PLAY", active = playing, onClick = { toggle() })
                    ThinSlider(
                        progress = if (duration > 0L) position.toFloat() / duration else 0f,
                        enabled = duration > 0L && !saving,
                        onProgress = { seek((it * duration).toLong()) },
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                    )
                    Text(clock(position), color = Color.White, fontSize = 11.sp, modifier = Modifier.width(52.dp))
                    FlatButton(
                        label = "TRIM",
                        active = trimming,
                        enabled = duration > 1000L && !saving,
                        onClick = {
                            trimming = !trimming
                            note = ""
                        },
                    )
                }
                if (trimming) {
                    TrimRow("IN", start, duration, !saving) {
                        val (a, b) = clampTrim(it, end, duration)
                        start = a
                        end = b
                        player?.pause()
                        playing = false
                        seek(a)
                    }
                    TrimRow("OUT", end, duration, !saving) {
                        // Out leads here, so in gives way to it rather than holding it back.
                        val wanted = it.coerceAtLeast(500L)
                        val (a, b) = clampTrim(minOf(start, wanted - 500L), wanted, duration)
                        start = a
                        end = b
                        player?.pause()
                        playing = false
                        seek(b)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = note.ifEmpty { "Keeps ${clock(end - start)} of ${clock(duration)}" },
                            color = Color(0xBBFFFFFF),
                            fontSize = 10.sp,
                            maxLines = 1,
                            modifier = Modifier.weight(1f),
                        )
                        FlatButton(
                            label = if (saving) "SAVING…" else "SAVE COPY",
                            active = !saving && (start > 0L || end < duration),
                            enabled = !saving && (start > 0L || end < duration),
                            onClick = {
                                player?.pause()
                                playing = false
                                saving = true
                                note = ""
                                val from = start
                                val until = end
                                scope.launch {
                                    val name = withContext(Dispatchers.IO) {
                                        VideoTrimmer.saveCopy(context, uri, shot.baseName, from, until)
                                    }
                                    saving = false
                                    note = if (name != null) "Saved $name" else "Could not save the copy"
                                    if (name != null) trimming = false
                                }
                            },
                        )
                    }
                } else if (note.isNotEmpty()) {
                    Text(note, color = Color(0xBBFFFFFF), fontSize = 10.sp, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun TrimRow(label: String, at: Long, duration: Long, enabled: Boolean, onMove: (Long) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color(0xCCFFFFFF), fontSize = 10.sp, modifier = Modifier.width(34.dp))
        ThinSlider(
            progress = if (duration > 0L) at.toFloat() / duration else 0f,
            enabled = enabled && duration > 0L,
            onProgress = { onMove((it * duration).toLong()) },
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
        )
        Text(clock(at), color = Color.White, fontSize = 11.sp, modifier = Modifier.width(52.dp))
    }
}
