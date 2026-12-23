package com.nuvio.app.core.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.staticCompositionLocalOf

/** True on the Android Auto surface: short and wide, so pages keep only what picks something to play. */
val LocalCarScreen = staticCompositionLocalOf { false }

/** Same fact as [LocalCarScreen], for stream and player code that runs outside composition. */
var CarScreenActive: Boolean = false

val CarCornerRadius = 4.dp

@Composable
fun carRadius(phone: Dp): Dp = if (LocalCarScreen.current) CarCornerRadius else phone
