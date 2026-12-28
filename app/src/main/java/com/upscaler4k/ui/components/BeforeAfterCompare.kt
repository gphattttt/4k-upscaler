package com.upscaler4k.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun BeforeAfterCompare(
    beforeBitmap: Bitmap,
    afterBitmap: Bitmap,
    modifier: Modifier = Modifier
) {
    val beforeImage = remember(beforeBitmap) { beforeBitmap.asImageBitmap() }
    val afterImage = remember(afterBitmap) { afterBitmap.asImageBitmap() }

    var splitFraction by rememberSaveable { mutableFloatStateOf(0.5f) }
    var zoom by remember(afterBitmap) { mutableFloatStateOf(1f) }
    var pan by remember(afterBitmap) { mutableStateOf(Offset.Zero) }

    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF0A0D12))
    ) {
        val density = LocalDensity.current
        val containerWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val containerHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)

        val imgAspect = (afterBitmap.width.toFloat() / afterBitmap.height.coerceAtLeast(1)).coerceAtLeast(0.05f)
        val boxAspect = containerWidthPx / containerHeightPx
        val (fitW, fitH) = if (imgAspect > boxAspect) {
            containerWidthPx to (containerWidthPx / imgAspect)
        } else {
            (containerHeightPx * imgAspect) to containerHeightPx
        }
        val fitWidthDp = with(density) { fitW.toDp() }
        val fitHeightDp = with(density) { fitH.toDp() }

        fun clampPan(rawPan: Offset, currentZoom: Float): Offset {
            val maxX = ((fitW * currentZoom - containerWidthPx) / 2f).coerceAtLeast(0f)
            val maxY = ((fitH * currentZoom - containerHeightPx) / 2f).coerceAtLeast(0f)
            return Offset(
                x = rawPan.x.coerceIn(-maxX, maxX),
                y = rawPan.y.coerceIn(-maxY, maxY)
            )
        }

        // Main gesture layer for zoom, pan, and double-tap
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(fitW, fitH) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (zoom > 1.05f) {
                                zoom = 1f
                                pan = Offset.Zero
                            } else {
                                zoom = 2.5f
                                pan = clampPan(pan, 2.5f)
                            }
                        }
                    )
                }
                .pointerInput(fitW, fitH) {
                    detectTransformGestures { _, gesturePan, gestureZoom, _ ->
                        val newZoom = (zoom * gestureZoom).coerceIn(1f, 6f)
                        val newPan = if (newZoom <= 1.01f) {
                            Offset.Zero
                        } else {
                            clampPan(pan + gesturePan, newZoom)
                        }
                        zoom = newZoom
                        pan = newPan
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            // Left (Before) clipped in viewport screen space
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        val splitX = size.width * splitFraction
                        clipRect(left = 0f, top = 0f, right = splitX, bottom = size.height) {
                            this@drawWithContent.drawContent()
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = beforeImage,
                    contentDescription = "Ảnh trước khi làm nét",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier
                        .size(fitWidthDp, fitHeightDp)
                        .graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = pan.x
                            translationY = pan.y
                        }
                )
            }

            // Right (After) clipped in viewport screen space
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        val splitX = size.width * splitFraction
                        clipRect(left = splitX, top = 0f, right = size.width, bottom = size.height) {
                            this@drawWithContent.drawContent()
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = afterImage,
                    contentDescription = "Ảnh sau khi làm nét",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier
                        .size(fitWidthDp, fitHeightDp)
                        .graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = pan.x
                            translationY = pan.y
                        }
                )
            }
        }

        val dividerXPx = containerWidthPx * splitFraction
        val handleStripWidthDp = 48.dp
        val handleStripWidthPx = with(density) { handleStripWidthDp.toPx() }

        // Dedicated drag strip centered on the divider so it never conflicts with zoom/pan
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(handleStripWidthDp)
                .offset { IntOffset((dividerXPx - handleStripWidthPx / 2f).roundToInt(), 0) }
                .pointerInput(containerWidthPx) {
                    detectHorizontalDragGestures { change, dragAmount ->
                        change.consume()
                        splitFraction = (splitFraction + dragAmount / containerWidthPx)
                            .coerceIn(0.02f, 0.98f)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(2.dp)
                    .background(Color.White.copy(alpha = 0.92f))
            )
            Surface(
                shape = CircleShape,
                color = Color(0xFF0E1116).copy(alpha = 0.85f),
                shadowElevation = 4.dp,
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Code,
                        contentDescription = "Kéo so sánh Trước / Sau",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        // Corner labels
        CornerBadge(
            text = "Trước",
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(10.dp)
        )
        CornerBadge(
            text = "Sau",
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(10.dp)
        )

        if (zoom > 1.05f) {
            Surface(
                color = Color(0xFF0E1116).copy(alpha = 0.8f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(10.dp)
                    .clickable {
                        zoom = 1f
                        pan = Offset.Zero
                    }
            ) {
                Text(
                    text = String.format(Locale.US, "%.1fx • Đặt lại", zoom),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun CornerBadge(
    text: String,
    modifier: Modifier = Modifier
) {
    Surface(
        color = Color(0xFF0E1116).copy(alpha = 0.72f),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}
