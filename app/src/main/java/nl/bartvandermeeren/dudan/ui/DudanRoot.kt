package nl.bartvandermeeren.dudan.ui

import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import nl.bartvandermeeren.dudan.ui.components.LocalThreadTitles
import nl.bartvandermeeren.dudan.ui.components.ThreadLinks
import android.Manifest
import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.ui.Alignment
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import nl.bartvandermeeren.dudan.ui.theme.Palette
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import nl.bartvandermeeren.dudan.MainActivity
import nl.bartvandermeeren.dudan.data.PushWakes
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.chat.ChatHostActions
import nl.bartvandermeeren.dudan.ui.chat.ChatPane
import nl.bartvandermeeren.dudan.ui.chat.GroupSheets
import nl.bartvandermeeren.dudan.ui.chat.Sidebar
import nl.bartvandermeeren.dudan.ui.chat.SidebarTools
import nl.bartvandermeeren.dudan.ui.extras.ActivityScreen
import androidx.compose.runtime.key
import nl.bartvandermeeren.dudan.ui.extras.LibraryScreen
import nl.bartvandermeeren.dudan.ui.extras.OlderFileMessage
import nl.bartvandermeeren.dudan.ui.extras.JobsScreen
import nl.bartvandermeeren.dudan.ui.extras.SearchScreen
import nl.bartvandermeeren.dudan.ui.extras.SkillsScreen
import nl.bartvandermeeren.dudan.live.LiveCallScreen
import nl.bartvandermeeren.dudan.live.liveEntry
import nl.bartvandermeeren.dudan.ui.live.LiveScreen
import nl.bartvandermeeren.dudan.ui.openui.DocumentLayout
import nl.bartvandermeeren.dudan.ui.chat.CardHosts
import nl.bartvandermeeren.dudan.ui.settings.SettingsScreen
import nl.bartvandermeeren.dudan.voice.SpeechInput

@Composable
fun DudanRoot(vm: MainViewModel) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize().background(Palette.Background)) {
        val current by vm.liveCalls.current.collectAsStateWithLifecycle()
        val call = current
        if (call != null) key(call.token) {
            LiveCallScreen(call) {
                if (vm.liveCalls.current.value === call) {
                    vm.openSession(call.session)
                    vm.liveCalls.dismiss(call)
                }
            }
        } else key(settings?.server) { DudanScreens(vm) }
    }
}

@Composable
private fun DudanScreens(vm: MainViewModel) {
    val settingsState by vm.settings.collectAsStateWithLifecycle()
    val settings = settingsState ?: return
    if (!settings.isConfigured) {
        SettingsScreen(vm, settings, setupMode = true, onBack = null)
        return
    }

    val context = LocalContext.current
    val resources = LocalResources.current
    val speech = remember { SpeechInput(context.applicationContext) }
    DisposableEffect(Unit) { onDispose { speech.cancel() } }
    val phase by speech.phase.collectAsStateWithLifecycle()
    val level by speech.level.collectAsStateWithLifecycle()
    val heard by speech.partial.collectAsStateWithLifecycle()
    val listening = phase != SpeechInput.Phase.Idle
    var sendAfterVoice by remember { mutableStateOf(false) }
    var pendingAfterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }

    val speechUnavailable = stringResource(R.string.speech_unavailable)
    val micDenied = stringResource(R.string.mic_permission_needed)

    fun startDictation() {
        vm.speaker.stop()
        sendAfterVoice = false
        speech.start(
            settings.speechLanguage.ifBlank { null },
            onResult = { text ->
                if (text.isNotBlank()) {
                    vm.composerText = listOf(vm.composerText.trim(), text.trim()).filter { it.isNotEmpty() }.joinToString(" ")
                }
                if (sendAfterVoice) vm.send()
                sendAfterVoice = false
            },
            onError = { code ->
                if (sendAfterVoice && vm.composerText.isNotBlank()) vm.send()
                sendAfterVoice = false
                if (code == SpeechInput.ERROR_UNAVAILABLE) Toast.makeText(context, speechUnavailable, Toast.LENGTH_LONG).show()
            },
        )
    }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingAfterPermission
        pendingAfterPermission = null
        if (granted) action?.invoke() else Toast.makeText(context, micDenied, Toast.LENGTH_LONG).show()
    }

    fun withMic(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingAfterPermission = action
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Photos go to the model as pictures; videos picked here are uploaded like any other file.
    val pickPhotos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(8)) { uris ->
        vm.addPicked(uris)
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.addPicked(uris)
    }
    var cameraUri by rememberSaveable { mutableStateOf<String?>(null) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        if (saved) cameraUri?.let { vm.addImage(Uri.parse(it)) }
    }

    val photoPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) cameraUri?.let { takePhoto.launch(Uri.parse(it)) }
        else Toast.makeText(context, R.string.call_camera_permission, Toast.LENGTH_LONG).show()
    }

    val requestLive = liveEntry(vm, settings, ::withMic) { speech.cancel() }
    // An intent can ask for voice before the activity is in front, for example the wake word bringing the
    // app back from the background. Android may give an app that isn't in front a silent microphone, so the
    // request waits until the activity is resumed.
    // A regular phone launch opens the inbox. Explicit opens (shares, notifications, voice) go straight in.
    var listOpen by rememberSaveable(vm.chatOpened) { mutableStateOf(vm.chatOpened == 0L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var replaceForVoice by remember(settings.server) { mutableStateOf<MainViewModel.VoiceRequest?>(null) }
    fun openVoice(voice: MainViewModel.VoiceRequest) {
        if (vm.liveCalls.current.value != null || vm.settings.value?.server != settings.server) return
        if ((voice.live || voice.assistant) && vm.preparingSend) {
            Toast.makeText(context, R.string.task_edit_wait, Toast.LENGTH_LONG).show()
            return
        }
        voice.newThread(vm.engine::startNew)?.let { id ->
            sendAfterVoice = false
            speech.cancel()
            vm.openSession(id)
        }
        listOpen = false
        if (voice.opensLive(settings)) requestLive(voice.external)
        else {
            vm.screen = Screen.Chat
            withMic { startDictation() }
        }
    }
    replaceForVoice?.let { voice ->
        GlassDialog(
            onDismissRequest = { replaceForVoice = null },
            title = { Text(stringResource(R.string.new_chat)) },
            text = { Text(stringResource(R.string.task_edit_replace)) },
            confirmButton = {
                TextButton(onClick = { replaceForVoice = null; openVoice(voice) }) {
                    Text(stringResource(R.string.job_discard), color = Palette.Danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { replaceForVoice = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    LaunchedEffect(lifecycle, settings.server, settings.liveOnInvoke) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.voiceRequests.collect { voice ->
                if (voice.account != null && voice.account != PushWakes.accountOf(settings.server)) return@collect
                if ((voice.live || voice.assistant) && vm.wouldLoseDraft()) replaceForVoice = voice
                else openVoice(voice)
            }
        }
    }
    LaunchedEffect(Unit) { vm.loadModels() }
    LaunchedEffect(vm, context, resources) {
        vm.notices.collect { Toast.makeText(context, resources.getString(it.text, *it.args.toTypedArray()), Toast.LENGTH_LONG).show() }
    }

    // Replies to long agent runs arrive as notifications when dudan isn't on screen.
    var askedNotifications by rememberSaveable { mutableStateOf(false) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.onAppResumed() }
    LaunchedEffect(Unit) {
        if (!askedNotifications && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askedNotifications = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val actions = ChatHostActions(
        onMic = { withMic { startDictation() } },
        onStopListening = { speech.stop() },
        onSendWhileListening = {
            sendAfterVoice = true
            speech.stop()
        },
        onLive = { requestLive(false) },
        onPickPhotos = { pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
        onPickFiles = { pickFiles.launch(arrayOf("*/*")) },
        onTakePhoto = {
            val dir = File(context.cacheDir, "camera").apply { mkdirs() }
            val file = File(dir, "photo_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            cameraUri = uri.toString()
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                takePhoto.launch(uri)
            } else photoPermission.launch(Manifest.permission.CAMERA)
        },
    )

    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val pages = rememberSaveableStateHolder()
    var docked by rememberSaveable { mutableStateOf(true) }
    val screen = vm.screen
    val currentId by vm.currentId.collectAsStateWithLifecycle()
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    val titles = remember(sessions.items) { sessions.items.associate { it.id to it.displayTitle } }
    val external = LocalUriHandler.current
    val links = remember(vm, external, focus) {
        object : UriHandler {
            override fun openUri(uri: String) {
                if (!uri.startsWith("dudan:", ignoreCase = true)) return external.openUri(uri)
                val id = ThreadLinks.target(uri) ?: return
                if (id != vm.currentId.value) {
                    focus.clearFocus()
                    vm.followThreadLink(id)
                }
            }
        }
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
        docked = true
        vm.screen = Screen.Chat
        vm.refreshSessions()
    }

    var replaceDraft by remember(settings.server) { mutableStateOf<String?>(null) }
    replaceDraft?.let { draft ->
        GlassDialog(
            onDismissRequest = { replaceDraft = null },
            title = { Text(stringResource(R.string.new_chat)) },
            text = { Text(stringResource(R.string.task_edit_replace)) },
            confirmButton = {
                TextButton(onClick = { replaceDraft = null; vm.startTaskEdit(draft) }) {
                    Text(stringResource(R.string.job_discard), color = Palette.Danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { replaceDraft = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    LaunchedEffect(lifecycle, settings.server, vm.chatOpened) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.todayRequests.collect { (action, account, draft) ->
                if (PushWakes.accountOf(settings.server) != account) return@collect
                if (draft != null) {
                    sendAfterVoice = false
                    speech.cancel()
                    listOpen = false
                    if (vm.wouldLoseDraft()) replaceDraft = draft else vm.startTaskEdit(draft)
                } else if (action == MainActivity.TODAY_NEW) {
                    listOpen = false
                    if (vm.wouldLoseDraft()) replaceDraft = "" else vm.startTaskEdit("")
                } else if (action == MainActivity.TODAY_INBOX) {
                    vm.showInbox = true
                    inbox()
                } else {
                    listOpen = false
                    if (vm.wouldLoseDraft() || vm.preparingSend) vm.screen = Screen.Chat
                    else vm.newChat()
                    if (action == MainActivity.TODAY_VOICE) vm.requestVoice()
                    else vm.focusComposer = true
                }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))) {
        val width = maxWidth.value.toInt()
        val wide = width >= 600
        val cards = remember(conversation.messages, conversation.cardChoices) { conversation.savedCards() }
        val document = vm.openDocument?.takeIf { it.first == conversation.sessionId && screen == Screen.Chat }
            ?.let { cards[it.second] }?.takeIf { it.isDocument }
        // The chat keeps its composer beside an open document, so on anything but a very wide window the list makes room.
        val yields = document != null && wide && maxWidth < 1100.dp
        val listDocked = docked && !yields
        val showInbox = showChatList(screen, wide, listDocked, listOpen)
        val cover = !wide && showInbox
        val ime = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val tab = if (!wide && !ime) phoneDestination(screen, cover) else null
        val sidebar = sidebarWidth(width).dp
        val back: () -> Unit = {
            vm.screen = if (vm.browseTargets.returnToResults) Screen.Search else Screen.Chat
        }
        val toggle: () -> Unit = {
            when {
                yields -> { vm.openDocument = null; docked = true }
                wide -> docked = !docked
                else -> inbox()
            }
        }
        // Explicit chat opens (notifications, shared content and search) take precedence over a restored list.
        var shownChat by rememberSaveable { mutableStateOf(currentId) }
        LaunchedEffect(currentId, wide) {
            if (wide || currentId != shownChat) listOpen = false
            shownChat = currentId
        }
        DisposableEffect(cover) {
            vm.coverChat(cover)
            onDispose { vm.coverChat(false) }
        }
        BackHandler(screen == Screen.Chat && !cover && vm.browseTargets.returnToResults, onBack = back)
        BackHandler(!wide && screen == Screen.Chat && !cover && !vm.browseTargets.returnToResults) { inbox() }

        BackHandler(screen == Screen.Chat && !cover && vm.canReturnToThread) { vm.returnToThread() }
        BackHandler(document != null && !cover) { vm.openDocument = null }
        LaunchedEffect(document?.id, wide) { if (document != null && !wide) focus.clearFocus() }

        Column(Modifier.fillMaxSize().then(if (tab != null) Modifier.navigationBarsPadding() else Modifier)) {
            val chatList: @Composable () -> Unit = {
                pages.SaveableStateProvider("inbox") {
                    Sidebar(
                        docked = wide,
                        showBar = wide,
                        vm = vm, sessions = sessions, currentSessionId = currentId,
                        onNewChat = ::today, onChats = ::inbox,
                        onActivity = { vm.screen = Screen.Activity },
                        onSearch = { vm.screen = Screen.Search },
                        navigate = { vm.screen = it },
                        onOpenSession = ::openChat, onRename = vm::renameSession, onDelete = vm::deleteSession,
                        onTogglePin = { vm.setPinned(it.id, !it.pinned) },
                        modifier = (if (wide) Modifier.width(sidebar) else Modifier.fillMaxWidth())
                            .fillMaxHeight().background(Palette.SidebarGlass).systemBarsPadding().imePadding(),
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
                val navigation = if (wide) ChatPanel(screen, listDocked, sidebar, toggle,
                    navigate = { vm.screen = it }, newChat = ::today) else null
                CompositionLocalProvider(
                    LocalChatPanel provides navigation,
                    LocalThreadTitles provides titles,
                    LocalUriHandler provides links,
                ) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        if (!cover || !panel.isIdle) {
                            if (screen == Screen.Settings) SettingsScreen(vm, settings, setupMode = false, onBack = back)
                            else pages.SaveableStateProvider(screen.name) {
                                when (screen) {
                                    Screen.Activity -> ActivityScreen(vm, onBack = back)
                                    Screen.Settings -> Unit
                                    Screen.Search -> SearchScreen(vm, onBack = back)
                                    Screen.Skills -> SkillsScreen(vm, onBack = back)
                                    Screen.Jobs -> JobsScreen(vm, settings, onBack = back)
                                    Screen.Library, Screen.ChatFiles ->
                                        LibraryScreen(vm, settings, screen == Screen.ChatFiles, back)
                                    Screen.Live -> {
                                        if (conversation.sessionId == currentId && conversation.messages.lastOrNull()?.approval != null) {
                                            LaunchedEffect(currentId) { vm.screen = Screen.Chat }
                                        } else LiveScreen(
                                            engine = vm.engine,
                                            speech = speech,
                                            speaker = vm.speaker,
                                            sessionId = { vm.currentId.value },
                                            language = settings.speechLanguage.ifBlank { null },
                                            assistantName = settings.assistantName,
                                            onDraft = { text ->
                                                vm.composerText = listOf(vm.composerText, text).filter { it.isNotBlank() }.joinToString(" ")
                                                vm.screen = Screen.Chat
                                            },
                                            onClose = back,
                                        )
                                    }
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
                                                    vm = vm, settings = settings, dockedPanel = if (wide) listDocked else null, onMenu = toggle,
                                                    listening = listening, voiceLevel = level, voiceText = heard, actions = actions, modifier = room,
                                                ) { modifier, model ->
                                                    Today(vm, settings.userName, wide, showInbox, modifier,
                                                        onPanel = toggle, onModel = model, onChat = ::openChat, onLive = actions.onLive)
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
            GroupSheets(vm)
            if (tab != null) DestinationBar(tab, ::today) { target ->
                focus.clearFocus()
                if (target == Screen.Chat) inbox() else vm.screen = target
            }
        }
    }
}
