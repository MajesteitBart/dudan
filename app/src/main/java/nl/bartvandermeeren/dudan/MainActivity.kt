package nl.bartvandermeeren.dudan

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nl.bartvandermeeren.dudan.data.AppVisibility
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.live.LiveCallService
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.live.CallPhase
import nl.bartvandermeeren.dudan.ui.DudanRoot
import nl.bartvandermeeren.dudan.ui.chat.MediaViewer
import nl.bartvandermeeren.dudan.ui.chat.PlaybackService
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.Sky

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        if (handlesLaunchIntent(restored = savedInstanceState != null, intent.flags)) handleIntent(intent)
        setContent {
            val settings by vm.settings.collectAsStateWithLifecycle()
            DudanTheme(
                themeMode = settings?.themeMode,
                reduceTransparency = settings?.reduceTransparency == true,
                accent = Accent.from(settings?.accent),
                harness = settings?.harness ?: Harness.Default,
                sky = Sky.from(settings?.sky),
            ) {
                val light = !nl.bartvandermeeren.dudan.ui.theme.LocalDark.current
                androidx.compose.runtime.SideEffect {
                    androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = light
                        isAppearanceLightNavigationBars = light
                    }
                }
                DudanRoot(vm)
                PlaybackService.current?.let { item ->
                    MediaViewer(item, onClose = { PlaybackService.close(item) })
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AppVisibility.activityResumed = true
        appContainer.phoneControl.ensureRunning()
        appContainer.ensureWakeWord()
        vm.onAppResumed()
    }

    override fun onPause() {
        AppVisibility.activityResumed = false
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !LiveCallService.visible(this)) vm.liveCalls.current.value?.end()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (handlesLaunchIntent(restored = false, intent.flags)) handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val account = intent.getStringExtra(EXTRA_ACCOUNT)
        val assistant = intent.action == Intent.ACTION_ASSIST || intent.action == Intent.ACTION_VOICE_COMMAND
        val widgetCall = intent.action == TODAY_CALL
        val live = widgetCall || intent.getBooleanExtra(EXTRA_START_LIVE, false)
        val fromAssistant = intent.getBooleanExtra(EXTRA_FROM_ASSISTANT, false)
        if (widgetCall && account == null) return
        vm.liveCalls.current.value?.let { active ->
            if (!(live || assistant) || active.state.value.phase != CallPhase.Ended) return
            vm.liveCalls.dismiss(active)
        }
        // Handle shortcuts before session extras. Even an overlay with a previous
        // conversation must not open it or mark it read on the way to a fresh call.
        if (live || assistant) {
            vm.requestVoice(live = live, external = intent.component?.className != LIVE_SHORTCUT,
                account = account, assistant = assistant || fromAssistant)
            return
        }
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        if (sessionId != null) {
            if (account == null) vm.openSession(sessionId)
            else vm.openNotification(sessionId, account, intent.getStringExtra(EXTRA_MESSAGE_ID))
        }
        val startVoice = intent.getBooleanExtra(EXTRA_START_VOICE, false)
        // The overlay hands over before its first message too; what follows is still an assistant chat.
        if (sessionId == null && fromAssistant) vm.newChat(ModelProfile.Assistant)
        when (intent.action) {
            TODAY_DRAFT -> if (account != null) {
                val draft = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                intent.removeExtra(Intent.EXTRA_TEXT)
                vm.todayRequest(TODAY_DRAFT, account, draft)
            }
            TODAY_REFRESH -> if (account != null) vm.todayRequest(TODAY_REFRESH, account,
                nl.bartvandermeeren.dudan.data.TODAY_TAG + " " + getString(R.string.today_request_refresh))
            TODAY_ASK, TODAY_INBOX, TODAY_VOICE, TODAY_NEW -> if (account != null) vm.todayRequest(intent.action!!, account)
            Intent.ACTION_SEND -> {
                val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (stream != null) vm.acceptShared(listOf(stream), text, intent.type) else text?.let(vm::acceptSharedText)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val streams = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                if (streams.isNotEmpty()) vm.acceptShared(streams, intent.getStringExtra(Intent.EXTRA_TEXT), intent.type)
            }
        }
        if (startVoice) vm.requestVoice()
    }

    companion object {
        internal const val LIVE_SHORTCUT = "nl.bartvandermeeren.dudan.LiveShortcut"
        internal const val TODAY_NEW = "nl.bartvandermeeren.dudan.today.NEW"
        internal const val TODAY_CALL = "nl.bartvandermeeren.dudan.today.CALL"
        internal const val TODAY_DRAFT = "nl.bartvandermeeren.dudan.today.DRAFT"
        internal const val TODAY_REFRESH = "nl.bartvandermeeren.dudan.today.REFRESH"
        internal const val TODAY_ASK = "nl.bartvandermeeren.dudan.today.ASK"
        internal const val TODAY_INBOX = "nl.bartvandermeeren.dudan.today.INBOX"
        internal const val TODAY_VOICE = "nl.bartvandermeeren.dudan.today.VOICE"

        // Stable intent keys for callers created before the rename.
        const val EXTRA_ACCOUNT = "nl.bartvandermeeren.dudan.ACCOUNT"
        const val EXTRA_MESSAGE_ID = "nl.bartvandermeeren.dudan.MESSAGE_ID"
        const val EXTRA_SESSION_ID = "nl.bartvandermeeren.aight.SESSION_ID"
        const val EXTRA_START_VOICE = "nl.bartvandermeeren.aight.START_VOICE"
        const val EXTRA_START_LIVE = "nl.bartvandermeeren.aight.START_LIVE"
        const val EXTRA_FROM_ASSISTANT = "nl.bartvandermeeren.aight.FROM_ASSISTANT"
    }
}

/**
 * Whether onCreate acts on the intent that started the activity. A restored activity already did.
 * Reopening from Recents after Back replays the intent that started the task: for an assistant
 * hand-off that would bring back its chat, or start Live again, so dudan opens like the launcher does.
 */
internal fun handlesLaunchIntent(restored: Boolean, flags: Int): Boolean =
    !restored && flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
