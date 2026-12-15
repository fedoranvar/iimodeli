package org.dom.iimodeli.app

import android.content.SharedPreferences
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import org.dom.design.tokens.DomColors
import org.dom.design.tokens.DomTokens
import org.dom.design.tokens.DomTokens.Radius
import org.dom.design.tokens.DomTokens.Type

val LocalEnglish = staticCompositionLocalOf { false }

@Composable fun tr(
    ru: String,
    en: String,
): String = if (LocalEnglish.current) en else ru

@Composable fun ModelTheme(
    prefs: SharedPreferences,
    content: @Composable () -> Unit,
) {
    val dark =
        when (prefs.getString("theme", "system")) {
            "light" -> false
            "dark" -> true
            else -> isSystemInDarkTheme()
        }
    val palette = prefs.getString("palette", "dom")
    val context = LocalContext.current
    val activity = androidx.activity.compose.LocalActivity.current
    val view = androidx.compose.ui.platform.LocalView.current
    SideEffect {
        activity?.let {
            val bars =
                androidx.core.view.WindowCompat
                    .getInsetsController(it.window, view)
            bars.isAppearanceLightStatusBars = !dark
            bars.isAppearanceLightNavigationBars = !dark
        }
    }
    val scheme =
        when {
            palette == "dynamic" && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            palette == "base16" -> if (dark) darkColorScheme(primary = Color(0xff61afef), onPrimary = Color(0xff101216), primaryContainer = Color(0xff33485e), onPrimaryContainer = Color(0xffe6edf3), secondary = Color(0xff98c379), tertiary = Color(0xffc678dd), background = Color(0xff282c34), surface = Color(0xff282c34), onSurface = Color(0xffabb2bf), surfaceVariant = Color(0xff353b45), outline = Color(0xff7f848e), error = Color(0xffe06c75)) else lightColorScheme(primary = Color(0xff4078f2), onPrimary = Color.White, secondary = Color(0xff527426), tertiary = Color(0xffa626a4), background = Color(0xfffafafa), surface = Color(0xfffafafa), onSurface = Color(0xff383a42), surfaceVariant = Color(0xffe5e5e6), outline = Color(0xff696c77), error = Color(0xffc42735))
            palette == "classic" -> if (dark) darkColorScheme() else lightColorScheme()
            else -> domScheme(if (dark) DomTokens.dark else DomTokens.light, dark)
        }
    CompositionLocalProvider(LocalEnglish provides (prefs.getString("language", "ru") == "en")) {
        MaterialTheme(
            colorScheme = scheme,
            typography = domTypography,
            shapes = domShapes,
            content = content,
        )
    }
}

private fun domScheme(
    colors: DomColors,
    dark: Boolean,
): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val inverse = if (dark) DomTokens.light else DomTokens.dark
    return base.copy(
        primary = colors.accent,
        onPrimary = colors.background,
        primaryContainer = colors.action,
        onPrimaryContainer = colors.onAction,
        secondary = colors.accent,
        onSecondary = colors.background,
        secondaryContainer = colors.selected,
        onSecondaryContainer = colors.onSelected,
        tertiary = colors.info,
        onTertiary = colors.background,
        tertiaryContainer = colors.raised,
        onTertiaryContainer = colors.info,
        background = colors.background,
        onBackground = colors.text,
        surface = colors.surface,
        onSurface = colors.text,
        surfaceVariant = colors.raised,
        onSurfaceVariant = colors.secondary,
        surfaceTint = Color.Transparent,
        inverseSurface = inverse.surface,
        inverseOnSurface = inverse.text,
        inversePrimary = inverse.accent,
        error = colors.error,
        onError = colors.background,
        errorContainer = colors.raised,
        onErrorContainer = colors.error,
        outline = colors.border,
        outlineVariant = colors.divider,
        surfaceBright = colors.raised,
        surfaceDim = colors.background,
        surfaceContainerLowest = colors.background,
        surfaceContainerLow = colors.background,
        surfaceContainer = colors.surface,
        surfaceContainerHigh = colors.raised,
        surfaceContainerHighest = colors.raised,
    )
}

private val domShapes =
    Shapes(
        extraSmall = RoundedCornerShape(Radius.small),
        small = RoundedCornerShape(Radius.control),
        medium = RoundedCornerShape(Radius.panel),
        large = RoundedCornerShape(Radius.dialog),
        extraLarge = RoundedCornerShape(Radius.dialog),
    )

private val domTypography =
    Typography(
        displayLarge = Type.display,
        displayMedium = Type.display,
        displaySmall = Type.heading,
        headlineLarge = Type.heading,
        headlineMedium = Type.heading,
        headlineSmall = Type.title,
        titleLarge = Type.title,
        titleMedium = Type.label,
        titleSmall = Type.label,
        bodyLarge = Type.body,
        bodyMedium = Type.label,
        bodySmall = Type.caption,
        labelLarge = Type.label,
        labelMedium = Type.caption,
        labelSmall = Type.caption,
    )
