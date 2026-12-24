package nl.bartvandermeeren.dudan.assist

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import nl.bartvandermeeren.dudan.MainActivity
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.appContainer
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.PushWakes
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.Sky

/**
 * The overlay Android shows when the user invokes the assistant (long-press power or home, corner
 * swipe). Hosts a Compose UI, so it provides the lifecycle owners Compose normally gets from an activity.
 */
class DudanSession(context: Context) :
    VoiceInteractionSession(context),
    LifecycleOwner,
    SavedStateRegistryOwner,
    ViewModelStoreOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    private val scope = MainScope()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    private val state = AssistState(
        context = context,
        container = context.appContainer,
        scope = scope,
        openInApp = ::openInApp,
        dismiss = { hide() },
        setBackdropBlur = ::setBackdropBlur,
    )

    init {
        setTheme(R.style.Theme_Dudan_Assist)
        savedStateController.performAttach()
        savedStateController.performRestore(null)
    }

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        window.window?.let { w ->
            WindowCompat.setDecorFitsSystemWindows(w, false)
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            w.isNavigationBarContrastEnforced = false
            w.decorView.let { decor ->
                decor.setViewTreeLifecycleOwner(this)
                decor.setViewTreeSavedStateRegistryOwner(this)
                decor.setViewTreeViewModelStoreOwner(this)
            }
        }
    }

    override fun onCreateContentView(): View = ComposeView(context).apply {
        setViewTreeLifecycleOwner(this@DudanSession)
        setViewTreeSavedStateRegistryOwner(this@DudanSession)
        setViewTreeViewModelStoreOwner(this@DudanSession)
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(this@DudanSession))
        setContent {
            DudanTheme(
                themeMode = state.settings?.themeMode,
                reduceTransparency = state.settings?.reduceTransparency == true,
                accent = Accent.from(state.settings?.accent),
                harness = state.settings?.harness ?: Harness.Default,
                sky = Sky.from(state.settings?.sky),
            ) {
                AssistOverlay(state)
            }
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        // The side button returns to the current call instead of opening a second recorder.
        val active = context.appContainer.liveCalls.current.value
        if (active != null && active.state.value.phase != nl.bartvandermeeren.dudan.live.CallPhase.Ended) {
            openInApp(active.session, OpenMode.Chat)
            return
        }
        val opener = Opener.from(args?.getString(DudanVoiceInteractionService.EXTRA_OPENER))
        val trusted = when (opener) {
            Opener.Assist -> isSystemGesture(showFlags)
            Opener.WakeWord -> DudanVoiceInteractionService.isOwnWake(args)
            Opener.ListenEntry -> false
        }
        state.onShown(opener, trusted)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        state.screenshot = screenshot.takeIf { context.appContainer.liveCalls.current.value == null }
    }

    override fun onHide() {
        state.onHidden()
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
        super.onHide()
    }

    override fun onDestroy() {
        state.speech.cancel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Frosts the app underneath so the overlay's panels float over it, or turns that off for Reduce
     * transparency. Phones without cross-window blur ignore the flag; the overlay then draws its
     * panels solid (see windowGlass).
     */
    private fun setBackdropBlur(on: Boolean) {
        val w = window.window ?: return
        if (on) w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND) else w.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        w.attributes = w.attributes.apply {
            blurBehindRadius = if (on) (OVERLAY_BLUR_DP * context.resources.displayMetrics.density).toInt() else 0
        }
    }

    private companion object {
        /**
         * Any app can sit behind the overlay: photos, video, dense text. NN/g's glassmorphism guidance
         * asks for enough blur that the background stays visible but not identifiable.
         */
        const val OVERLAY_BLUR_DP = 28
    }

    private fun openInApp(sessionId: String?, mode: OpenMode) {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (mode == OpenMode.Chat || mode == OpenMode.Voice) {
            sessionId?.let { intent.putExtra(MainActivity.EXTRA_SESSION_ID, it) }
        }
        intent.putExtra(MainActivity.EXTRA_FROM_ASSISTANT, true)
        when (mode) {
            OpenMode.Voice -> intent.putExtra(MainActivity.EXTRA_START_VOICE, true)
            OpenMode.Live, OpenMode.ConfirmLive -> {
                if (mode == OpenMode.Live) intent.setClassName(context, MainActivity.LIVE_SHORTCUT)
                state.settings?.let { intent.putExtra(MainActivity.EXTRA_ACCOUNT, PushWakes.accountOf(it.server)) }
                intent.putExtra(MainActivity.EXTRA_START_LIVE, true)
            }
            OpenMode.Chat -> Unit
        }
        try {
            // The session window is visible, so this launch is allowed from here.
            context.startActivity(intent)
        } catch (_: Exception) {
            startAssistantActivity(intent)
        }
        hide()
    }
}

/** Source flags come from Android. Assist data and a screenshot alone identify no caller. */
internal fun isSystemGesture(flags: Int): Boolean =
    flags and VoiceInteractionSession.SHOW_SOURCE_APPLICATION == 0 &&
        flags and (VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE or VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK) != 0
