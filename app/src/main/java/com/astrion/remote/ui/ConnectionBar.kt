package com.astrion.remote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** False while HA is unreachable, so controls can avoid looking like a press worked. */
val LocalHaConnected = staticCompositionLocalOf { true }

/**
 * Connection problem bar. Drawn over the page rather than in its layout, so nothing moves.
 * The height is chosen to end just above the first text or button on every page (the top
 * ~38px of each page is blank card padding); check all pages before making it taller.
 */
@Composable
fun ConnectionBar(message: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(27.dp)
            .background(Color(0xFFC62828)),
        contentAlignment = Alignment.Center
    ) {
        Text(message, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}
