package com.yinsu.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.yinsu.app.data.local.ThemeMode
import com.yinsu.app.data.local.Vibrance

/** 预设主题色（浅色值；深色自动提亮） */
data class ThemeColorOption(val name: String, val light: Color, val dark: Color)

internal val BrandBlue = Color(0xFF007AFF)
private val LegacyGreen = Color(0xFF0A7A6A)

val ThemeColors: List<ThemeColorOption> = listOf(
    ThemeColorOption("海洋蓝", BrandBlue, Color(0xFF4AA8FF)),
    ThemeColorOption("青绿", LegacyGreen, Color(0xFF4FD8BE)),
    ThemeColorOption("紫罗兰", Color(0xFFAF52DE), Color(0xFFC98BF0)),
    ThemeColorOption("珊瑚红", Color(0xFFFF2D55), Color(0xFFFF6B8A)),
    ThemeColorOption("玫红", Color(0xFFFF3B30), Color(0xFFFF7066)),
    ThemeColorOption("琥珀橙", Color(0xFFFF9500), Color(0xFFFFB84D)),
    ThemeColorOption("明黄", Color(0xFFD9A400), Color(0xFFFFDD55)),
    ThemeColorOption("薄荷绿", Color(0xFF2FA84F), Color(0xFF5FE07E)),
    ThemeColorOption("石墨灰", Color(0xFF6E6E73), Color(0xFFAAAAAF)),
)

/** 品牌色标记：用于判断是否走动态取色 */
val LocalIsBrandColor = staticCompositionLocalOf { true }

/**
 * 根据背景色决定前景色（黑/白），解决橙黄主题配白字看不清的问题。
 * WCAG 相对亮度阈值 0.45。
 */
fun onPrimaryFor(background: Color): Color {
    val lum = background.relativeLuminance()
    return if (lum > 0.45f) Color(0xFF1A1A1A) else Color.White
}

/** 深色主题下提亮主题色，保证对比度 */
fun liftForDark(base: Color): Color {
    return if (base.relativeLuminance() > 0.30f) base else base.lighten(0.38f)
}

private fun Color.relativeLuminance(): Float {
    fun channel(v: Float): Float =
        if (v <= 0.03928f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    return 0.2126f * channel(red) + 0.7152f * channel(green) + 0.0722f * channel(blue)
}

private fun Color.lighten(amount: Float): Color {
    val r = (red + (1f - red) * amount).coerceIn(0f, 1f)
    val g = (green + (1f - green) * amount).coerceIn(0f, 1f)
    val b = (blue + (1f - blue) * amount).coerceIn(0f, 1f)
    return Color(r, g, b, alpha)
}

private fun buildScheme(seed: Color, dark: Boolean, brandDefault: Boolean): androidx.compose.material3.ColorScheme {
    val primary = if (dark) liftForDark(seed) else seed
    val onPrimary = onPrimaryFor(primary)
    val container = if (dark) primary.copy(alpha = 1f).darken(0.62f) else seed.lighten(0.78f)
    val onContainer = if (dark) seed.lighten(0.80f) else seed.darken(0.42f)

    return if (dark) {
        darkColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = container,
            onPrimaryContainer = onContainer,
            secondary = Color(0xFF9CCBFF),
            onSecondary = Color(0xFF002F55),
            secondaryContainer = Color(0xFF1C3654),
            onSecondaryContainer = Color(0xFFD2E5FF),
            background = Color(0xFF10151C),
            onBackground = Color(0xFFE1E7EF),
            surface = Color(0xFF10151C),
            onSurface = Color(0xFFE1E7EF),
            surfaceVariant = Color(0xFF253042),
            onSurfaceVariant = Color(0xFFABB6C6),
            surfaceContainer = Color(0xFF181F2A),
            surfaceContainerHigh = Color(0xFF202A38),
            surfaceContainerHighest = Color(0xFF253042),
            outline = Color(0xFF707D8E),
            outlineVariant = Color(0xFF303D50),
            error = Color(0xFFFFB4AB),
            onError = Color(0xFF690005),
            errorContainer = Color(0xFF93000A),
        )
    } else {
        lightColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = container,
            onPrimaryContainer = onContainer,
            secondary = Color(0xFF465F7F),
            onSecondary = Color(0xFFFFFFFF),
            secondaryContainer = Color(0xFFD7E7FE),
            onSecondaryContainer = Color(0xFF0C2542),
            background = Color(0xFFFAFCFF),
            onBackground = Color(0xFF181D26),
            surface = Color(0xFFFAFCFF),
            onSurface = Color(0xFF181D26),
            surfaceVariant = Color(0xFFDCE6F3),
            onSurfaceVariant = Color(0xFF414C5C),
            surfaceContainer = Color(0xFFF0F5FC),
            surfaceContainerHigh = Color(0xFFE9F0FA),
            surfaceContainerHighest = Color(0xFFE2EBF7),
            outline = Color(0xFF707B8B),
            outlineVariant = Color(0xFFC1CCD9),
            error = Color(0xFFBA1A1A),
            onError = Color(0xFFFFFFFF),
            errorContainer = Color(0xFFFFDAD6),
        )
    }
}

private fun Color.darken(amount: Float): Color {
    val r = (red * (1f - amount)).coerceIn(0f, 1f)
    val g = (green * (1f - amount)).coerceIn(0f, 1f)
    val b = (blue * (1f - amount)).coerceIn(0f, 1f)
    return Color(r, g, b, alpha)
}

@Composable
fun YinsuTheme(
    themeMode: ThemeMode = ThemeMode.System,
    seedColor: Color = BrandBlue,
    vibrance: Vibrance = Vibrance.Vibrant,
    content: @Composable () -> Unit,
) {
    val dark = when (themeMode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }
    val isBrand = seedColor == BrandBlue
    val context = LocalContext.current

    val scheme = if (Build.VERSION.SDK_INT >= 31 && seedColor == LegacyGreen && vibrance == Vibrance.Vibrant) {
        // 保留老版青绿预设的行为；默认蓝色不被系统壁纸覆盖。
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        buildScheme(seedColor, dark, isBrand)
    }

    CompositionLocalProvider(LocalIsBrandColor provides isBrand) {
        MaterialTheme(
            colorScheme = scheme,
            typography = YinsuTypography,
            shapes = YinsuShapes,
            content = content,
        )
    }
}
