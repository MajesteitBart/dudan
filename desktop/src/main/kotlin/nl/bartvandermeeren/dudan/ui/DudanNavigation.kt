package nl.bartvandermeeren.dudan.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.chat.HoverLabel
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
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

@Composable
internal fun DestinationTabs(selected: Destination?, onNewChat: () -> Unit, navigate: (Screen) -> Unit) {
    val accent = LocalAccent.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BoxWithConstraints(Modifier.weight(1f).clip(CircleShape).background(Palette.Surface).padding(horizontal = 4.dp)) {
            val width = maxWidth / Destination.entries.size
            if (selected != null) {
                val offset by animateDpAsState(width * selected.ordinal, tween(220), label = "Active section")
                Box(
                    Modifier.offset(x = offset).width(width).height(48.dp).padding(vertical = 4.dp)
                        .background(accent.soft.copy(alpha = .16f), CircleShape),
                )
            }
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                for (dest in Destination.entries) {
                    val label = stringResource(dest.label)
                    Box(Modifier.weight(1f)) {
                        HoverLabel(label) {
                            Box(
                                Modifier.fillMaxWidth().height(48.dp).clip(CircleShape)
                                    .selectable(selected == dest, role = Role.Tab) {
                                        if (selected != dest) navigate(dest.screen)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    dest.icon,
                                    label,
                                    Modifier.size(22.dp),
                                    tint = if (selected == dest) accent.soft else Palette.TextPrimary,
                                )
                            }
                        }
                    }
                }
            }
        }
        val newChat = stringResource(Res.string.new_chat)
        HoverLabel(newChat) {
            Box(
                Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(accent.fill)
                    .clickable(role = Role.Button, onClick = onNewChat),
                contentAlignment = Alignment.Center,
            ) {
                Icon(DudanIcons.NewChat, newChat, Modifier.size(23.dp), tint = accent.onFill)
            }
        }
    }
}
