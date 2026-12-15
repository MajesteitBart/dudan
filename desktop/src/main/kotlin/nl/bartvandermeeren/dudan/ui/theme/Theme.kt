package nl.bartvandermeeren.dudan.ui.theme

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.awt.Toolkit
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import nl.bartvandermeeren.dudan.data.Harness

val LocalDark = staticCompositionLocalOf { true }

@Composable
@ReadOnlyComposable
private fun tone(dark: Long, light: Long) = Color(if (LocalDark.current) dark else light)

/** Neutral reading surfaces matching the Android app. Only the greeting uses the selected sky. */
object Palette {
    val Background: Color @Composable @ReadOnlyComposable get() = tone(0xFF000000, 0xFFF4F4F6)
    val ChromeSolid: Color @Composable @ReadOnlyComposable get() = tone(0xFF1B1B1D, 0xFFFFFFFF)
    val Surface: Color @Composable @ReadOnlyComposable get() = tone(0xFF28282C, 0xFFEAEAEE)
    val Card: Color @Composable @ReadOnlyComposable get() = tone(0xFF323237, 0xFFE1E5EB)
    val Code: Color @Composable @ReadOnlyComposable get() = tone(0xFF17171A, 0xFFECEEF2)
    val TextPrimary: Color @Composable @ReadOnlyComposable get() = tone(0xFFF8F8FA, 0xFF131316)
    val TextSecondary: Color @Composable @ReadOnlyComposable get() = tone(0xFFBFC0C6, 0xFF52545C)
    val TextTertiary: Color @Composable @ReadOnlyComposable get() = tone(0xFFAFB1BB, 0xFF5F616C)
    val Danger: Color @Composable @ReadOnlyComposable get() = tone(0xFFFFABAC, 0xFFA1272B)
    val Success: Color @Composable @ReadOnlyComposable get() = tone(0xFF83DEAC, 0xFF126438)
    val Send: Color @Composable @ReadOnlyComposable get() = tone(0xFF479AFF, 0xFF0068CC)
    val SidebarGlass: Color @Composable @ReadOnlyComposable get() = tone(0xFF09090A, 0xFFF4F4F6)
    val MenuSolid: Color @Composable @ReadOnlyComposable get() = tone(0xFF28282B, 0xFFFFFFFF)
    val SheetSolid: Color @Composable @ReadOnlyComposable get() = tone(0xFF1C1C1F, 0xFFFFFFFF)
    val OverlaySolid: Color @Composable @ReadOnlyComposable get() = tone(0xFF17171B, 0xFFFAFAFC)
    val Icon: Color @Composable @ReadOnlyComposable get() = TextPrimary
    val ButtonText: Color @Composable @ReadOnlyComposable get() = TextPrimary
    val Menu: Color @Composable @ReadOnlyComposable get() = MenuSolid
    val Sheet: Color @Composable @ReadOnlyComposable get() = SheetSolid
    val OverlayGlass: Color @Composable @ReadOnlyComposable get() = OverlaySolid.copy(alpha = 0.96f)
    val GlassWash: Color @Composable @ReadOnlyComposable get() = ChromeSolid
    val Composer: Color @Composable @ReadOnlyComposable get() = Surface
    val Chrome: Color @Composable @ReadOnlyComposable get() = ChromeSolid
    val Live: Color @Composable @ReadOnlyComposable get() = Surface
    val Button: Color @Composable @ReadOnlyComposable get() = Card
    val Disabled: Color @Composable @ReadOnlyComposable get() = Card
    val BackdropEdge = Color.Black
    val Hairline = Color(0x40808289)
    val Outline = Color(0x80808289)
    val InlineCode = Color(0x28808090)
    val DangerPane = Color(0x29FF5A6A)
    val WarningPane = Color(0x26F5B84A)

    // The orb's gradient stops and glows, used for accents and the backdrop.
    val OrbViolet = Color(0xFFB867F7)
    val OrbIndigo = Color(0xFF7061F1)
    val OrbBlue = Color(0xFF4A63EE)
    val GlowViolet = Color(0xFF7A5CFF)
    val GlowBlue = Color(0xFF2A5BFF)

    // Accent colors for the overlay and Live glows.
    val SparkBlue = Color(0xFF4C8DF6)
    val SparkViolet = Color(0xFF8E6CF1)
    val SparkRose = Color(0xFFF2728C)
    val SparkAmber = Color(0xFFF5A623)
}

// The Android app's font files, copied onto the classpath by the build (see desktop/build.gradle.kts).
val GoogleSans = FontFamily(
    Font("fonts/google_sans_flex_400.ttf", FontWeight.Normal),
    Font("fonts/google_sans_flex_500.ttf", FontWeight.Medium),
    Font("fonts/google_sans_flex_600.ttf", FontWeight.SemiBold),
)

val GoogleSansCode = FontFamily(
    Font("fonts/google_sans_code_400.ttf", FontWeight.Normal),
    Font("fonts/google_sans_code_500.ttf", FontWeight.Medium),
)

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, spacing: Float = 0f) = TextStyle(
    fontFamily = GoogleSans,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = spacing.sp,
)

val DudanTypography = Typography(
    displayLarge = style(44, 52),
    displayMedium = style(36, 44),
    displaySmall = style(32, 40, spacing = -0.2f),
    headlineLarge = style(30, 38),
    headlineMedium = style(26, 34),
    headlineSmall = style(23, 30),
    titleLarge = style(21, 28, FontWeight.SemiBold),
    titleMedium = style(17, 24, FontWeight.Medium),
    titleSmall = style(15, 20, FontWeight.Medium),
    bodyLarge = style(16, 24),
    bodyMedium = style(15, 22),
    bodySmall = style(14, 20),
    labelLarge = style(15, 20, FontWeight.Medium),
    labelMedium = style(13, 16, FontWeight.Medium),
    labelSmall = style(12, 16, FontWeight.Medium),
)

@Composable
private fun dudanColors(accent: Accent) = (if (LocalDark.current) darkColorScheme() else lightColorScheme()).copy(
    primary = accent.soft,
    onPrimary = if (LocalDark.current) Color.Black else Color.White,
    primaryContainer = Palette.Send,
    onPrimaryContainer = if (LocalDark.current) Color.Black else Color.White,
    secondary = Palette.TextSecondary,
    onSecondary = Palette.Background,
    secondaryContainer = Palette.Card,
    onSecondaryContainer = Palette.TextPrimary,
    background = Palette.Background,
    onBackground = Palette.TextPrimary,
    surface = Palette.ChromeSolid,
    onSurface = Palette.TextPrimary,
    surfaceVariant = Palette.Surface,
    onSurfaceVariant = Palette.TextSecondary,
    surfaceContainerLowest = Palette.Background,
    surfaceContainerLow = Palette.ChromeSolid,
    surfaceContainer = Palette.ChromeSolid,
    surfaceContainerHigh = Palette.MenuSolid,
    surfaceContainerHighest = Palette.Card,
    inverseSurface = Palette.TextPrimary,
    inverseOnSurface = Palette.Background,
    outline = Palette.TextSecondary,
    outlineVariant = Palette.Hairline,
    error = Palette.Danger,
    onError = Palette.Background,
    scrim = Color.Black,
)

/**
 * True when translucent effects should turn into solid panels: the user asked for less transparency,
 * or Windows' contrast theme is active.
 */
val LocalReduceTransparency = staticCompositionLocalOf { false }
val LocalHarness = staticCompositionLocalOf { Harness.Default }

/** [textScale] is Settings' text size: it scales every text, as Windows' own text size does. */
@Composable
fun DudanTheme(
    reduceTransparency: Boolean = false,
    accent: Accent = Accent.Blue,
    sky: Sky = Sky.Dusk,
    textScale: Float = 1f,
    harness: Harness = Harness.Default,
    themeMode: String = "dark",
    content: @Composable () -> Unit,
) {
    val reduced = reduceTransparency || rememberSystemHighContrast()
    val systemDark = rememberSystemDarkTheme(themeMode == "system")
    val dark = when (themeMode) {
        "light" -> false
        "system" -> systemDark
        else -> true
    }
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDark provides dark,
        LocalHarness provides harness,
        LocalReduceTransparency provides reduced,
        LocalAccent provides accent,
        LocalSky provides sky,
        LocalDensity provides Density(density.density, density.fontScale * textScale),
    ) {
        MaterialTheme(colorScheme = dudanColors(accent), typography = DudanTypography, content = content)
    }
}

/** Resolves dark/light for window chrome without needing an inner composition. */
fun resolveDarkTheme(themeMode: String?): Boolean = when (themeMode) {
    "light" -> false
    "system" -> windowsDarkTheme()
    else -> true
}

@Composable
internal fun rememberSystemDarkTheme(watch: Boolean): Boolean {
    var dark by remember { mutableStateOf(windowsDarkTheme()) }
    LaunchedEffect(watch) {
        if (!watch) return@LaunchedEffect
        dark = windowsDarkTheme()
        while (true) {
            delay(5_000)
            dark = windowsDarkTheme()
        }
    }
    return dark
}

private fun windowsDarkTheme(): Boolean = runCatching {
    val key = "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize"
    if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, key, "AppsUseLightTheme")) {
        Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, key, "AppsUseLightTheme") == 0
    } else true
}.getOrDefault(true)

/**
 * Windows' contrast themes (Settings > Accessibility > Contrast themes). AWT reports the setting but
 * not its changes, so it's read again every few seconds.
 */
@Composable
private fun rememberSystemHighContrast(): Boolean {
    var on by remember { mutableStateOf(windowsHighContrast()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            on = windowsHighContrast()
        }
    }
    return on
}

private fun windowsHighContrast(): Boolean =
    Toolkit.getDefaultToolkit().getDesktopProperty("win.highContrast.on") as? Boolean ?: false
