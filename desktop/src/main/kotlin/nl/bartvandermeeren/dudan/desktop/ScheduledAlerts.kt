package nl.bartvandermeeren.dudan.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.data.HermesMessage
import nl.bartvandermeeren.dudan.data.ScheduledCatchUp
import nl.bartvandermeeren.dudan.data.SeenMarks
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.ui.MainViewModel

internal data class TrayTarget(val account: String, val sessionId: String, val messageId: String? = null)

/** Reuse the list fetched on focus. Continue checking while the window is in the tray. */
internal suspend fun MainViewModel.watchScheduledResults(
    onScreen: (String) -> Boolean,
    announce: (SessionSummary, HermesMessage) -> Unit,
): Unit = coroutineScope {
    launch {
        while (true) {
            delay(15 * 60_000L)
            val state = engine.sessions.value
            if (!state.loading && state.items.any { it.mainChat }) engine.refreshSessions()
        }
    }
    engine.listings.collect { (server, listing) ->
        val config = settings.value
        if (config.server != server || listing.sessions.none { it.mainChat }) return@collect
        val account = server.placementAccount()
        listing.sessions.firstOrNull { it.mainChat }?.let { marks.promote(it.id) }
        val now = ScheduledCatchUp.serverNow(listing.sessions, listing.serverSeconds) ?: return@collect
        var seen = SeenMarks.decode(marks.current.value.scheduled)?.takeIf { it.server == account } ?: run {
            marks.checked(ScheduledCatchUp.start(account, now, listing.sessions))
            return@collect
        }
        val client = apiFor(server)
        val sessions = try {
            ScheduledCatchUp.sessions(client, listing, seen.since, if (config.showAllChannels) null else "api_server")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@collect
        }
        for (chat in ScheduledCatchUp.due(sessions, seen)) {
            if (chat.source != null && chat.source != "api_server" && chat.source != "dudan") continue
            val batch = try {
                ScheduledCatchUp.read(client, chat, seen, now)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            if (settings.value.server != server) return@collect
            val state = marks.current.value
            val results = batch.rows.associateBy { ScheduledCatchUp.identity(chat.id, it) } - state.announced.toSet()
            seen = seen.seen(chat.id, batch.upTo, chat.latestDeliveryId)
            marks.checked(seen, results.keys.toList())
            if (onScreen(chat.id)) {
                if (batch.rows.isNotEmpty()) engine.load(chat.id)
                continue
            }
            for (row in results.values) {
                val quiet = ScheduledCatchUp.quiet(chat, row, { state.of(it).muted }, {
                    (state.of(it).snoozedUntil ?: 0) > System.currentTimeMillis()
                })
                if (!quiet) announce(chat, row)
            }
        }
    }
}
