package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** Kept for API compatibility with screens that reference LocalHazeState. */
val LocalHazeState = staticCompositionLocalOf<HazeState?> { null }

object GlassDefaults {
    val Border: BorderStroke @Composable get() = BorderStroke(1.dp, Palette.Hairline)
    val SolidBorder: BorderStroke @Composable get() = BorderStroke(1.dp, Palette.Outline)
    val WindowBlur = 28.dp
    val CardShape = RoundedCornerShape(24.dp)
}

/** A quiet surface inside a card: a flat fill, optionally with a hairline. */
fun Modifier.pane(shape: Shape, color: Color = Color.Unspecified, outline: Color? = null): Modifier {
    if (color == Color.Unspecified) return composed { pane(shape, Palette.Surface, outline) }
    val filled = clip(shape).background(color)
    return if (outline != null) filled.border(1.dp, outline, shape) else filled
}

fun Modifier.outlined(shape: Shape, fill: Color = Color.Transparent, outline: Color = Palette.Outline): Modifier =
    clip(shape).background(fill).border(1.dp, outline, shape)

/** Opaque list groups keep contrast stable over both light and dark reading backgrounds. */
fun Modifier.glass(
    shape: Shape,
    @Suppress("UNUSED_PARAMETER") tint: Color = Color.Unspecified,
    @Suppress("UNUSED_PARAMETER") blur: Boolean = true,
    @Suppress("UNUSED_PARAMETER") blurRadius: Dp = 0.dp,
    @Suppress("UNUSED_PARAMETER") border: Boolean = false,
    solid: Color = Color.Unspecified,
    @Suppress("UNUSED_PARAMETER") wash: Color = Color.Unspecified,
): Modifier = composed {
    val fill = if (solid == Color.Unspecified) Palette.ChromeSolid else solid
    val clipped = clip(shape).background(fill)
    if (border || !LocalDark.current) clipped.border(1.dp, Palette.Hairline, shape) else clipped
}

@Suppress("UNUSED_PARAMETER")
@Composable
fun windowGlass(glass: Color, solid: Color): Color = solid

/** Neutral backdrop matching Android's reading surface. */
@Composable
fun GlassBackdrop(modifier: Modifier = Modifier, @Suppress("UNUSED_PARAMETER") glow: Boolean = false, @Suppress("UNUSED_PARAMETER") dim: Boolean = false) {
    Box(modifier.background(Palette.Background))
}

/** In-window modal dialog matching Android's neutral sheet surface. */
@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(28.dp)
    Overlay(onDismissRequest) {
        Column(
            Modifier
                .widthIn(min = 320.dp, max = 460.dp)
                .clip(shape)
                .background(Palette.SheetSolid)
                .border(1.dp, Palette.Hairline, shape)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .then(modifier)
                .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ProvideTextStyle(MaterialTheme.typography.headlineSmall.copy(color = Palette.TextPrimary)) { title() }
            ProvideTextStyle(MaterialTheme.typography.bodyMedium.copy(color = Palette.TextSecondary)) { text() }
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                dismissButton()
                confirmButton()
            }
        }
    }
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
        border = BorderStroke(1.dp, Palette.Hairline),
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
                    .then(if (active) Modifier.background(accent.color.copy(alpha = if (accent == Accent.Moon) 0.14f else 0.22f)).border(1.dp, accent.color.copy(alpha = 0.45f), CircleShape) else Modifier)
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

/** A setting that is on or off: the name, what it does underneath, and a switch in the accent color. */
@Composable
fun Toggle(title: String, detail: String, checked: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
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
        modifier.clip(CircleShape).background(if (enabled) accent.fill else Palette.Disabled)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 22.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        busy?.invoke()
        Text(
            label,
            Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) accent.onFill else Palette.TextTertiary,
        )
        Icon(
            icon,
            null,
            tint = if (enabled) accent.onFill else Palette.TextTertiary,
            modifier = Modifier.padding(start = 10.dp).size(20.dp),
        )
    }
}
