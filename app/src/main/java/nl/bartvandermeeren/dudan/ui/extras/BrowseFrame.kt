package nl.bartvandermeeren.dudan.ui.extras

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.ChatPanelButton
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.glass
import nl.bartvandermeeren.dudan.ui.theme.Palette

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
        if (onBack != null) BackHandler(onBack = onBack)
        BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding(),
            contentAlignment = Alignment.TopCenter) {
            val density = LocalDensity.current
            val room = if (expanded && maxHeight >= 560.dp && density.fontScale < 1.6f)
                minOf(maxHeight * 0.235f, 206.dp) else 0.dp
            var fraction by rememberSaveable { mutableFloatStateOf(1f) }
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
            Column(Modifier.widthIn(max = 880.dp).fillMaxSize().nestedScroll(scroll)) {
                if (room > 0.dp) Box(Modifier.fillMaxWidth().height(room * fraction).padding(horizontal = 24.dp),
                    contentAlignment = Alignment.Center) {
                    if (large) Text(title.orEmpty(), style = MaterialTheme.typography.headlineLarge,
                        textAlign = TextAlign.Center, color = Palette.TextPrimary, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChatPanelButton()
                    if (onBack != null) PlainIconButton(Icons.AutoMirrored.Rounded.ArrowBack,
                        stringResource(R.string.action_back), onClick = onBack, size = 48.dp, iconSize = 24.dp)
                    Box(Modifier.weight(1f)) {
                        if (header != null) header()
                        else if (!large && title != null) Text(title, style = MaterialTheme.typography.titleLarge,
                            color = Palette.TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() })
                    }
                    action?.invoke()
                }
                content()
            }
        }
    }
}
