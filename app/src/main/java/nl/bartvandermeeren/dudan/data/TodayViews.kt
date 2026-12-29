package nl.bartvandermeeren.dudan.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.format.DateFormat
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import nl.bartvandermeeren.dudan.MainActivity
import nl.bartvandermeeren.dudan.R

internal class TodayViews(
    private val context: Context, private val assistant: String, private val feed: TodayFeed,
    private val hint: Int, private val events: List<Appointment>, private val now: ZonedDateTime,
    private val clark: ClarkAvatar,
) {
    private val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    private val font = context.resources.configuration.fontScale
    private val pose = todayPose(now, feed.chats, events.firstOrNull())
    private val avatar = when (pose) {
        Pose.Question -> R.drawable.today_confused
        Pose.Working -> R.drawable.today_working
        Pose.Reply -> R.drawable.today_done
        Pose.Meeting -> R.drawable.today_listening
        Pose.Sleep -> R.drawable.today_sleep
        Pose.Idle -> R.drawable.today_idle
    }
    private val status = when (pose) {
        Pose.Question -> R.string.activity_approval
        Pose.Working -> R.string.activity_running
        Pose.Reply -> R.string.widget_new
        Pose.Meeting -> R.string.today_soon
        Pose.Sleep -> R.string.today_sleep
        Pose.Idle -> R.string.today_face_ready
    }

    private fun text(id: Int) = context.getString(id)
    private fun layout(id: Int) = RemoteViews(context.packageName, id)
    private fun RemoteViews.show(id: Int, visible: Boolean) = setViewVisibility(id, if (visible) View.VISIBLE else View.GONE)
    private fun RemoteViews.height(id: Int, dp: Float) = setViewLayoutHeight(id, dp, TypedValue.COMPLEX_UNIT_DIP)

    private fun launch(action: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            if (action == MainActivity.TODAY_CALL) setClassName(context, MainActivity.LIVE_SHORTCUT)
            this.action = action
            this.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            identifier = "today/$action/${feed.account}"
            putExtra(MainActivity.EXTRA_ACCOUNT, feed.account)
        }
        return PendingIntent.getActivity(context, 0, intent, flags)
    }

    private fun sheet(calendar: Boolean = false): PendingIntent {
        val intent = TodayActivity.intent(context, feed.account, calendar).apply {
            identifier = "today/$calendar/${feed.account}"
        }
        return PendingIntent.getActivity(context, 0, intent, flags)
    }

    private fun viewEvent(event: Appointment): PendingIntent {
        val intent = TodayActivity.intent(context, feed.account).apply {
            identifier = "today/event/${feed.account}/${event.eventId}/${event.start}"
            putExtra("eventId", event.eventId)
            putExtra("begin", event.start)
        }
        return PendingIntent.getActivity(context, 0, intent, flags)
    }

    private fun hide(brief: TodayBrief, item: String): PendingIntent {
        val intent = Intent(context, TodayWidget::class.java).apply {
            action = TodayWidget.HIDE
            identifier = "today/hide/${feed.account}/${brief.revision}/$item"
            putExtra("account", feed.account)
            putExtra("revision", brief.revision)
            putExtra("task", item)
        }
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    private fun taskSheet(task: FocusTask): PendingIntent {
        val intent = TodayActivity.intent(context, feed.account).apply {
            identifier = "today/task/" + PushWakes.sha256("${feed.account}/${task.id}")
            putExtra("todoist", task.id)
        }
        return PendingIntent.getActivity(context, 0, intent, flags)
    }

    private fun faceAction(): PendingIntent {
        val chat = when (pose) {
            Pose.Question -> feed.chats.firstOrNull { it.row.work?.state == WorkState.Approval }
            Pose.Working -> feed.chats.firstOrNull { it.row.work != null }
            Pose.Reply -> feed.chats.firstOrNull { it.row.mark.unread != null }
            else -> null
        }
        return when {
            chat != null -> openWidgetChat(context, feed.account, chat.row.id)
            pose == Pose.Meeting -> sheet(true)
            else -> launch(MainActivity.TODAY_ASK)
        }
    }

    private fun RemoteViews.bindPeek() {
        show(R.id.today_peek, pose == Pose.Reply || pose == Pose.Question)
        setImageViewResource(R.id.today_peek, if (pose == Pose.Question) clark.checking else clark.ready)
    }

    private fun face() = layout(R.layout.today_face).apply {
        setImageViewResource(R.id.today_avatar, avatar)
        bindPeek()
        setContentDescription(R.id.today_face, "$assistant · ${text(status)}")
        setOnClickPendingIntent(R.id.today_face, faceAction())
    }

    fun build(size: SizeF): RemoteViews {
        val spec = todaySize(size.width, size.height, font, feed.brief?.tasks?.size, events.size,
            showSignal = !feed.brief?.signal.isNullOrEmpty())
        if (spec.face) return face()
        return layout(R.layout.today).apply {
            removeAllViews(R.id.today_body)
            show(R.id.today_body, spec.messages > 0)
            show(R.id.today_rule, spec.bar && spec.messages > 0)
            show(R.id.today_bar, spec.bar)
            height(R.id.today_bar, if (spec.messages == 0) size.height.coerceAtMost(76f) else TODAY_BAR_DP.toFloat())
            val selected = when (pose) {
                Pose.Question -> clark.checking
                Pose.Working -> clark.thinking
                Pose.Meeting -> clark.listening
                Pose.Reply -> clark.ready
                else -> clark.idle
            }
            setImageViewResource(R.id.today_avatar, selected)
            setContentDescription(R.id.today_avatar, "$assistant · ${text(R.string.today_chats)}")
            setOnClickPendingIntent(R.id.today_avatar, launch(MainActivity.TODAY_INBOX))
            setOnClickPendingIntent(R.id.today_voice, launch(MainActivity.TODAY_CALL))
            setOnClickPendingIntent(R.id.today_compose, launch(MainActivity.TODAY_NEW))
            if (spec.messages > 0) addView(R.id.today_body, body(spec, size))
        }
    }

    private fun body(spec: TodaySize, size: SizeF): RemoteViews {
        val split = spec.split
        return layout(if (split) R.layout.today_split else R.layout.today_stack).apply {
            val clock = DateFormat.getTimeFormat(context)
            val brief = feed.brief?.takeIf { spec.signal || spec.tasks > 0 }
            val entries = feed.entries.take(spec.messages)
            val heights = spec.heights(todaySpace(size.height, spec.bar), font, entries.size)
            removeAllViews(R.id.today_events)
            val column = if (split) size.width / 2 else size.width
            for (index in 0..spec.extraEvents) {
                val room = if (index == 0) heights.date else EVENT_DP * font.coerceIn(1f, 1.6f)
                addView(R.id.today_events, eventRow(events.getOrNull(index), room, index == 0, column))
            }
            show(R.id.today_task_rule, brief != null)
            removeAllViews(R.id.today_tasks)
            if (brief != null) {
                if (spec.signal) addView(R.id.today_tasks, layout(R.layout.today_brief).apply {
                    height(R.id.today_brief, heights.signal)
                    setOnClickPendingIntent(R.id.today_hide_signal, hide(brief, HIDE_SIGNAL))
                    val updated = clock.format(Date(brief.at))
                    val compact = heights.signal < 60 * font
                    show(R.id.today_updated, !compact)
                    setTextViewText(R.id.today_updated, "Clark · $updated")
                    val summary = if (!compact) brief.signal else SpannableString("$updated · ${brief.signal}").apply {
                        setSpan(ForegroundColorSpan(0xff70decb.toInt()), 0, updated.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    setTextViewText(R.id.today_signal, summary)
                    setInt(R.id.today_signal, "setMaxLines", 2)
                    setOnClickPendingIntent(R.id.today_brief, openWidgetChat(context, feed.account, brief.source, brief.messageId))
                })
                for (task in brief.tasks.take(spec.tasks)) {
                    addView(R.id.today_tasks, layout(R.layout.today_task).apply {
                        height(R.id.today_task, heights.task)
                        setTextViewText(R.id.today_task_text, task.title)
                        setOnClickPendingIntent(R.id.today_task, taskSheet(task))
                        setOnClickPendingIntent(R.id.today_hide_task, hide(brief, task.id))
                        setContentDescription(R.id.today_hide_task, context.getString(R.string.today_hide_task, task.title))
                    })
                }
            }
            removeAllViews(R.id.today_replies)
            if (heights.heading > 0) addView(R.id.today_replies, layout(R.layout.today_inbox).apply {
                height(R.id.today_inbox, heights.heading)
            })
            if (entries.isEmpty()) addView(R.id.today_replies, reply(null, heights.reply))
            entries.forEach { addView(R.id.today_replies, reply(it.row, heights.reply)) }
        }
    }

    private fun eventRow(event: Appointment?, room: Float, first: Boolean, width: Float) =
        layout(R.layout.today_event).apply {
            val date = event?.let { Instant.ofEpochMilli(it.start).atZone(now.zone) } ?: now
            val locale = context.resources.configuration.locales[0]
            setTextViewText(R.id.today_week, date.format(DateTimeFormatter.ofPattern("EEE", locale)))
            setTextViewText(R.id.today_day, date.dayOfMonth.toString())
            val compact = width < 230 * font
            show(R.id.today_options, first)
            if (first) setOnClickPendingIntent(R.id.today_options, sheet(true))
            val title = event?.title?.ifBlank { text(R.string.today_event) }
                ?: text(if (hint == R.string.today_connect) R.string.today_today else hint)
            val soon = first && pose == Pose.Meeting
            val detail = if (event != null) {
                val clock = DateFormat.getTimeFormat(context)
                val start = clock.format(Date(event.start))
                when {
                    compact -> start
                    soon -> "$start · ${text(R.string.today_soon)}"
                    else -> "$start – ${clock.format(Date(event.end))}"
                }
            } else text(when (hint) {
                R.string.today_connect -> R.string.today_manage
                R.string.today_free -> R.string.today_week_ahead
                else -> R.string.today_calendar
            })
            setTextViewText(R.id.today_event_name, title)
            setTextViewText(R.id.today_event_time, detail)
            setTextColor(R.id.today_event_time, if (soon) 0xff70decb.toInt() else 0xffb4b4bc.toInt())
            height(R.id.today_event, room)
            setOnClickPendingIntent(R.id.today_event, event?.let(::viewEvent) ?: sheet(true))
        }

    private fun reply(row: InboxRow?, room: Float) = layout(R.layout.today_reply).apply {
        height(R.id.today_reply, room)
        show(R.id.today_state, row != null)
        if (row == null) {
            val label = if (feed.empty == R.string.widget_empty) R.string.today_quiet else feed.empty
            setTextViewText(R.id.today_thread, text(label))
            setTextColor(R.id.today_thread, 0xffb4b4bc.toInt())
            setOnClickPendingIntent(R.id.today_reply, launch(MainActivity.TODAY_INBOX))
        } else {
            val state = when {
                row.mark.unread != null -> R.string.widget_new
                row.mark.priority -> R.string.today_priority
                else -> R.string.today_read
            }
            setTextViewText(R.id.today_thread, row.todayTitle() ?: text(R.string.untitled_chat))
            setTextViewText(R.id.today_state, if (row.mark.priority) "★ ${text(state)}" else text(state))
            if (state != R.string.today_read) setTextColor(R.id.today_state, 0xff70decb.toInt())
            setOnClickPendingIntent(R.id.today_reply, openWidgetChat(context, feed.account, row.id))
        }
    }
}
