package io.reclone.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/**
 * The single entry point for ReClone's look.
 *
 * Dynamic colour follows the device wallpaper on Android 12+ so the app feels native there,
 * and falls back to the branded indigo scheme below on older devices. Every screen is wrapped
 * exactly once (in `MainActivity` / `AddAppActivity`), so there is no per-screen theming.
 */
@Composable
fun ReCloneTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)

        darkTheme -> DarkColors
        else -> LightColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = ReCloneTypography,
        shapes = ReCloneShapes,
        content = content
    )
}

/** Shared spacing scale, so padding is never a magic number inside a screen. */
object Spacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 16.dp
    val lg = 24.dp
    val xl = 32.dp
}
