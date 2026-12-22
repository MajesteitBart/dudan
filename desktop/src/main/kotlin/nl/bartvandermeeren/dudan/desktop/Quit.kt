package nl.bartvandermeeren.dudan.desktop

import java.awt.Desktop
import java.awt.desktop.AppReopenedListener
import java.awt.desktop.QuitHandler
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nl.bartvandermeeren.dudan.desktop.live.LiveSessionController
import nl.bartvandermeeren.dudan.live.DesktopCalls
import nl.bartvandermeeren.dudan.ui.MainViewModel

/**
 * Calls as quitting sees them: [stop], so none starts any more, [running] until the call has hung up, and [hangUp],
 * which ends it within [limit] milliseconds. Part of a hang-up runs on the UI thread, so it finishes on [scope], with
 * the UI thread free.
 */
internal class QuitCall(
    val stop: () -> Unit,
    val running: () -> Boolean,
    val hangUp: suspend () -> Unit,
    val scope: CoroutineScope,
    val limit: Long = DesktopCalls.SHUTDOWN_LIMIT_MS,
) {
    companion object {
        /** Where there are no calls. */
        val None = QuitCall({}, { false }, {}, CoroutineScope(Dispatchers.Unconfined))

        /** What the release and the exit get after [limit], before the process is ended anyway. */
        const val MARGIN_MS = 2_000L
    }
}

/**
 * The one way out of dudan, for the tray and for the system. It runs on the UI thread, and only the first time.
 *
 * Live drives the real mouse and keyboard, so it and the voice [inbox] stop at once. Stopping Live can also wait for its
 * helper to end, and saving for a slow disk. So what the user wrote is saved meanwhile, on a thread of its own, and
 * neither waits for the other. [release] lets the next dudan start, so it comes after both.
 *
 * A step that throws doesn't hold up the next, and one that hangs can't keep dudan open. After [patience] milliseconds
 * [force] ends the process as it is, because a normal exit could wait for the same thing.
 *
 * First of all no call may start any more, also not one still being dialed. A running [call] is hung up first, at the
 * same time as Live stops; its own part, the microphone and what is shared, stops at once. The server is told meanwhile,
 * for up to the call's limit. So quitting then returns as soon as Live has stopped and the tray is gone, and ends on the
 * call's scope, with [patience] moved to that limit and [QuitCall.MARGIN_MS]. Chat marks can change while the call
 * ends, as a reply comes in, so [flushMarks] runs once more before [release]. On macOS there are no calls, so the
 * system's quit, which ends the process as soon as this returns, always has everything done by then.
 */
internal fun quitOnce(
    vm: MainViewModel,
    inbox: CoroutineScope,
    removeTray: () -> Unit,
    release: () -> Unit,
    exit: () -> Unit,
    live: LiveSessionController = vm.live,
    patience: Long = 5_000,
    force: () -> Unit = { Runtime.getRuntime().halt(0) },
    call: QuitCall = QuitCall.None,
    flushMarks: suspend () -> Unit = vm.marks::flush,
): () -> Unit {
    val asked = AtomicBoolean()
    return {
        if (asked.compareAndSet(false, true)) {
            each(call.stop)
            val calling = runCatching(call.running).getOrDefault(false)
            thread(isDaemon = true, name = "dudan-quit") {
                Thread.sleep(if (calling) call.limit + QuitCall.MARGIN_MS else patience)
                force()
            }
            each({ inbox.cancel() })
            val saving = thread(isDaemon = true, name = "dudan-save") { each(vm::flushDrafts, { runBlocking { flushMarks() } }) }
            if (!calling) {
                each(live::stopService, removeTray, { saving.join() }, vm.speaker::quitting, release, exit)
            } else {
                val hangingUp = call.scope.launch { withTimeoutOrNull(call.limit) { runCatching { call.hangUp() } } }
                each(live::stopService, removeTray)
                call.scope.launch {
                    hangingUp.join()
                    withContext(Dispatchers.IO) { saving.join() }
                    try {
                        flushMarks()
                    } catch (_: Exception) {
                    }
                    each(vm.speaker::quitting, release, exit)
                }
            }
        }
    }
}

private fun each(vararg steps: () -> Unit) = steps.forEach { runCatching(it) }

/** Java's link to the system for [action], or null where the system has no such thing. For those below that's everywhere but on macOS. */
private fun desktopFor(action: Desktop.Action): Desktop? =
    if (Desktop.isDesktopSupported()) Desktop.getDesktop().takeIf { it.isSupported(action) } else null

/**
 * macOS asks an app to quit for Cmd+Q, Quit in the Dock and logging out, and tells it about a click on its Dock icon.
 * Without a handler Java then exits on the spot, and what was typed last can be lost.
 */
internal fun followSystem(quit: () -> Unit, reopen: () -> Unit) {
    desktopFor(Desktop.Action.APP_QUIT_HANDLER)?.setQuitHandler(quitHandler(quit))
    desktopFor(Desktop.Action.APP_EVENT_REOPENED)?.addAppEventListener(AppReopenedListener { reopen() })
}

/** On macOS a window comes to the front of its own app only, so behind another app dudan has to ask for the foreground too. */
internal fun askForeground() {
    desktopFor(Desktop.Action.APP_REQUEST_FOREGROUND)?.requestForeground(false)
}

/** Java calls it on the UI thread, and performQuit ends the process right there. */
internal fun quitHandler(quit: () -> Unit) = QuitHandler { _, response ->
    quit()
    response.performQuit()
}
