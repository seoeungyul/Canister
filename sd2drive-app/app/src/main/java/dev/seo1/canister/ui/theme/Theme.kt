package dev.seo1.canister.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Android 12 미만용 고정 팔레트 (시드: 청록 #00696D)
private val Light = lightColorScheme(
    primary = Color(0xFF00696D), onPrimary = Color.White,
    primaryContainer = Color(0xFF9CF1F4), onPrimaryContainer = Color(0xFF002021),
    secondary = Color(0xFF4A6364), onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCE8E9), onSecondaryContainer = Color(0xFF051F20),
    tertiary = Color(0xFF4D5F7C), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD5E3FF), onTertiaryContainer = Color(0xFF071C36),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF4FBFA), onBackground = Color(0xFF161D1D),
    surface = Color(0xFFF4FBFA), onSurface = Color(0xFF161D1D),
    surfaceVariant = Color(0xFFDAE4E4), onSurfaceVariant = Color(0xFF3F4949),
    outline = Color(0xFF6F7979),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFEEF5F4),
    surfaceContainer = Color(0xFFE9EFEE), surfaceContainerHigh = Color(0xFFE3E9E9),
    surfaceContainerHighest = Color(0xFFDDE4E3),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF80D4D8), onPrimary = Color(0xFF003739),
    primaryContainer = Color(0xFF004F52), onPrimaryContainer = Color(0xFF9CF1F4),
    secondary = Color(0xFFB0CCCD), onSecondary = Color(0xFF1B3435),
    secondaryContainer = Color(0xFF324B4C), onSecondaryContainer = Color(0xFFCCE8E9),
    tertiary = Color(0xFFB5C7E9), onTertiary = Color(0xFF1F314C),
    tertiaryContainer = Color(0xFF364863), onTertiaryContainer = Color(0xFFD5E3FF),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0E1515), onBackground = Color(0xFFDDE4E3),
    surface = Color(0xFF0E1515), onSurface = Color(0xFFDDE4E3),
    surfaceVariant = Color(0xFF3F4949), onSurfaceVariant = Color(0xFFBEC8C8),
    outline = Color(0xFF889393),
    surfaceContainerLowest = Color(0xFF091010), surfaceContainerLow = Color(0xFF161D1D),
    surfaceContainer = Color(0xFF1A2121), surfaceContainerHigh = Color(0xFF252B2B),
    surfaceContainerHighest = Color(0xFF2F3636),
)

@Composable
fun Sd2DriveTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val ctx = LocalContext.current
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        }
        dark -> Dark
        else -> Light
    }
    MaterialExpressiveTheme(
        colorScheme = colors,
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
