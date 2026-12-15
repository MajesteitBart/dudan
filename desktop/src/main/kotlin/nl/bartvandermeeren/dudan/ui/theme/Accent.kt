package nl.bartvandermeeren.dudan.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import nl.bartvandermeeren.dudan.desktop.res.*
import org.jetbrains.compose.resources.StringResource

/**
 * The accent the user picked in Settings. [color] fills the send button, the selection bar, switches
 * and the primary choice, with dark [on] ink on it; every accent is light enough for that ink to stay
 * above 7:1. [soft] adapts to light and dark surfaces for links and small text, and [glow] tints the
 * low light in the sky. Moon keeps the original white.
 */
enum class Accent(val color: Color, val on: Color, private val pale: Color, val glow: Color, val label: StringResource) {
    Moon(Color(0xFFF4F4F8), Color(0xFF1E1C3A), Color(0xFFD3D9FF), Color(0xFFC08AB4), Res.string.accent_moon),
    Lavender(Color(0xFFB7A6FF), Color(0xFF1B1542), Color(0xFFD9D0FF), Color(0xFFA98BE0), Res.string.accent_lavender),
    Blue(Color(0xFF479AFF), Color(0xFF041128), Color(0xFF8DC1FF), Color(0xFF7FA0E6), Res.string.accent_blue),
    Teal(Color(0xFF55D9C9), Color(0xFF062520), Color(0xFFABEEE5), Color(0xFF62BFC0), Res.string.accent_teal),
    Green(Color(0xFF82DD9C), Color(0xFF0B2814), Color(0xFFBFEFCC), Color(0xFF86C79A), Res.string.accent_green),
    Amber(Color(0xFFF7C85C), Color(0xFF2B1E02), Color(0xFFFAE0A6), Color(0xFFD8A26C), Res.string.accent_amber),
    Coral(Color(0xFFFF9787), Color(0xFF30100C), Color(0xFFFFC8BF), Color(0xFFE0898C), Res.string.accent_coral),
    Pink(Color(0xFFF59CCE), Color(0xFF2F0C22), Color(0xFFF9CAE5), Color(0xFFD58BBE), Res.string.accent_pink),
    ;

    val soft: Color
        @Composable @ReadOnlyComposable
        get() = if (LocalDark.current) pale else when (this) {
            Moon, Blue -> Color(0xFF005CB8)
            Lavender -> Color(0xFF5941AD)
            Teal -> Color(0xFF00685F)
            Green -> Color(0xFF166430)
            Amber -> Color(0xFF804800)
            Coral -> Color(0xFF9A3024)
            Pink -> Color(0xFF982061)
        }

    /** Filled control color that stays legible in both Dark and Light modes (Moon adapts to charcoal in Light mode). */
    val fill: Color
        @Composable @ReadOnlyComposable
        get() = if (this == Moon && !LocalDark.current) Color(0xFF1A1B1E) else color

    val onFill: Color
        @Composable @ReadOnlyComposable
        get() = if (this == Moon && !LocalDark.current) Color.White else on

    /** The user's bubble tint. */
    val bubble: Color get() = color.copy(alpha = if (this == Moon) 0.14f else 0.24f)

    companion object {
        /** The stored name, or Blue for anything unknown. */
        fun from(name: String?): Accent = entries.firstOrNull { it.name == name } ?: Blue
    }
}

val LocalAccent = staticCompositionLocalOf { Accent.Blue }
