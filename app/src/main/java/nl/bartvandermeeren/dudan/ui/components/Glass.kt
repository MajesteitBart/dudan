package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import java.util.function.Consumer
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalReduceTransparency
import nl.bartvandermeeren.dudan.ui.theme.Palette

object GlassDefaults {
    val WindowBlur = 28.dp
    val CardShape = RoundedCornerShape(24.dp)
}

fun Modifier.pane(shape: Shape, color: Color = Color.Unspecified, outline: Color? = null): Modifier {
    if (color == Color.Unspecified) return composed { pane(shape, Palette.Surface, outline) }
    val filled = clip(shape).background(color)
    return if (outline != null) filled.border(1.dp, outline, shape) else filled
}

fun Modifier.outlined(shape: Shape, fill: Color = Color.Transparent, outline: Color = Palette.Outline): Modifier =
    clip(shape).background(fill).border(1.dp, outline, shape)

/** Opaque list groups keep contrast stable over both reading backgrounds. */
fun Modifier.glass(shape: Shape): Modifier = composed {
    clip(shape).background(Palette.ChromeSolid)
}

/**
 * The container color for a surface in its own window (dialog, sheet, overlay panel). Translucent
 * [glass] only while the system blurs what's behind the window; over a sharp background, or with
 * Reduce transparency, the [solid] version keeps text off whatever app or chat shows through.
 */
@Composable
fun windowGlass(glass: Color, solid: Color): Color =
    if (LocalReduceTransparency.current || !rememberCrossWindowBlurEnabled()) solid else glass

/** Whether the system currently blurs behind windows; battery saver and a developer option can turn it off. */
@Composable
fun rememberCrossWindowBlurEnabled(): Boolean {
    val context = LocalContext.current
    val windowManager = remember(context) { context.getSystemService(WindowManager::class.java) } ?: return false
    var enabled by remember(windowManager) { mutableStateOf(windowManager.isCrossWindowBlurEnabled) }
    DisposableEffect(windowManager) {
        val listener = Consumer<Boolean> { enabled = it }
        windowManager.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
        onDispose { windowManager.removeCrossWindowBlurEnabledListener(listener) }
    }
    return enabled
}

/**
 * Blurs everything behind the dialog or sheet window this is composed in. The app's own blur stops at
 * its window, so these get their frost from the system compositor. Off with Reduce transparency.
 */
@Composable
fun BlurBehindWindow(radius: Dp = GlassDefaults.WindowBlur) {
    val view = LocalView.current
    val px = with(LocalDensity.current) { radius.roundToPx() }
    val enabled = !LocalReduceTransparency.current
    DisposableEffect(view, px, enabled) {
        val window = generateSequence<View>(view) { it.parent as? View }
            .firstNotNullOfOrNull { (it as? DialogWindowProvider)?.window }
        if (window != null) {
            if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply { blurBehindRadius = if (enabled) px else 0 }
        }
        onDispose { }
    }
}

/** An [AlertDialog] as a pane of glass over the blurred app. */
@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(28.dp)
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            BlurBehindWindow()
            title()
        },
        text = text,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
        shape = shape,
        containerColor = windowGlass(Palette.Sheet, Palette.SheetSolid),
    )
}

@Composable
fun GlassDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        shape = RoundedCornerShape(22.dp),
        containerColor = Palette.MenuSolid,
        border = null,
        content = content,
    )
}

@Composable
fun GlassMenuItem(icon: ImageVector, title: String, detail: String?, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = Palette.TextPrimary, maxLines = 1)
                if (detail != null) {
                    Text(detail, style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        leadingIcon = { Icon(icon, contentDescription = null, tint = Palette.Icon, modifier = Modifier.size(22.dp)) },
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp),
        modifier = Modifier.widthIn(min = 320.dp),
    )
}

@Composable
fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    val accent = LocalAccent.current
    Row(modifier.pane(CircleShape, Palette.Code, outline = Palette.Hairline).padding(4.dp)) {
        options.forEach { (value, label) ->
            val active = value == selected
            Box(
                Modifier
                    .clip(CircleShape)
                    .then(if (active) Modifier.background(accent.color.copy(alpha = if (accent == Accent.Moon) 0.1f else 0.22f)).border(1.dp, accent.color.copy(alpha = 0.4f), CircleShape) else Modifier)
                    .clickable { onSelect(value) }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (active) Palette.TextPrimary else Palette.TextSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}

/** A setting that is on or off: the name, what it does in grey underneath, and a switch in the accent color. */
@Composable
fun Toggle(title: String, detail: String, checked: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .toggleable(checked, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = onChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        }
        DudanSwitch(checked)
    }
}

/** Shows whether something is on. The row around it does the switching. */
@Composable
internal fun DudanSwitch(checked: Boolean) {
    Switch(
        checked = checked,
        onCheckedChange = null,
        colors = SwitchDefaults.colors(
            checkedTrackColor = if (LocalAccent.current == Accent.Moon) Palette.Send else LocalAccent.current.color,
            checkedThumbColor = if (LocalAccent.current == Accent.Blue || LocalAccent.current == Accent.Moon) Color.White else LocalAccent.current.on,
            checkedBorderColor = Color.Transparent,
            uncheckedTrackColor = Palette.TextSecondary.copy(alpha = 0.6f),
            uncheckedThumbColor = Color.White,
            uncheckedBorderColor = Palette.Outline,
        ),
    )
}

@Composable
fun CtaButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector = Icons.AutoMirrored.Rounded.ArrowForward,
    busy: @Composable (() -> Unit)? = null,
) {
    val accent = LocalAccent.current
    Row(
        modifier.clip(CircleShape).background(if (enabled) accent.color else Palette.Disabled)
            .clickable(enabled = enabled, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 22.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        busy?.invoke()
        Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
            color = if (enabled) accent.on else Palette.TextTertiary)
        Icon(icon, null, tint = if (enabled) accent.on else Palette.TextTertiary,
            modifier = Modifier.padding(start = 10.dp).size(20.dp))
    }
}
