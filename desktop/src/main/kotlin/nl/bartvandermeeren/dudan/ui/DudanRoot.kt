package nl.bartvandermeeren.dudan.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import nl.bartvandermeeren.dudan.desktop.chatTitle
import nl.bartvandermeeren.dudan.desktop.res.Res
import nl.bartvandermeeren.dudan.desktop.res.desktop_link_failed
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.chat.ChatPane
import nl.bartvandermeeren.dudan.ui.chat.GroupEditor
import nl.bartvandermeeren.dudan.ui.chat.Sidebar
import nl.bartvandermeeren.dudan.ui.components.GlassBackdrop
import nl.bartvandermeeren.dudan.ui.components.LocalHazeState
import nl.bartvandermeeren.dudan.ui.components.LocalOverlayHost
import nl.bartvandermeeren.dudan.ui.components.LocalThreadTitles
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.ui.components.WindowControls
import nl.bartvandermeeren.dudan.ui.components.chatLinks
import nl.bartvandermeeren.dudan.ui.extras.ActivityScreen
import nl.bartvandermeeren.dudan.ui.extras.JobsScreen
import nl.bartvandermeeren.dudan.ui.extras.LibraryScreen
import nl.bartvandermeeren.dudan.ui.extras.OlderFileMessage
import nl.bartvandermeeren.dudan.ui.extras.SearchScreen
import nl.bartvandermeeren.dudan.ui.extras.SkillsScreen
import nl.bartvandermeeren.dudan.ui.openui.DocumentLayout
import nl.bartvandermeeren.dudan.ui.chat.CardHosts
import nl.bartvandermeeren.dudan.ui.settings.SettingsScreen
import nl.bartvandermeeren.dudan.ui.settings.SetupScreen
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.theme.Sky
import org.jetbrains.compose.resources.getString

/** The surface, theme, and in-window overlay host shared by every dudan window. */
@Composable
fun DudanSurface(vm: MainViewModel, overlay: OverlayHost, content: @Composable () -> Unit) {
    val settings by vm.settings.collectAsState()
    val prefs by vm.prefs.collectAsState()
    DudanTheme(
        reduceTransparency = settings.reduceTransparency,
        accent = Accent.from(settings.accent),
        sky = Sky.from(settings.sky),
        textScale = prefs.textScale,
        harness = settings.harness,
        themeMode = settings.themeMode,
    ) {
        val haze = rememberHazeState()
        Box(Modifier.fillMaxSize().background(Palette.Background)) {
            GlassBackdrop(Modifier.hazeSource(haze))
            val links = remember(vm) {
                chatLinks(vm::followThreadLink) { vm.notify(Res.string.desktop_link_failed) }
            }
            CompositionLocalProvider(LocalHazeState provides haze, LocalOverlayHost provides overlay, LocalUriHandler provides links) {
                content()
                overlay.Layers()
                WindowControls(
                    modifier = Modifier.align(Alignment.TopEnd),
                    forceLightIcons = overlay.hasDarkFullBleed,
                )
            }
        }
    }
}

/**
 * The main window, matching current Dudan Fold layout:
 * - Wide windows (>= 600.dp): collapsible left sidebar for Chats or section directory + detail pane.
 * - Compact windows (< 600.dp): slide-in chat list + bottom destination tabs.
 * Before a server is set up it shows Setup.
 */
@Composable
fun DudanRoot(vm: MainViewModel, overlay: OverlayHost, actions: ChatHostActions, shortcutTaken: Boolean) {
    val settings by vm.settings.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(vm) {
        vm.notices.collect { notice ->
            val result = snackbar.showSnackbar(
                getString(notice.text, *notice.args.toTypedArray()),
                actionLabel = notice.action?.let { getString(it.label) },
            )
            if (result == SnackbarResult.ActionPerformed) notice.action?.run?.invoke()
        }
    }

    DudanSurface(vm, overlay) {
        Box(Modifier.fillMaxSize()) {
            key(settings.server) {
                if (!settings.isConfigured) {
                    SetupScreen(vm, settings)
                } else {
                    DudanScreens(vm, actions, shortcutTaken)
                    nl.bartvandermeeren.dudan.live.CallPrompt(vm)
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp)) { data ->
                Snackbar(
                    data,
                    actionColor = LocalAccent.current.soft,
                    shape = RoundedCornerShape(18.dp),
                    containerColor = Palette.MenuSolid,
                    contentColor = Palette.TextPrimary,
                    modifier = Modifier.widthIn(max = 560.dp),
                )
            }
        }
    }
}

@Composable
private fun DudanScreens(vm: MainViewModel, actions: ChatHostActions, shortcutTaken: Boolean) {
    val settings by vm.settings.collectAsState()
    val conversation by vm.conversation.collectAsState()
    val sessions by vm.sessions.collectAsState()
    val currentId by vm.currentId.collectAsState()
    val screen = vm.screen
    val pages = rememberSaveableStateHolder()
    val focus = LocalFocusManager.current
    var listOpen by remember { mutableStateOf(false) }

    val titles = remember(sessions.items) {
        sessions.items.associate { it.id to it.chatTitle }
    }

    fun openChat(id: String) {
        listOpen = false
        vm.openSession(id)
    }

    fun today() {
        listOpen = false
        if (!conversation.showGreeting) vm.newChat() else vm.screen = Screen.Chat
    }

    fun inbox() {
        focus.clearFocus()
        listOpen = true
        vm.sidebarOpen = true
        vm.screen = Screen.Chat
        vm.refreshSessions()
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val docked = vm.sidebarOpen
        val cards = remember(conversation.messages, conversation.cardChoices) { conversation.savedCards() }
        val document = vm.openDocument?.takeIf { it.first == conversation.sessionId && screen == Screen.Chat }
            ?.let { cards[it.second] }?.takeIf { it.isDocument }
        // The chat keeps its composer beside an open document, so on anything but a very wide window the list makes room.
        val yields = document != null && wide && maxWidth < 1100.dp
        val listDocked = docked && !yields
        val showInbox = showChatList(screen, wide, listDocked, listOpen)
        val cover = !wide && showInbox
        val tab = if (!wide) compactDestination(screen, cover) else null
        val sidebar = sidebarWidth(maxWidth.value.toInt()).dp
        val back: () -> Unit = {
            vm.screen = if (vm.browseTargets.returnToResults) Screen.Search else Screen.Chat
        }
        val toggle: () -> Unit = {
            when {
                yields -> { vm.openDocument = null; vm.sidebarOpen = true }
                wide -> vm.sidebarOpen = !vm.sidebarOpen
                else -> inbox()
            }
        }

        var shownChat by remember { mutableStateOf(currentId) }
        LaunchedEffect(currentId, wide) {
            if (wide || currentId != shownChat) listOpen = false
            shownChat = currentId
        }

        Column(Modifier.fillMaxSize()) {
            GroupEditor(vm)
            val chatList: @Composable () -> Unit = {
                pages.SaveableStateProvider("inbox") {
                    Sidebar(
                        docked = wide,
                        vm = vm,
                        onNewChat = ::today,
                        onActivity = { vm.screen = Screen.Activity },
                        onSearch = { vm.screen = Screen.Search },
                        navigate = { vm.screen = it },
                        onOpenSession = ::openChat,
                        modifier = (if (wide) Modifier.width(sidebar) else Modifier.fillMaxWidth()).fillMaxHeight(),
                    )
                }
            }
            val panel = remember(wide, screen == Screen.Chat) { MutableTransitionState(if (wide) listDocked else showInbox) }
            panel.targetState = if (wide) listDocked else showInbox

            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (wide && screen.usesChatList) AnimatedVisibility(
                    visibleState = panel,
                    enter = expandHorizontally(tween(240), expandFrom = Alignment.Start) + fadeIn(),
                    exit = shrinkHorizontally(tween(200), shrinkTowards = Alignment.Start) + fadeOut(),
                ) {
                    Row { chatList(); VerticalDivider(color = Palette.Hairline) }
                }
                val navigation = if (wide) ChatPanel(
                    screen = screen,
                    visible = listDocked,
                    width = sidebar,
                    toggle = toggle,
                    navigate = { vm.screen = it },
                    newChat = ::today,
                ) else null
                CompositionLocalProvider(
                    LocalChatPanel provides navigation,
                    LocalThreadTitles provides titles,
                ) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        if (!cover || !panel.isIdle) {
                            if (screen == Screen.Settings) {
                                SettingsScreen(vm, settings, onBack = back, shortcutTaken = shortcutTaken)
                            } else pages.SaveableStateProvider(screen.name) {
                                when (screen) {
                                    Screen.Activity -> ActivityScreen(vm, onBack = back)
                                    Screen.Settings -> Unit
                                    Screen.Search -> SearchScreen(vm, onBack = back)
                                    Screen.Skills -> SkillsScreen(vm, onBack = back)
                                    Screen.Jobs -> JobsScreen(vm, settings, onBack = back)
                                    Screen.Library, Screen.ChatFiles ->
                                        LibraryScreen(vm, settings, screen == Screen.ChatFiles, back)
                                    Screen.Chat -> {
                                        val file = vm.fileTarget
                                        if (file != null && file.chat == conversation.sessionId && conversation.loaded &&
                                            conversation.messages.none(file::belongsTo)) {
                                            key(settings.server, file.key) {
                                                OlderFileMessage(vm, settings, file, onLatest = { vm.fileTarget = null })
                                            }
                                        } else CardHosts(vm, conversation.sessionId, cards, onSent = { if (!wide) vm.openDocument = null }) {
                                            DocumentLayout(document, wide, conversation.sessionId, document?.let(conversation::replyTo),
                                                onClose = { vm.openDocument = null }) { room ->
                                                ChatPane(
                                                    vm = vm,
                                                    settings = settings,
                                                    dockedPanel = if (wide) listDocked else null,
                                                    onMenu = toggle,
                                                    actions = actions,
                                                    modifier = room,
                                                ) { modifier, model ->
                                                    Today(
                                                        vm = vm,
                                                        user = settings.userName,
                                                        wide = wide,
                                                        panel = showInbox,
                                                        modifier = modifier,
                                                        onPanel = toggle,
                                                        onModel = model,
                                                        onChat = ::openChat,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (!wide) androidx.compose.animation.AnimatedVisibility(
                            visibleState = panel,
                            enter = slideInHorizontally(tween(240)) { -it },
                            exit = slideOutHorizontally(tween(200)) { -it },
                            modifier = Modifier.fillMaxSize(),
                        ) { chatList() }
                    }
                }
            }
            if (tab != null) DestinationBar(tab, ::today) { target ->
                focus.clearFocus()
                if (target == Screen.Chat) inbox() else vm.screen = target
            }
        }
    }
}
