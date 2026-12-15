package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.SidebarHeader
import nl.bartvandermeeren.dudan.ui.chat.SidebarTools
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** The screen owns selection and filters. Hiding its directory leaves the detail composed. */
@Composable
internal fun SectionPanes(sidebar: (@Composable () -> Unit)?, detail: @Composable () -> Unit) {
    val panel = LocalChatPanel.current
    if (panel == null || sidebar == null) {
        detail()
        return
    }
    Row(Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = panel.visible,
            enter = expandHorizontally(tween(240), expandFrom = Alignment.Start) + fadeIn(),
            exit = shrinkHorizontally(tween(200), shrinkTowards = Alignment.Start) + fadeOut(),
        ) {
            Row {
                Column(Modifier.width(panel.width).fillMaxHeight().background(Palette.Background)) {
                    SidebarHeader(
                        docked = true,
                        onChats = { panel.navigate(Screen.Chat) },
                        onSearch = if (panel.screen == Screen.Search) null else ({ panel.navigate(Screen.Search) }),
                        onNewChat = panel.newChat,
                    )
                    Box(Modifier.weight(1f).fillMaxWidth()) { sidebar() }
                    SidebarTools(panel.screen, panel.navigate)
                }
                VerticalDivider(color = Palette.Hairline)
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight()) { detail() }
    }
}

@Composable
internal fun DirectoryRow(
    title: String,
    selected: Boolean,
    subtitle: String? = null,
    count: Int? = null,
    onClick: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val accent = LocalAccent.current.soft
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(16.dp))
            .background(if (selected) accent.copy(alpha = .14f) else Color.Transparent)
            .selectable(selected) { focus.clearFocus(); onClick() }
            .heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (selected) accent else Palette.TextPrimary,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (count != null) Text(count.toString(), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
    }
}
