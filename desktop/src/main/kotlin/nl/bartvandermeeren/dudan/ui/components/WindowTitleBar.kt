package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.ChromeRectDp
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

val WindowControlsButtonWidth: Dp = 46.dp
val WindowControlsHeight: Dp = 52.dp
val WindowControlsTotalWidth: Dp = WindowControlsButtonWidth * 3

@Immutable
data class WindowChromeState(
    val active: Boolean = false,
    val controlsWidth: Dp = 0.dp,
    val isMaximized: Boolean = false,
    val onMinimize: () -> Unit = {},
    val onToggleMaximize: () -> Unit = {},
    val onClose: () -> Unit = {},
    val onSetDragRect: (Any, ChromeRectDp) -> Unit = { _, _ -> },
    val onRemoveDragRect: (Any) -> Unit = {},
    val onSetExcludeRect: (Any, ChromeRectDp) -> Unit = { _, _ -> },
    val onRemoveExcludeRect: (Any) -> Unit = {},
)

val LocalWindowChrome = compositionLocalOf { WindowChromeState() }

/**
 * Registers this non-interactive header region with Windows WM_NCHITTEST as HTCAPTION.
 * Native Windows dragging, Aero Snap, unmaximize-on-drag, double-click maximize, and
 * right-click system menu all work directly through Win32 without stealing clicks from buttons.
 */
fun Modifier.windowDragRegion(): Modifier = composed {
    val chrome = LocalWindowChrome.current
    if (!chrome.active) return@composed this
    val density = LocalDensity.current.density
    val token = remember { Any() }
    DisposableEffect(chrome, token) {
        onDispose { chrome.onRemoveDragRect(token) }
    }
    onGloballyPositioned { coords ->
        if (!coords.isAttached) return@onGloballyPositioned
        val b = coords.boundsInRoot()
        if (b.width > 0f && b.height > 0f) {
            chrome.onSetDragRect(
                token,
                ChromeRectDp(b.left / density, b.top / density, b.right / density, b.bottom / density),
            )
        }
    }
}

/** Excludes an interactive control from HTCAPTION hit-testing when it sits inside or above a drag region. */
fun Modifier.windowDragExclude(): Modifier = composed {
    val chrome = LocalWindowChrome.current
    if (!chrome.active) return@composed this
    val density = LocalDensity.current.density
    val token = remember { Any() }
    DisposableEffect(chrome, token) {
        onDispose { chrome.onRemoveExcludeRect(token) }
    }
    onGloballyPositioned { coords ->
        if (!coords.isAttached) return@onGloballyPositioned
        val b = coords.boundsInRoot()
        if (b.width > 0f && b.height > 0f) {
            chrome.onSetExcludeRect(
                token,
                ChromeRectDp(b.left / density, b.top / density, b.right / density, b.bottom / density),
            )
        }
    }
}

/** Crisp Windows 11 minimize, maximize/restore, and close buttons anchored at the top-right corner. */
@Composable
fun WindowControls(
    modifier: Modifier = Modifier,
    forceLightIcons: Boolean = false,
) {
    val chrome = LocalWindowChrome.current
    if (!chrome.active) return
    val fg = if (forceLightIcons) Color(0xFFECEFF4) else Palette.TextPrimary
    val hoverBg = if (forceLightIcons) Color.White.copy(alpha = 0.12f) else Palette.TextPrimary.copy(alpha = 0.08f)

    Row(modifier.windowDragExclude()) {
        CaptionButton(
            description = stringResource(Res.string.desktop_window_minimize),
            hoverColor = hoverBg,
            iconColor = fg,
            hoverIconColor = fg,
            onClick = chrome.onMinimize,
        ) { color ->
            Canvas(Modifier.size(11.dp)) {
                val y = size.height * 0.5f
                drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.15.dp.toPx(), cap = StrokeCap.Square)
            }
        }
        CaptionButton(
            description = stringResource(if (chrome.isMaximized) Res.string.desktop_window_restore else Res.string.desktop_window_maximize),
            hoverColor = hoverBg,
            iconColor = fg,
            hoverIconColor = fg,
            onClick = chrome.onToggleMaximize,
        ) { color ->
            val maximized = chrome.isMaximized
            Canvas(Modifier.size(11.dp)) {
                val stroke = 1.15.dp.toPx()
                if (maximized) {
                    val backOffset = 2.dp.toPx()
                    val box = size.width - backOffset
                    drawLine(color, Offset(backOffset, stroke / 2), Offset(size.width, stroke / 2), strokeWidth = stroke)
                    drawLine(color, Offset(size.width - stroke / 2, 0f), Offset(size.width - stroke / 2, box), strokeWidth = stroke)
                    drawRect(
                        color = color,
                        topLeft = Offset(0f, backOffset),
                        size = Size(box, box),
                        style = Stroke(stroke),
                    )
                } else {
                    val pad = stroke / 2
                    drawRect(
                        color = color,
                        topLeft = Offset(pad, pad),
                        size = Size(size.width - stroke, size.height - stroke),
                        style = Stroke(stroke),
                    )
                }
            }
        }
        CaptionButton(
            description = stringResource(Res.string.desktop_window_close),
            hoverColor = Color(0xFFC42B1C),
            iconColor = fg,
            hoverIconColor = Color.White,
            onClick = chrome.onClose,
        ) { color ->
            Canvas(Modifier.size(10.dp)) {
                val stroke = 1.2.dp.toPx()
                drawLine(color, Offset(0f, 0f), Offset(size.width, size.height), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(color, Offset(size.width, 0f), Offset(0f, size.height), strokeWidth = stroke, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun CaptionButton(
    description: String,
    hoverColor: Color,
    iconColor: Color,
    hoverIconColor: Color,
    onClick: () -> Unit,
    glyph: @Composable (Color) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .size(WindowControlsButtonWidth, WindowControlsHeight)
            .background(if (hovered) hoverColor else Color.Transparent)
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        glyph(if (hovered) hoverIconColor else iconColor)
    }
}
