package nl.bartvandermeeren.dudan.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDropEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowStateListener
import java.io.File
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.chat.BackgroundStatus
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.data.ScheduledCatchUp
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.LocalWindowShown
import nl.bartvandermeeren.dudan.ui.components.OverlayHost
import nl.bartvandermeeren.dudan.ui.components.WindowChromeState
import nl.bartvandermeeren.dudan.ui.components.WindowControlsTotalWidth
import nl.bartvandermeeren.dudan.ui.settings.label
import nl.bartvandermeeren.dudan.ui.theme.rememberSystemDarkTheme
import androidx.compose.ui.graphics.Color
import nl.bartvandermeeren.dudan.voice.SpeechText
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

fun main(args: Array<String>) {
    if (args.contains("--live-test-smoke")) kotlin.system.exitProcess(2)
    startDesktop()
}

internal fun startDesktop() {
    var showFromOutside: () -> Unit = {}
    val instance = SingleInstance { SwingUtilities.invokeLater { showFromOutside() } }
    if (!instance.claim(showExisting = true)) return

    val store = DesktopSettings()
    val inboxScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val askReady = CompletableDeferred<(String, PreparedImage) -> Boolean>()
    inboxScope.launch {
        VoiceInbox.listen { prompt, image ->
            val handler = askReady.await()
            withContext(Dispatchers.Main.immediate) { handler(prompt, image) }
        }
    }

    // The Swing event thread, so the chat engine's state changes where Compose reads it.
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val vm = MainViewModel(store, appScope)
    val quick = QuickAsk(vm, appScope)

    ScreenReplay.start()
    try {
        application {
        var mainVisible by remember { mutableStateOf(true) }
        var mainWindow by remember { mutableStateOf<java.awt.Window?>(null) }
        var mainFocused by remember { mutableStateOf(false) }
        var toldAboutTray by remember { mutableStateOf(false) }
        var notifiedSession by remember { mutableStateOf<TrayTarget?>(null) }
        val overlay = remember { OverlayHost() }
        var trayMenuAt by remember { mutableStateOf<java.awt.Point?>(null) }

        fun showMain() {
            mainVisible = true
            (mainWindow as? java.awt.Frame)?.let { if (it.extendedState and java.awt.Frame.ICONIFIED != 0) it.extendedState = java.awt.Frame.NORMAL }
            mainWindow?.toFront()
            mainWindow?.requestFocus()
        }
        showFromOutside = ::showMain
        vm.onLiveBringToFront = ::showMain
        LaunchedEffect(vm) {
            askReady.complete { prompt, image ->
                val quickDraft = quick.visible && (quick.text.isNotBlank() || quick.attachScreen)
                if (quickDraft || overlay.hasModal || overlay.hasDarkFullBleed || !vm.askFromVoice(prompt, image)) {
                    false
                } else {
                    if (quick.visible) quick.close()
                    notifiedSession = null
                    trayMenuAt = null
                    showMain()
                    SwingUtilities.invokeLater { showMain() }
                    true
                }
            }
        }

        // A click on the icon or on a reply's notification: open dudan on the chat that answered.
        fun openFromTray() {
            notifiedSession?.takeIf { it.account == vm.settings.value.server.placementAccount() }?.let {
                if (it.messageId == null) vm.openSession(it.sessionId) else vm.openMessage(it.sessionId, it.messageId, fromNotification = true)
            }
            notifiedSession = null
            showMain()
        }
        val tray = remember { DesktopTray(DesktopIcons.trayImage(), LiveTestLauncher.displayName, onOpen = ::openFromTray, onMenu = { trayMenuAt = it }) }
        DisposableEffect(tray) { onDispose { tray.remove() } }

        // The quick question's keys (Ctrl+Alt+Space unless changed), unless removed or another app holds them.
        // While Settings waits for new ones, the old ones are let go, so pressing them reaches the window.
        val prefs by store.prefs.collectAsState()
        val quickKeys = prefs.shortcut(ShortcutAction.QuickAsk)
        val recordingQuick = vm.recording == ShortcutAction.QuickAsk
        var shortcutTaken by remember { mutableStateOf(false) }
        var shortcutSupported by remember { mutableStateOf(true) }
        DisposableEffect(quickKeys, recordingQuick) {
            val shortcut = quickKeys?.takeUnless { recordingQuick }?.let { GlobalShortcut(it.winModifiers, it.key.win, onPress = quick::open) }
            val started = shortcut?.start()
            shortcutTaken = started == ShortcutStart.HeldByAnotherApp
            if (started != null) shortcutSupported = started != ShortcutStart.Unsupported
            onDispose { shortcut?.stop() }
        }
        val callKeys = prefs.shortcut(ShortcutAction.Call)
        // Any recording lets go of these keys: pressing them to try another action must not start a paid call.
        val recording = vm.recording != null
        DisposableEffect(callKeys, recording) {
            val shortcut = callKeys?.takeUnless { recording }
                ?.let { GlobalShortcut(it.winModifiers, it.key.win) { vm.calls.dialNew(::showMain) } }
            vm.calls.shortcutTaken = shortcut?.start() == ShortcutStart.HeldByAnotherApp
            onDispose { shortcut?.stop() }
        }

        // A reply that comes in while dudan isn't looking at that chat gets a notification; the tray icon opens it.
        LaunchedEffect(Unit) {
            vm.engine.completedTurns.filterNotNull().collect { turn ->
                if (vm.marks.current.value.of(turn.sessionId).muted) return@collect
                val onScreen = (mainFocused && vm.screen == Screen.Chat && vm.currentId.value == turn.sessionId) ||
                    (quick.visible && quick.sessionId == turn.sessionId)
                if (onScreen) return@collect
                notifiedSession = TrayTarget(vm.settings.value.server.placementAccount(), turn.sessionId)
                val body = SpeechText.fromMarkdown(turn.text).replace(Regex("\\s+"), " ").trim().ifBlank { turn.files.joinToString(", ") }
                tray.notify(getString(Res.string.desktop_reply_ready, vm.settings.value.assistantName), body.take(240))
            }
        }
        // So does the result of background work, which arrives without a turn of its own. The engine reports
        // each result once; an early failure notice doesn't count, since the rest of its batch is still out.
        LaunchedEffect(Unit) {
            vm.engine.backgroundResults.collect { arrival ->
                val result = arrival.result
                if (result.interim) return@collect
                if (vm.marks.current.value.of(arrival.sessionId).muted) return@collect
                val onScreen = (mainFocused && vm.screen == Screen.Chat && vm.currentId.value == arrival.sessionId) ||
                    (quick.visible && quick.sessionId == arrival.sessionId)
                if (onScreen) return@collect
                notifiedSession = TrayTarget(vm.settings.value.server.placementAccount(), arrival.sessionId)
                val taskCount = result.taskCount
                val title = when {
                    result.status == BackgroundStatus.Completed -> getString(Res.string.background_done)
                    result.status == BackgroundStatus.PartlyFailed && taskCount != null ->
                        getString(Res.string.background_partly_failed, result.failedCount, taskCount)
                    else -> getString(Res.string.background_failed)
                }
                val body = SpeechText.fromMarkdown(result.summary).replace(Regex("\\s+"), " ").trim()
                tray.notify(title, body.take(240))
            }
        }

        LaunchedEffect(vm) {
            vm.watchScheduledResults(onScreen = { id ->
                (mainFocused && vm.screen == Screen.Chat && vm.currentId.value == id) ||
                    (quick.visible && quick.sessionId == id)
            }) { session, row ->
                notifiedSession = TrayTarget(vm.settings.value.server.placementAccount(), session.id, row.id)
                val body = ScheduledCatchUp.preview(row).ifBlank { row.attachments.joinToString(", ") { it.name } }
                tray.notify(ScheduledCatchUp.title(row, session), body.take(240))
            }
        }

        trayMenuAt?.let { at ->
            TrayMenuWindow(
                at, vm,
                onOpen = ::showMain,
                onQuickAsk = quick::open,
                onToggleLive = if (vm.calls.ongoing) null else { ->
                    if (!vm.prefs.value.live.enabled) {
                        vm.openLiveSettings()
                    } else {
                        vm.live.toggleLiveSession(true, vm.prefs.value.live.shareScreenOnStart)
                    }
                },
                onLiveSettings = { vm.openLiveSettings() },
                onCall = { vm.calls.dialNew(::showMain) },
                onQuit = {
                    vm.live.stopService()
                    inboxScope.cancel()
                    tray.remove()
                    vm.flushDrafts()
                    appScope.launch {
                        vm.calls.shutdown()
                        vm.marks.flush()
                        instance.release()
                        exitApplication()
                    }
                },
                onDismiss = { trayMenuAt = null },
            )
        }

        val mainState = rememberWindowState(size = DpSize(1180.dp, 820.dp), position = WindowPosition(Alignment.Center))
        val trayRunning = quickKeys?.let { stringResource(Res.string.desktop_tray_running, it.label()) } ?: stringResource(Res.string.desktop_tray_running_plain)
        val trayRunningPlain = stringResource(Res.string.desktop_tray_running_plain)
        val pickTitle = stringResource(Res.string.desktop_pick_images)
        val pickFilesTitle = stringResource(Res.string.desktop_pick_files)
        fun hideToTray() {
            // Closing keeps the window alive in the tray. Discard a pending one-use value now.
            vm.discardSecrets()
            mainVisible = false
            if (!toldAboutTray) {
                toldAboutTray = true
                // Chosen here, not above: every ::hideToTray equals the first, so the window keeps that one and the texts it started with.
                tray.notify(LiveTestLauncher.displayName, if (shortcutSupported) trayRunning else trayRunningPlain)
            }
        }
        Window(
            onCloseRequest = ::hideToTray,
            visible = mainVisible,
            state = mainState,
            title = LiveTestLauncher.displayName,
            icon = null,
            onPreviewKeyEvent = { event -> mainWindowKeys(event, vm, overlay) },
        ) {
            var frameless by remember(window) { mutableStateOf(false) }
            var maximized by remember(window) { mutableStateOf(WindowChrome.isMaximized(window)) }
            DisposableEffect(window) {
                mainWindow = window
                window.iconImages = DesktopIcons.windowImages
                window.minimumSize = Dimension(480, 520)
                val focus = object : WindowAdapter() {
                    override fun windowGainedFocus(e: WindowEvent) {
                        mainFocused = true
                        vm.onWindowFocused()
                    }

                    override fun windowLostFocus(e: WindowEvent) {
                        mainFocused = false
                        vm.onWindowBlurred()
                    }
                }
                val stateListener = WindowStateListener {
                    maximized = WindowChrome.isMaximized(window)
                }
                window.addWindowFocusListener(focus)
                window.addWindowStateListener(stateListener)
                // Files and pictures dragged from Explorer go into the prompt bar.
                window.dropTarget = DropTarget(window, DnDConstants.ACTION_COPY, object : DropTargetAdapter() {
                    override fun drop(event: DropTargetDropEvent) {
                        if (vm.secretEditorOpen) {
                            event.rejectDrop()
                            return
                        }
                        event.acceptDrop(DnDConstants.ACTION_COPY)
                        val files = runCatching { event.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*> }.getOrDefault(emptyList<File>())
                        val dropped = files.filterIsInstance<File>().filter(File::isFile)
                        if (dropped.isNotEmpty() && vm.settings.value.isConfigured) {
                            if (vm.screen != Screen.Chat) vm.screen = Screen.Chat
                            vm.addFiles(dropped)
                        }
                        event.dropComplete(true)
                    }
                }, true)
                onDispose {
                    window.removeWindowFocusListener(focus)
                    window.removeWindowStateListener(stateListener)
                    WindowChrome.uninstall(window)
                }
            }
            // The window chrome follows Light / Dark / System mode live, including Windows theme changes.
            val themeMode = vm.settings.collectAsState().value.themeMode
            val systemDark = rememberSystemDarkTheme(themeMode == "system")
            val dark = when (themeMode) {
                "light" -> false
                "system" -> systemDark
                else -> true
            }
            LaunchedEffect(window, dark, mainVisible) {
                if (mainVisible) {
                    window.iconImages = DesktopIcons.windowImages
                    val caption = if (dark) Color(0xFF000000) else Color(0xFFF6F6F8)
                    val text = if (dark) Color(0xFFECEFF4) else Color(0xFF141820)
                    WindowChrome.apply(window, caption, text, dark = dark)
                    frameless = WindowChrome.installFrameless(window)
                    maximized = WindowChrome.isMaximized(window)
                }
            }
            val hasModal = overlay.hasModal
            LaunchedEffect(window, frameless, hasModal) {
                if (frameless) WindowChrome.setDragEnabled(window, !hasModal)
            }
            val chromeState = remember(window, frameless, maximized) {
                if (!frameless) WindowChromeState()
                else WindowChromeState(
                    active = true,
                    controlsWidth = WindowControlsTotalWidth,
                    isMaximized = maximized,
                    onMinimize = { WindowChrome.minimize(window) },
                    onToggleMaximize = {
                        WindowChrome.toggleMaximize(window)
                        maximized = WindowChrome.isMaximized(window)
                    },
                    onClose = ::hideToTray,
                    onSetDragRect = { token, rect -> WindowChrome.setDragRect(window, token, rect) },
                    onRemoveDragRect = { token -> WindowChrome.removeDragRect(window, token) },
                    onSetExcludeRect = { token, rect -> WindowChrome.setExcludeRect(window, token, rect) },
                    onRemoveExcludeRect = { token -> WindowChrome.removeExcludeRect(window, token) },
                )
            }
            val actions = remember(window) {
                ChatHostActions(
                    onPickImages = { vm.addImageFiles(DesktopFiles.pickImages(window, pickTitle)) },
                    onPickFiles = { vm.addFiles(DesktopFiles.pickFiles(window, pickFilesTitle)) },
                    onScreenshot = {
                        vm.attachLater {
                            // Out of the way first, so the picture shows what's behind dudan.
                            mainVisible = false
                            delay(350)
                            val shot = ScreenCapture.grab()
                            showMain()
                            shot?.let { withContext(Dispatchers.Default) { ScreenCapture.prepare(it) } }
                        }
                    },
                )
            }
            CompositionLocalProvider(
                LocalWindowShown provides (mainVisible && !mainState.isMinimized),
                LocalWindowChrome provides chromeState,
            ) {
                DudanRoot(vm, overlay, actions, shortcutTaken)
            }
        }

        nl.bartvandermeeren.dudan.live.CallWindow(vm, ::showMain)
        LiveControlWindows(vm)
        if (quick.visible) QuickAskWindow(quick, vm, onOpenInApp = { quick.openInApp(::showMain) }, onCall = { quick.call(::showMain) })
        }
    } finally {
        ScreenReplay.stop()
        vm.live.stopService()
        inboxScope.cancel()
    }
}

/**
 * The main window's keys. While Settings waits for a shortcut, every key goes there. Esc closes the top
 * layer, then Settings, then clears the chat search, then stops reading aloud. Ctrl+V with a picture on
 * the clipboard attaches it. The rest are the shortcuts from Settings.
 */
internal fun mainWindowKeys(event: KeyEvent, vm: MainViewModel, overlay: OverlayHost): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    // Keep paste and editing keys inside the masked editor, away from global file and image handlers.
    if (vm.secretEditorOpen) return event.key == Key.Escape && overlay.dismissTop()
    if (vm.recording != null) {
        vm.record(event.key.nativeKeyCode, event.isCtrlPressed, event.isAltPressed, event.isShiftPressed)
        return true
    }
    val shortcut = vm.shortcutFor(event.key.nativeKeyCode, event.isCtrlPressed, event.isAltPressed, event.isShiftPressed)
    return when {
        event.key == Key.Escape -> overlay.dismissTop() ||
            (vm.screen != Screen.Chat).also {
                if (it) vm.screen = if (vm.browseTargets.returnToResults) Screen.Search else Screen.Chat
            } ||
            (vm.screen == Screen.Chat && vm.canReturnToThread).also { if (it) vm.returnToThread() } ||
            vm.closeSearch() ||
            vm.stopSpeaking()
        event.isAltPressed && event.key == Key.DirectionLeft -> when {
            vm.screen != Screen.Chat -> {
                vm.screen = if (vm.browseTargets.returnToResults) Screen.Search else Screen.Chat
                true
            }
            vm.canReturnToThread -> {
                vm.returnToThread()
                true
            }
            else -> false
        }
        // Ctrl+B formats a selection. With just a caret it still toggles the sidebar.
        shortcut == ShortcutAction.ToggleSidebar && vm.composerSelection &&
            event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed && event.key == Key.B -> false
        shortcut != null -> {
            vm.perform(shortcut)
            true
        }
        event.isCtrlPressed && event.key == Key.V && vm.screen == Screen.Chat -> {
            val files = DesktopFiles.clipboardAllFiles()
            if (files.isNotEmpty()) {
                vm.addFiles(files)
                return true
            }
            // Text pastes go on to the prompt bar; only a picture is taken here.
            val png = DesktopFiles.clipboardImage() ?: return false
            vm.attachLater { withContext(Dispatchers.Default) { ImageCodec.prepare(png) } }
            true
        }
        else -> false
    }
}

/**
 * The quick question's window: no frame, always on top, at the top of the screen the pointer is on.
 * It's transparent around the card, and it goes away with Esc or when another window takes the focus.
 */
@Composable
private fun QuickAskWindow(quick: QuickAsk, vm: MainViewModel, onOpenInApp: () -> Unit, onCall: () -> Unit) {
    val overlay = remember { OverlayHost() }
    val width = 720.dp
    val position = remember {
        val screen = (MouseInfo.getPointerInfo()?.device ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice)
            .defaultConfiguration.bounds
        WindowPosition((screen.x + (screen.width - width.value) / 2).dp, (screen.y + screen.height * 0.16f).dp)
    }
    Window(
        onCloseRequest = quick::close,
        state = rememberWindowState(size = DpSize(width, 640.dp), position = position),
        title = LiveTestLauncher.displayName,
        undecorated = true,
        transparent = true,
        alwaysOnTop = true,
        resizable = false,
        icon = null,
        onPreviewKeyEvent = { event -> quickWindowKeys(event, quick, vm, overlay) },
    ) {
        DisposableEffect(window) {
            window.iconImages = DesktopIcons.windowImages
            val focus = object : WindowAdapter() {
                override fun windowLostFocus(e: WindowEvent) {
                    // Clicking elsewhere puts it away, as tapping outside the phone's overlay does.
                    // A running answer goes on, and the tray says when it's in.
                    if (e.oppositeWindow == null || e.oppositeWindow?.owner != window) quick.close()
                }
            }
            window.addWindowFocusListener(focus)
            window.toFront()
            window.requestFocus()
            onDispose { window.removeWindowFocusListener(focus) }
        }
        QuickAskCard(quick, vm, overlay, onOpenInApp, onCall)
    }
}

/** Esc puts the quick question away; of the shortcuts, it takes New chat, reading aloud and the text size. */
private fun quickWindowKeys(event: KeyEvent, quick: QuickAsk, vm: MainViewModel, overlay: OverlayHost): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    if (event.key == Key.Escape) {
        if (!overlay.dismissTop()) quick.close()
        return true
    }
    return when (vm.shortcutFor(event.key.nativeKeyCode, event.isCtrlPressed, event.isAltPressed, event.isShiftPressed)) {
        ShortcutAction.NewChat -> quick.newQuestion()
        ShortcutAction.ReadAloud -> vm.toggleSpeakLatest(quick.sessionId, quick = true)
        ShortcutAction.TextBigger -> vm.stepTextSize(1)
        ShortcutAction.TextSmaller -> vm.stepTextSize(-1)
        ShortcutAction.TextReset -> vm.resetTextSize()
        else -> return false
    }.let { true }
}
