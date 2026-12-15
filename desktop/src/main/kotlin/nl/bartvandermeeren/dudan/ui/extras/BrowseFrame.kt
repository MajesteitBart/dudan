package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.ChatPanelButton
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.glass
import nl.bartvandermeeren.dudan.ui.components.windowDragRegion
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

internal val BrowseBlue = Color(0xFF1469D7)
internal val BrowseOrange = Color(0xFFE56F16)
internal val BrowseGreen = Color(0xFF128161)
internal val BrowseViolet = Color(0xFF7351CA)

@Composable
internal fun BrowseBadge(icon: ImageVector, tint: Color = BrowseBlue) {
    Box(Modifier.size(36.dp).background(tint, RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(21.dp))
    }
}

internal fun Modifier.listCard(shape: Shape = RoundedCornerShape(24.dp)) = fillMaxWidth()
    .padding(horizontal = 16.dp)
    .glass(shape)

/** Give the title space above the controls. On a short window, leave that space to the content. */
@Composable
internal fun ScreenFrame(
    title: String?,
    onBack: (() -> Unit)?,
    header: @Composable (() -> Unit)? = null,
    expanded: Boolean = false,
    action: @Composable (() -> Unit)? = null,
    sidebar: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    SectionPanes(sidebar) {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Palette.Background),
            contentAlignment = Alignment.TopCenter,
        ) {
            val density = LocalDensity.current
            val room = if (expanded && maxHeight >= 560.dp && density.fontScale < 1.6f)
                minOf(maxHeight * 0.235f, 206.dp) else 0.dp
            var fraction by remember { mutableFloatStateOf(1f) }
            val range = with(density) { room.toPx() }
            val scroll = remember(range) {
                object : NestedScrollConnection {
                    private fun resize(delta: Float): Offset {
                        if (range == 0f || delta == 0f) return Offset.Zero
                        val old = fraction
                        fraction = (old + delta / range).coerceIn(0f, 1f)
                        return Offset(0f, (fraction - old) * range)
                    }

                    override fun onPreScroll(available: Offset, source: NestedScrollSource) =
                        resize(available.y.coerceAtMost(0f))

                    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
                        resize(available.y.coerceAtLeast(0f))
                }
            }
            val large = room > 0.dp && fraction > 0.55f && title != null
            val chromeEnd = LocalWindowChrome.current.controlsWidth
            val rightMargin = ((maxWidth - minOf(maxWidth, 880.dp)) / 2).coerceAtLeast(0.dp)
            val rowChromeEnd = (chromeEnd - rightMargin).coerceAtLeast(0.dp)
            Column(Modifier.widthIn(max = 880.dp).fillMaxSize().nestedScroll(scroll)) {
                if (room > 0.dp) Box(
                    Modifier.fillMaxWidth().height(room * fraction).windowDragRegion().padding(start = 24.dp, end = 24.dp, top = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (large) Text(
                        title.orEmpty(),
                        style = MaterialTheme.typography.headlineLarge,
                        textAlign = TextAlign.Center,
                        color = Palette.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .padding(start = 12.dp, end = 12.dp + if (room * fraction < 44.dp) rowChromeEnd else 0.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ChatPanelButton()
                    if (onBack != null) PlainIconButton(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        stringResource(Res.string.action_back),
                        onClick = onBack,
                        size = 44.dp,
                        iconSize = 24.dp,
                    )
                    Box(
                        Modifier.weight(1f).then(if (header == null) Modifier.heightIn(min = 48.dp).windowDragRegion() else Modifier),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (header != null) header()
                        else if (!large && title != null) Text(
                            title,
                            style = MaterialTheme.typography.titleLarge,
                            color = Palette.TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    action?.invoke()
                }
                content()
            }
        }
    }
}
