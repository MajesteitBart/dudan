package nl.bartvandermeeren.dudan.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.chat.HoverLabel
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

enum class Screen { Chat, Activity, Settings, Search, Skills, Jobs, Library, ChatFiles }

// The sidebar is the only column beside the chat or section detail.
internal fun sidebarWidth(width: Int): Int = (width * .30f).toInt().coerceIn(264, 320)

internal val Screen.usesChatList: Boolean
    get() = this == Screen.Chat

internal fun showChatList(screen: Screen, wide: Boolean, docked: Boolean, listOpen: Boolean) =
    if (wide) docked && screen.usesChatList else screen == Screen.Chat && listOpen

internal class ChatPanel(
    val screen: Screen,
    val visible: Boolean,
    val width: Dp,
    val toggle: () -> Unit,
    val navigate: (Screen) -> Unit,
    val newChat: () -> Unit,
)

internal val LocalChatPanel = compositionLocalOf<ChatPanel?> { null }

@Composable
internal fun ChatPanelButton() {
    val panel = LocalChatPanel.current ?: return
    PlainIconButton(
        DudanIcons.SidePanel,
        stringResource(if (panel.visible) Res.string.sidebar_hide else Res.string.sidebar_show),
        onClick = panel.toggle,
        iconSize = 22.dp,
    )
}

internal enum class Destination(val screen: Screen, val label: StringResource, val icon: ImageVector) {
    Chats(Screen.Chat, Res.string.inbox_title, Icons.Outlined.Forum),
    Media(Screen.Library, Res.string.nav_media, Icons.Outlined.GridView),
    Skills(Screen.Skills, Res.string.skills, Icons.Outlined.AutoStories),
    Tasks(Screen.Jobs, Res.string.nav_tasks, Icons.Outlined.Schedule),
    Settings(Screen.Settings, Res.string.settings, Icons.Outlined.Settings),
    ;

    fun matches(current: Screen) = screen == current || (this == Media && current == Screen.ChatFiles)
}

internal fun compactDestination(screen: Screen, inbox: Boolean): Destination? =
    Destination.entries.firstOrNull { it.matches(screen) && (it != Destination.Chats || inbox) }

/** New chat and the menu with every section, as one connected group: round outside, nearly square where they meet. */
@Composable
internal fun DestinationBar(selected: Destination?, onNewChat: () -> Unit, navigate: (Screen) -> Unit) {
    val accent = LocalAccent.current
    val fill = accent.soft.copy(alpha = .16f)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).height(44.dp)
                .clip(RoundedCornerShape(topStart = 22.dp, bottomStart = 22.dp, topEnd = 6.dp, bottomEnd = 6.dp)).background(fill)
                .clickable(role = Role.Button, onClick = onNewChat).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(DudanIcons.NewChat, null, Modifier.size(20.dp), tint = accent.soft)
            Text(
                stringResource(Res.string.new_chat),
                color = accent.soft,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box {
            var open by remember { mutableStateOf(false) }
            val menu = stringResource(Res.string.nav_menu)
            HoverLabel(menu) {
                Box(
                    Modifier.size(width = 52.dp, height = 44.dp)
                        .clip(RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 22.dp, bottomEnd = 22.dp)).background(fill)
                        .clickable(role = Role.Button) { open = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Menu, menu, Modifier.size(22.dp), tint = accent.soft)
                }
            }
            GlassDropdownMenu(open, onDismissRequest = { open = false }) {
                for (dest in Destination.entries) DropdownMenuItem(
                    text = { Text(stringResource(dest.label), color = Palette.TextPrimary) },
                    leadingIcon = { Icon(dest.icon, null, tint = Palette.Icon) },
                    trailingIcon = { if (dest == selected) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = accent.soft) },
                    onClick = { open = false; if (dest != selected) navigate(dest.screen) },
                )
            }
        }
    }
}
