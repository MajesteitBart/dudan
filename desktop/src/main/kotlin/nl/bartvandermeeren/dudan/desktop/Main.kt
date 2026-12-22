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
import androidx.compose.ui.input.key.isMetaPressed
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
import java.awt.datatransfer.Clipboard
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
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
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
    // Java pins a Mac app to the light look, title bar included. AWT reads this once, as it starts, so it comes first.
    if (HostOs.current == HostOs.MacOS) System.setProperty("apple.awt.application.appearance", "system")
    if (HostOs.current == HostOs.MacOS) System.setProperty("apple.awt.enableTemplateImages", "true") // Read once, when AWT makes the menu bar icon.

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

    if (vm.features.screenReplay) ScreenReplay.start()
    try {
        application {
        var mainVisible by remember { mutableStateOf(true) }
        var mainWindow by remember { mutableStateOf<java.awt.Window?>(null) }
        var mainFocused by remember { mutableStateOf(false) }
        var toldAboutTray by remember { mutableStateOf(false) }
        var notifiedSession by remember { mutableStateOf<String?>(null) }
        val overlay = remember { OverlayHost() }
        var trayMenuAt by remember { mutableStateOf<java.awt.Point?>(null) }

        fun showMain() {
            mainVisible = true
            askForeground()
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
            notifiedSession?.let { vm.openSession(it) }
            notifiedSession = null
            showMain()
        }
        val tray = remember { DesktopTray(DesktopIcons.trayImage(HostOs.current), LiveTestLauncher.displayName, onOpen = ::openFromTray, onMenu = { trayMenuAt = it }) }
        DisposableEffect(tray) { onDispose { tray.remove() } }

        val quit = remember {
            quitOnce(vm, inboxScope, tray::remove, instance::release, ::exitApplication, call = QuitCall(vm.calls::stopNewCalls, { vm.calls.ongoing }, vm.calls::shutdown, appScope))
        }
        LaunchedEffect(Unit) { followSystem(quit, reopen = ::showMain) }

        val shortcutTaken = rememberShortcutTaken(vm, onPress = quick::open)
        val prefs by vm.prefs.collectAsState()
        val callKeys = prefs.shortcut(ShortcutAction.Call)?.takeIf { vm.features.calls }
        // Any recording lets go of these keys: pressing them to try another action must not start a paid call.
        val recording = vm.recording != null
        DisposableEffect(callKeys, recording) {
            val shortcut = callKeys?.takeUnless { recording }
                ?.let { GlobalShortcut.create(it) { vm.calls.dialNew(::showMain) } }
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
                notifiedSession = turn.sessionId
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
                notifiedSession = arrival.sessionId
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

        trayMenuAt?.let { at ->
            TrayMenuWindow(
                at, vm,
                onOpen = ::showMain,
                onQuickAsk = quick::open,
                onToggleLive = if (!vm.features.live || vm.calls.ongoing) null else ({
                    if (!vm.prefs.value.live.enabled) {
                        vm.openLiveSettings()
                    } else {
                        vm.live.toggleLiveSession(true, vm.prefs.value.live.shareScreenOnStart)
                    }
                }),
                onLiveSettings = if (!vm.features.live) null else ({ vm.openLiveSettings() }),
                onCall = { vm.calls.dialNew(::showMain) },
                onQuit = quit,
                onDismiss = { trayMenuAt = null },
            )
        }

        val mainState = rememberWindowState(size = DpSize(1180.dp, 820.dp), position = WindowPosition(Alignment.Center))
        val trayNotice = rememberTrayNotice(vm)
        val pickTitle = stringResource(Res.string.desktop_pick_images)
        val pickFilesTitle = stringResource(Res.string.desktop_pick_files)
        fun hideToTray() {
            // Closing keeps dudan in the tray, where the shortcut and replies still reach it.
            mainVisible = false
            if (!toldAboutTray) {
                toldAboutTray = true
                tray.notify(LiveTestLauncher.displayName, trayNotice.value)
            }
        }
        Window(
            onCloseRequest = ::hideToTray,
            visible = mainVisible,
            state = mainState,
            title = LiveTestLauncher.displayName,
            icon = null,
            onPreviewKeyEvent = { event -> mainWindowKeys(event, vm, overlay, onClose = ::hideToTray) },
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
        if (vm.features.live) LiveControlWindows(vm)
        if (quick.visible) QuickAskWindow(quick, vm, onOpenInApp = { quick.openInApp(::showMain) }, onCall = { quick.call(::showMain) })
        }
    } finally {
        // Only for an error in the code above. After quit, application() or the system's quit ends the process before this.
        ScreenReplay.stop()
        vm.live.stopService()
        inboxScope.cancel()
    }
}

/**
 * The main window's keys. While Settings waits for a shortcut, every key goes there. Esc closes the top
 * layer, then Settings, then clears the chat search, then stops reading aloud. Ctrl+V with a picture on
 * the clipboard attaches it. The rest are the shortcuts from Settings.
 *
 * On a Mac it's Command instead of Ctrl. Back is Command+[ there, since Option+Left moves by word, and
 * Command+W calls [onClose], as the window's close button does.
 */
internal fun mainWindowKeys(
    event: KeyEvent,
    vm: MainViewModel,
    overlay: OverlayHost,
    os: HostOs = HostOs.current,
    clipboard: () -> Clipboard = DesktopFiles.systemClipboard,
    onClose: () -> Unit = {},
): Boolean {
    if (event.type != KeyEventType.KeyDown) return event.isTypedWithCtrl(os)
    val meta = event.isMacCommandPressed(os)
    val command = event.macCommandKey(os)
    if (vm.recording != null) {
        vm.record(event.key.nativeKeyCode, event.isCtrlPressed, event.isAltPressed, event.isShiftPressed, meta, os)
        return command !in macOSKeys
    }
    if (command in macOSKeys) return false
    val shortcut = vm.shortcutFor(event.key.nativeKeyCode, event.isCtrlPressed, event.isAltPressed, event.isShiftPressed, meta)
    val back = if (os == HostOs.MacOS) command == Key.LeftBracket else event.isAltPressed && event.key == Key.DirectionLeft
    // On a Mac, Shift and Option with Command+V ask for plain text, so those never attach what else was copied.
    val paste = if (os == HostOs.MacOS) command == Key.V else event.isCtrlPressed && event.key == Key.V
    return when {
        event.key == Key.Escape -> overlay.dismissTop() ||
            (vm.screen != Screen.Chat).also {
                if (it) vm.screen = if (vm.browseTargets.returnToResults) Screen.Search else Screen.Chat
            } ||
            (vm.screen == Screen.Chat && vm.canReturnToThread).also { if (it) vm.returnToThread() } ||
            vm.closeSearch() ||
            vm.stopSpeaking()
        back -> when {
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
        command == Key.W -> {
            onClose()
            true
        }
        // Ctrl+B formats a selection. With just a caret it still toggles the sidebar.
        shortcut == ShortcutAction.ToggleSidebar && vm.composerSelection &&
            event.isCommandPressed(os) && !event.isAltPressed && !event.isShiftPressed && event.key == Key.B -> false
        shortcut != null -> {
            vm.perform(shortcut)
            true
        }
        paste && vm.screen == Screen.Chat -> {
            val files = DesktopFiles.clipboardAllFiles(clipboard)
            if (files.isNotEmpty()) {
                vm.addFiles(files)
                return true
            }
            // Text pastes go on to the prompt bar; only a picture is taken here.
            val png = DesktopFiles.clipboardImage(clipboard) ?: return false
            vm.attachLater { withContext(Dispatchers.Default) { ImageCodec.prepare(png) } }
            true
        }
        else -> false
    }
}

/** Quit, hide and minimize with Command are macOS's own: dudan never takes them, whatever the settings file says. */
private val macOSKeys = setOf<Key?>(Key.Q, Key.H, Key.M)

/** Command only counts on a Mac. On Windows the same flag is the Windows key, which shortcuts ignore. */
private fun KeyEvent.isMacCommandPressed(os: HostOs): Boolean = os == HostOs.MacOS && isMetaPressed

/** The key pressed with Command and no other modifier; null for any other press, and always null off a Mac. */
private fun KeyEvent.macCommandKey(os: HostOs): Key? =
    key.takeIf { isMacCommandPressed(os) && !isCtrlPressed && !isAltPressed && !isShiftPressed }

/**
 * The character that follows a key pressed with Ctrl. On a Mac, Java reports a real one for digits and some
 * signs, and the text field would type it after a shortcut such as Ctrl+1.
 */
private fun KeyEvent.isTypedWithCtrl(os: HostOs): Boolean = os == HostOs.MacOS && type == KeyEventType.Unknown && isCtrlPressed

/**
 * Takes the quick question's keys (the default ones unless changed), unless they were removed or aren't allowed.
 * While Settings waits for new ones, the old ones are let go, so pressing them reaches the window.
 * Gives whether another app holds them; [vm] keeps what else came out of it.
 */
@Composable
internal fun rememberShortcutTaken(
    vm: MainViewModel,
    onPress: () -> Unit,
    os: HostOs = HostOs.current,
    create: (keys: KeyCombo, onAnswer: (ShortcutStart) -> Unit, onStuck: () -> Unit) -> GlobalShortcut =
        { keys, onAnswer, onStuck -> GlobalShortcut.create(keys, os, onAnswer, onStuck, onPress) },
): Boolean {
    val prefs by vm.prefs.collectAsState()
    val keys = prefs.shortcut(ShortcutAction.QuickAsk)?.takeIf { Shortcuts.savedProblem(ShortcutAction.QuickAsk, it, os) == null }
    val recording = vm.recording == ShortcutAction.QuickAsk
    var taken by remember { mutableStateOf(false) }
    DisposableEffect(keys, recording) {
        fun show(answer: ShortcutStart?) {
            taken = answer == ShortcutStart.HeldByAnotherApp
            vm.shortcutFailed = answer == ShortcutStart.Failed
            // They were free after all.
            if (answer == ShortcutStart.Registered && vm.shortcutStuck == keys) vm.shortcutStuck = null
            // Without an answer, what the last one said about this system still holds.
            if (answer != null && answer != ShortcutStart.Pending) vm.shortcutSupported = answer != ShortcutStart.Unsupported
        }
        val shortcut = keys?.takeUnless { recording }?.let { asked -> create(asked, ::show) { vm.shortcutStuck = asked } }
        show(shortcut?.start())
        onDispose { shortcut?.stop() }
    }
    return taken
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

                override fun windowOpened(e: WindowEvent) {
                    // The shortcut is pressed in another app, and macOS gives the keyboard to the active one only.
                    // Not when the question was put away before its window came up.
                    if (quick.visible && window.isShowing) askForeground()
                }
            }
            window.addWindowFocusListener(focus)
            if (HostOs.current == HostOs.MacOS) window.addWindowListener(focus)
            window.toFront()
            window.requestFocus()
            onDispose {
                window.removeWindowFocusListener(focus)
                window.removeWindowListener(focus)
            }
        }
        QuickAskCard(quick, vm, overlay, onOpenInApp, onCall)
    }
}

/** Esc puts the quick question away, as Command+W does on a Mac; of the shortcuts, it takes New chat, reading aloud and the text size. */
internal fun quickWindowKeys(event: KeyEvent, quick: QuickAsk, vm: MainViewModel, overlay: OverlayHost, os: HostOs = HostOs.current): Boolean {
    if (event.type != KeyEventType.KeyDown) return event.isTypedWithCtrl(os)
    if (event.key == Key.Escape) {
        if (!overlay.dismissTop()) quick.close()
        return true
    }
    val command = event.macCommandKey(os)
    if (command in macOSKeys) return false
    if (command == Key.W) {
        quick.close()
        return true
    }
    return when (vm.shortcutFor(event.key.nativeKeyCode, event.isCtrlPressed, event.isAltPressed, event.isShiftPressed, event.isMacCommandPressed(os))) {
        ShortcutAction.NewChat -> quick.newQuestion()
        ShortcutAction.ReadAloud -> vm.toggleSpeakLatest(quick.sessionId, quick = true)
        ShortcutAction.TextBigger -> vm.stepTextSize(1)
        ShortcutAction.TextSmaller -> vm.stepTextSize(-1)
        ShortcutAction.TextReset -> vm.resetTextSize()
        else -> return false
    }.let { true }
}
