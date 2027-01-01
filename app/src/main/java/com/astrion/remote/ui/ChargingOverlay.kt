package com.astrion.remote.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shown for a few seconds when the remote is dropped on its charging base, then faded out
 * before the screen sleeps. Deliberately cheap to draw: one Canvas and one looping float,
 * because this chip drops frames if the animation does real work per frame.
 *
 * [fade] is driven by the caller so the whole overlay can dim to black before sleeping.
 */
@Composable
fun ChargingOverlay(levelPct: Int, charging: Boolean, fade: Float = 1f) {
    val transition = rememberInfiniteTransition(label = "charge")
    // A slow sweep that fills toward the current level and restarts — reads as "charging"
    // without implying the battery is fuller than it is.
    val sweep by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "sweep"
    )

    val level = levelPct.coerceIn(0, 100) / 100f
    val accent = if (levelPct <= 15) Color(0xFFFF7043) else Color(0xFF4DD0E1)

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF060B12))
            .alpha(fade),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Canvas(Modifier.size(150.dp, 250.dp)) {
                val capH = size.height * 0.05f
                val bodyTop = capH + 6.dp.toPx()
                val bodyH = size.height - bodyTop
                val w = size.width

                // cap
                drawRoundRect(
                    color = accent.copy(alpha = 0.85f),
                    topLeft = Offset(w * 0.34f, 0f),
                    size = Size(w * 0.32f, capH),
                    cornerRadius = CornerRadius(4.dp.toPx())
                )
                // shell
                drawRoundRect(
                    color = accent.copy(alpha = 0.35f),
                    topLeft = Offset(0f, bodyTop),
                    size = Size(w, bodyH),
                    cornerRadius = CornerRadius(14.dp.toPx()),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3.dp.toPx())
                )

                // fill, from the bottom up to the real level
                val inset = 8.dp.toPx()
                val innerH = bodyH - inset * 2
                val fillH = innerH * level
                if (fillH > 0f) {
                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            listOf(accent.copy(alpha = 0.55f), accent.copy(alpha = 0.95f))
                        ),
                        topLeft = Offset(inset, bodyTop + inset + (innerH - fillH)),
                        size = Size(w - inset * 2, fillH),
                        cornerRadius = CornerRadius(8.dp.toPx())
                    )
                }

                // charging sweep: a soft band travelling up the fill
                if (charging && fillH > 0f) {
                    val bandH = innerH * 0.22f
                    val top = bodyTop + inset + innerH - (innerH + bandH) * sweep
                    val visibleTop = top.coerceAtLeast(bodyTop + inset + (innerH - fillH))
                    val visibleBottom = (top + bandH).coerceAtMost(bodyTop + inset + innerH)
                    if (visibleBottom > visibleTop) {
                        drawRoundRect(
                            brush = Brush.verticalGradient(
                                listOf(Color.Transparent, Color.White.copy(alpha = 0.30f), Color.Transparent),
                                startY = visibleTop,
                                endY = visibleBottom
                            ),
                            topLeft = Offset(inset, visibleTop),
                            size = Size(w - inset * 2, visibleBottom - visibleTop),
                            cornerRadius = CornerRadius(8.dp.toPx())
                        )
                    }
                }
            }

            Box(Modifier.height(18.dp))
            Text(
                "$levelPct%",
                color = Color.White,
                fontSize = 46.sp,
                style = MaterialTheme.typography.displaySmall
            )
            Text(
                if (charging) "Charging" else "On base",
                color = accent,
                modifier = Modifier.padding(top = 2.dp),
                style = MaterialTheme.typography.titleMedium
            )
        }
    }
}
