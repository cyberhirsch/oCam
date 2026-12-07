package com.ocam.ui

import android.view.Surface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ocam.sequence.PanoramaGuide
import com.ocam.sequence.PanoramaGuideView
import com.ocam.sequence.PanoramaKind
import com.ocam.sequence.degreesBetween
import com.ocam.sequence.directionOf
import com.ocam.sequence.lensDirection
import com.ocam.sequence.ontoLensPlane
import com.ocam.sequence.pitchDegreesOf
import com.ocam.sequence.rebased
import com.ocam.sequence.wrappedDegrees
import com.ocam.sequence.yawDegreesOf
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

private val Target = Color(0xFFFFC46B)

/**
 * The guide of a panorama, over the live picture: a ring that stays in the middle of the frame, and
 * the targets where they are in the world, so that turning the phone moves them across the picture
 * as it moves everything else. Bringing the ring onto a target and holding still takes its frame.
 *
 * The targets are placed from the attitude read here, once for every frame the screen draws, and
 * not from anything the run sends: the run only says which targets there are. That keeps them
 * moving smoothly however busy the run is with a frame.
 *
 * @param attitude fills in the motion sensor's rotation matrix, and says whether it had one.
 */
@Composable
fun PanoramaGuideOverlay(
    guide: PanoramaGuideView,
    attitude: (FloatArray) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val sensed = remember { FloatArray(9) }
    val turned = remember { FloatArray(9) }
    val direction = remember { FloatArray(3) }
    val lens = remember { FloatArray(3) }
    val plane = remember { FloatArray(2) }
    var drawn by remember { mutableLongStateOf(0L) }
    var sensing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            withFrameNanos {
                sensing = attitude(sensed)
                drawn = it
            }
        }
    }

    Box(modifier = modifier) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Read so that every frame of the screen draws this again.
            drawn
            val center = Offset(size.width / 2f, size.height / 2f)
            val ring = 22.dp.toPx()
            var onTarget = false
            if (sensing && !guide.originYawDegrees.isNaN()) {
                rebased(sensed, guide.originYawDegrees, turned)
                val rotation = view.display?.rotation ?: Surface.ROTATION_0
                val onItsSide = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
                // The frame fills the box, so half the box is half of what the lens takes in.
                val scale = size.width / 2f / if (onItsSide) guide.tanHalfY else guide.tanHalfX

                /** Where a direction is on screen, or null when it is behind the lens. */
                fun place(yawDegrees: Float, pitchDegrees: Float): Offset? {
                    directionOf(yawDegrees, pitchDegrees, direction)
                    if (!ontoLensPlane(turned, direction, plane)) return null
                    // The phone's own axes into the screen's, for the rotation the display is in.
                    val across = when (rotation) {
                        Surface.ROTATION_90 -> -plane[1]
                        Surface.ROTATION_180 -> -plane[0]
                        Surface.ROTATION_270 -> plane[1]
                        else -> plane[0]
                    }
                    val up = when (rotation) {
                        Surface.ROTATION_90 -> plane[0]
                        Surface.ROTATION_180 -> -plane[1]
                        Surface.ROTATION_270 -> -plane[0]
                        else -> plane[1]
                    }
                    return Offset(center.x + across * scale, center.y - up * scale)
                }

                lensDirection(turned, lens)
                val lensYaw = yawDegreesOf(lens)
                val lensPitch = pitchDegreesOf(lens)

                // The horizon a cylinder's row lies on, drawn through two points of it either side.
                if (guide.kind == PanoramaKind.CYLINDER) {
                    val left = place(lensYaw - 20f, 0f)
                    val right = place(lensYaw + 20f, 0f)
                    if (left != null && right != null) {
                        val along = right - left
                        val reach = (size.width + size.height) / hypot(along.x, along.y).coerceAtLeast(1f)
                        drawLine(
                            Color.White.copy(alpha = 0.5f),
                            left - along * reach, right + along * reach, 1.dp.toPx(),
                        )
                    }
                }

                var nearest = Float.MAX_VALUE
                var nearestYaw = 0f
                var nearestPitch = 0f
                for (mark in guide.marks) {
                    val at = place(mark.yawDegrees, mark.pitchDegrees)
                    if (mark.done) {
                        if (at != null) drawCircle(Color.White.copy(alpha = 0.45f), 5.dp.toPx(), at)
                        continue
                    }
                    directionOf(mark.yawDegrees, mark.pitchDegrees, direction)
                    val off = degreesBetween(lens, direction)
                    if (off < nearest) {
                        nearest = off
                        nearestYaw = mark.yawDegrees
                        nearestPitch = mark.pitchDegrees
                    }
                    if (at != null) {
                        drawCircle(Target.copy(alpha = 0.35f), ring * 0.7f, at)
                        drawCircle(Target, ring * 0.7f, at, style = Stroke(2.dp.toPx()))
                    }
                }
                onTarget = nearest <= PanoramaGuide.AIM_DEGREES

                // With nothing to go for inside the frame, an arrow from the ring says which way.
                if (nearest < Float.MAX_VALUE) {
                    val there = place(nearestYaw, nearestPitch)
                        // Behind the lens there is no place for it, only a side to turn to.
                        ?: place(lensYaw + if (wrappedDegrees(nearestYaw - lensYaw) >= 0f) 60f else -60f, lensPitch)
                    val inside = there != null && there.x in 0f..size.width && there.y in 0f..size.height
                    if (there != null && !inside) {
                        val away = there - center
                        val length = hypot(away.x, away.y).coerceAtLeast(1f)
                        val unit = away / length
                        val tip = center + unit * (ring * 2.4f)
                        val wing = 9.dp.toPx()
                        for (side in listOf(2.5f, -2.5f)) {
                            val x = unit.x * cos(side) - unit.y * sin(side)
                            val y = unit.x * sin(side) + unit.y * cos(side)
                            drawLine(Target, tip, tip + Offset(x, y) * wing, 2.5.dp.toPx(), cap = StrokeCap.Round)
                        }
                    }
                }
            }
            drawCircle(if (onTarget) Target else Color.White, ring, center, style = Stroke(2.dp.toPx()))
            drawCircle(Color.Black.copy(alpha = 0.35f), ring + 1.5.dp.toPx(), center, style = Stroke(1.dp.toPx()))
        }
        guide.hint?.let { hint ->
            Text(
                text = hint,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(top = 96.dp)
                    .background(Color(0x99000000), RoundedCornerShape(4.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}
