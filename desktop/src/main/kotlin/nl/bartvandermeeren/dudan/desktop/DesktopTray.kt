package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CallEnd
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberDialogState
import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.MouseInfo
import java.awt.Point
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.live.knownCall
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
import nl.bartvandermeeren.dudan.ui.components.DudanMark
import nl.bartvandermeeren.dudan.ui.components.GlassDefaults
import nl.bartvandermeeren.dudan.ui.settings.label
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.theme.Sky
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * dudan's icon in the notification area. A click opens dudan, as does a click on one of its notifications.
 * Windows draws an AWT tray icon's own menu as a Windows 95 menu that can't be styled, so a right click
 * calls [onMenu] with the pointer's place instead, and [TrayMenuWindow] draws dudan's menu there.
 */
class DesktopTray(image: Image, tooltip: String, private val onOpen: () -> Unit, private val onMenu: (Point) -> Unit) {
    private val icon: TrayIcon? = if (SystemTray.isSupported()) TrayIcon(image, tooltip) else null

    init {
        icon?.apply {
            // On a Mac this would stretch the 18 pt picture to the height of the menu bar.
            isImageAutoSize = HostOs.current != HostOs.MacOS
            // A double click, or a click on a notification. On macOS Java sends it for the press of a right click and nothing else.
            if (HostOs.current != HostOs.MacOS) addActionListener { onOpen() }
            addMouseListener(object : MouseAdapter() {
                override fun mouseReleased(e: MouseEvent) {
                    when {
                        // The pointer from MouseInfo: a tray event's own point can be in unscaled pixels on a scaled screen.
                        e.isPopupTrigger || e.button == MouseEvent.BUTTON3 -> onMenu(MouseInfo.getPointerInfo()?.location ?: e.locationOnScreen)
                        e.button == MouseEvent.BUTTON1 && e.clickCount == 1 -> onOpen()
                    }
                }
            })
            runCatching { SystemTray.getSystemTray().add(this) }
        }
    }

    fun notify(title: String, body: String) {
        icon?.displayMessage(title, body, TrayIcon.MessageType.NONE)
    }

    fun remove() {
        icon?.let { runCatching { SystemTray.getSystemTray().remove(it) } }
    }
}

/** What dudan says once its window closes and there are no keys to name: where its icon still is. */
internal fun stillRunning(os: HostOs = HostOs.current): StringResource =
    if (os == HostOs.MacOS) Res.string.desktop_menu_bar_running_plain else Res.string.desktop_tray_running_plain

/** The quick question's keys as the texts about the tray name them, or null when there are none that work here. */
@Composable
private fun quickKeysLabel(vm: MainViewModel, os: HostOs = HostOs.current): String? {
    val prefs by vm.prefs.collectAsState()
    return prefs.shortcut(ShortcutAction.QuickAsk)
        ?.takeIf { vm.shortcutSupported && Shortcuts.savedProblem(ShortcutAction.QuickAsk, it, os) == null }
        ?.label(os)
}

/** The same as [stillRunning], for when there are keys to name. */
private fun stillRunningWithKeys(os: HostOs): StringResource =
    if (os == HostOs.MacOS) Res.string.desktop_menu_bar_running else Res.string.desktop_tray_running

/** What to say when the window closes for the first time. A state, because the window keeps the close callback it started with. */
@Composable
internal fun rememberTrayNotice(vm: MainViewModel, os: HostOs = HostOs.current): State<String> =
    rememberUpdatedState(quickKeysLabel(vm, os)?.let { stringResource(stillRunningWithKeys(os), it) } ?: stringResource(stillRunning(os)))

private val MenuWidth = 336.dp
/** Room around the card for its shadow; the window itself is transparent. */
private val MenuMargin = 14.dp
/** Base three items (Open, Quick ask, Quit), a divider, and padding: 6 + 44 + 44 + 9 + 44 + 6. */
private val BaseMenuHeight = 153.dp
private val MenuItemHeight = 44.dp

/**
 * The tray icon's menu, drawn by dudan: open, a quick question with its keys, unified Start/Stop
 * Dudan Live, Dudan Live settings, and quit. It opens beside [at], above the pointer when there's
 * room, as Windows 11 places a tray menu, and goes away with Esc, a choice or a click anywhere else.
 */
@Composable
fun TrayMenuWindow(
    at: Point,
    vm: MainViewModel,
    onOpen: () -> Unit,
    onQuickAsk: () -> Unit,
    onToggleLive: (() -> Unit)? = null,
    onLiveSettings: (() -> Unit)? = null,
    onCall: () -> Unit = {},
    onQuit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val settings by vm.settings.collectAsState()
    val prefs by vm.prefs.collectAsState()
    val liveState by vm.live.state.collectAsState()
    val session by vm.live.conversation.state.collectAsState()
    val running = vm.calls.current
    val callState = running?.state?.collectAsState()?.value?.takeUnless { it.finished }
    val offered = knownCall(vm)
    val call = when {
        running != null && callState != null -> TrayCall(running.name, callState.muted.takeIf { callState.connectedAt != null }, onCall,
            running::toggleMute) { running.end() }
        running == null && offered != null -> TrayCall(offered.agent.ifBlank { settings.assistantName }, onOpen = onCall)
        else -> null
    }
    val extraRows = (call?.rows ?: 0) + (if (onToggleLive != null) 1 else 0) + (if (onLiveSettings != null) 1 else 0)
    val cardHeight = BaseMenuHeight + MenuItemHeight * extraRows
    val size = DpSize(MenuWidth + MenuMargin * 2, cardHeight + MenuMargin * 2)
    val position = remember(at, extraRows) { menuPosition(at, size) }
    val dialog = rememberDialogState(position = position, size = size)
    // A call can connect, or a server answer, while the menu is open.
    LaunchedEffect(position, size) {
        dialog.size = size
        dialog.position = position
    }
    DialogWindow(
        onCloseRequest = onDismiss,
        state = dialog,
        title = "dudan",
        undecorated = true,
        transparent = true,
        resizable = false,
        onPreviewKeyEvent = { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                onDismiss()
                true
            } else {
                false
            }
        },
    ) {
        DisposableEffect(window) {
            window.isAlwaysOnTop = true
            val focus = object : WindowAdapter() {
                override fun windowLostFocus(e: WindowEvent) = onDismiss()
            }
            window.addWindowFocusListener(focus)
            window.toFront()
            window.requestFocus()
            onDispose { window.removeWindowFocusListener(focus) }
        }
        DudanTheme(settings.reduceTransparency, Accent.from(settings.accent), Sky.from(settings.sky), prefs.textScale, settings.harness, settings.themeMode) {
            Box(Modifier.fillMaxSize().padding(MenuMargin), contentAlignment = Alignment.BottomCenter) {
                val liveBadge = when {
                    session.active && (session.paused || liveState.alwaysOnPaused) ->
                        stringResource(Res.string.desktop_live_tray_paused)
                    session.active && session.connected ->
                        stringResource(Res.string.desktop_live_tray_listening)
                    session.active ->
                        stringResource(Res.string.pref_on)
                    prefs.live.enabled ->
                        stringResource(Res.string.pref_on)
                    else ->
                        stringResource(Res.string.pref_off)
                }
                TrayMenu(
                    quickKeys = quickKeysLabel(vm),
                    onOpen = { onDismiss(); onOpen() },
                    onQuickAsk = { onDismiss(); onQuickAsk() },
                    liveActive = session.active,
                    liveStatus = liveBadge,
                    onToggleLive = onToggleLive?.let { cb -> { onDismiss(); cb() } },
                    onLiveSettings = onLiveSettings?.let { cb -> { onDismiss(); cb() } },
                    call = call,
                    onDone = onDismiss,
                    onQuit = { onDismiss(); onQuit() },
                )
            }
        }
    }
}

/** Start a call, or control the running one without its window. [muted] is null until there is a microphone to mute. */
internal class TrayCall(val name: String, val muted: Boolean? = null, val onOpen: () -> Unit,
                        val onMute: () -> Unit = {}, val onHangUp: (() -> Unit)? = null) {
    val rows get() = 1 + (if (muted != null) 1 else 0) + (if (onHangUp != null) 1 else 0)
}

/** The menu's card: open dudan, a quick question with its keys, unified Live toggle, Live settings, and quit. */
@Composable
internal fun TrayMenu(
    quickKeys: String?,
    onOpen: () -> Unit,
    onQuickAsk: () -> Unit,
    onQuit: () -> Unit,
    modifier: Modifier = Modifier,
    liveActive: Boolean = false,
    liveStatus: String? = null,
    onToggleLive: (() -> Unit)? = null,
    onLiveSettings: (() -> Unit)? = null,
    call: TrayCall? = null,
    onDone: () -> Unit = {},
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .fillMaxWidth()
            .shadow(18.dp, shape)
            .clip(shape)
            .background(Palette.MenuSolid)
            .border(GlassDefaults.Border, shape)
            .padding(6.dp),
    ) {
        TrayMenuItem(icon = { DudanMark(size = 20.dp) }, label = stringResource(Res.string.desktop_tray_open), onClick = onOpen)
        TrayMenuItem(icon = { ItemIcon(Icons.Outlined.Bolt) }, label = stringResource(Res.string.desktop_tray_quick_ask), keys = quickKeys, onClick = onQuickAsk)
        if (call != null) {
            val active = call.onHangUp != null
            TrayMenuItem(icon = { ItemIcon(Icons.Outlined.Call) },
                label = if (active) stringResource(Res.string.desktop_call_return) else stringResource(Res.string.desktop_call_dial, call.name),
                onClick = { onDone(); call.onOpen() })
            if (call.muted != null) TrayMenuItem(icon = { ItemIcon(if (call.muted) Icons.Outlined.Mic else Icons.Outlined.MicOff) },
                label = stringResource(if (call.muted) Res.string.desktop_call_tray_unmute else Res.string.desktop_call_tray_mute),
                onClick = { onDone(); call.onMute() })
            if (call.onHangUp != null) TrayMenuItem(icon = { ItemIcon(Icons.Outlined.CallEnd) },
                label = stringResource(Res.string.call_hang_up), onClick = { onDone(); call.onHangUp.invoke() })
        }
        if (onToggleLive != null) {
            TrayMenuItem(
                icon = { ItemIcon(if (liveActive) Icons.Outlined.Stop else DudanIcons.Live) },
                label = stringResource(
                    if (liveActive) Res.string.desktop_live_tray_stop
                    else Res.string.desktop_live_tray_start,
                ),
                keys = liveStatus,
                onClick = onToggleLive,
            )
        }
        if (onLiveSettings != null) {
            TrayMenuItem(
                icon = { ItemIcon(Icons.Outlined.Tune) },
                label = stringResource(Res.string.desktop_live_tray_settings),
                onClick = onLiveSettings,
            )
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).height(1.dp).background(Palette.Hairline))
        TrayMenuItem(icon = { ItemIcon(Icons.Outlined.PowerSettingsNew) }, label = stringResource(Res.string.desktop_tray_quit), onClick = onQuit)
    }
}

@Composable
private fun ItemIcon(icon: ImageVector) {
    Icon(icon, contentDescription = null, tint = Palette.TextSecondary, modifier = Modifier.size(20.dp))
}

@Composable
private fun TrayMenuItem(icon: @Composable () -> Unit, label: String, keys: String? = null, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(MenuItemHeight)
            .clip(RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) { icon() }
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (keys != null) {
            Spacer(Modifier.size(4.dp))
            Text(keys, style = MaterialTheme.typography.labelSmall, color = Palette.TextTertiary, maxLines = 1)
        }
    }
}

/**
 * Where the menu's window goes for a click at [at]: its card's bottom corner at the pointer, to the left
 * when the pointer is near the right edge, kept inside the screen's work area, so off the taskbar.
 */
private fun menuPosition(at: Point, size: DpSize): WindowPosition {
    val config = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
        .map { it.defaultConfiguration }
        .firstOrNull { it.bounds.contains(at) }
        ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
    val insets = Toolkit.getDefaultToolkit().getScreenInsets(config)
    val area = config.bounds.apply {
        x += insets.left
        y += insets.top
        width -= insets.left + insets.right
        height -= insets.top + insets.bottom
    }
    val w = size.width.value.toInt()
    val h = size.height.value.toInt()
    val margin = MenuMargin.value.toInt()
    val x = (if (at.x + w - margin > area.x + area.width) at.x - w + margin else at.x - margin).coerceIn(area.x, area.x + area.width - w)
    val y = (if (at.y - h + margin >= area.y) at.y - h + margin else at.y - margin).coerceIn(area.y, area.y + area.height - h)
    return WindowPosition(x.dp, y.dp)
}
