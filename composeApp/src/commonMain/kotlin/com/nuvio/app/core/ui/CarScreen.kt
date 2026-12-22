package com.nuvio.app.core.ui

import androidx.compose.runtime.staticCompositionLocalOf

/** True on the Android Auto surface: short and wide, so pages keep only what picks something to play. */
val LocalCarScreen = staticCompositionLocalOf { false }
