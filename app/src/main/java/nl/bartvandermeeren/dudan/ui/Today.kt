package nl.bartvandermeeren.dudan.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalTime
import kotlinx.coroutines.delay
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.*
import nl.bartvandermeeren.dudan.ui.components.LiveCallButton
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.extras.BrowseBadge
import nl.bartvandermeeren.dudan.ui.theme.*

internal data class TodayFeed(val active: List<InboxRow>, val resume: InboxRow?)

internal fun todayFeed(sessions: List<SessionSummary>, marks: Marks, work: Map<String, ChatWork>): TodayFeed {
    val groups = inboxRows(sessions, marks, work)
    val rows = groups[InboxGroup.Inbox].orEmpty()
    val unread = rows.filter { it.mark.unread != null }.sortedByDescending { it.mark.changed }
    val recent = rows.asSequence().filter { it.mark.unread == null && it.session != null && it.title.isNotBlank() }
        .maxByOrNull { it.session?.lastActive ?: it.session?.startedAt ?: 0.0 }
    return TodayFeed(groups[InboxGroup.Active].orEmpty() + unread, recent)
}

@Composable
internal fun Today(
    vm: MainViewModel, user: String, wide: Boolean, panel: Boolean,
    modifier: Modifier, onPanel: () -> Unit, onModel: () -> Unit, onChat: (String) -> Unit, onLive: () -> Unit,
) {
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val work by vm.work.collectAsStateWithLifecycle()
    val marks = vm.marks
    val feed = remember(sessions.items, marks, work) { todayFeed(sessions.items, marks, work) }
    val waiting = work.count { it.value.state == WorkState.Approval }
    val compact = WindowInsets.ime.getBottom(LocalDensity.current) > 0 || vm.composerText.isNotEmpty()
    var menu by remember { mutableStateOf(false) }
    var hour by remember { mutableIntStateOf(LocalTime.now().hour) }
    LaunchedEffect(Unit) {
        while (true) {
            hour = LocalTime.now().hour
            delay(60_000)
        }
    }
    val greeting = stringResource(when (hour) {
        in 5..11 -> R.string.today_morning
        in 12..17 -> R.string.today_afternoon
        in 18..23 -> R.string.today_evening
        else -> R.string.today_night
    })
    val summary = when {
        waiting > 0 -> stringResource(R.string.activity_waiting_count, waiting)
        feed.active.size > work.size -> stringResource(R.string.activity_new_count, feed.active.size - work.size)
        work.isNotEmpty() -> stringResource(R.string.activity_active_count, work.size)
        else -> stringResource(R.string.today_ready)
    }
    BoxWithConstraints(modifier.statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        val heroHeight = (maxHeight * (if (feed.active.isEmpty()) .52f else .37f)).coerceIn(156.dp, 350.dp)
        val short = compact || maxHeight < 355.dp
        val base = Palette.Background
        val sky = LocalSky.current
        val welcome = if (LocalDark.current && !LocalReduceTransparency.current) Modifier else {
            val tint = lerp(base, sky.high, if (LocalDark.current) .35f else .16f)
            Modifier.background(Brush.verticalGradient(listOf(base, tint, base)))
        }
        LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
            stickyHeader {
                Row(Modifier.fillMaxWidth().background(base).heightIn(min = 56.dp)
                    .padding(start = 6.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (wide) IconButton(onClick = onPanel) {
                        Icon(DudanIcons.SidePanel, stringResource(if (panel) R.string.today_hide else R.string.today_show), tint = Palette.Icon)
                    } else IconButton(onClick = onPanel) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.inbox_title), tint = Palette.Icon)
                    }
                    Text(stringResource(if (wide) R.string.nav_today else R.string.new_chat), Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
                    LiveCallButton(onLive)
                    IconButton(onClick = { vm.screen = Screen.Search }) {
                        Icon(Icons.Outlined.Search, stringResource(R.string.today_search), tint = Palette.Icon)
                    }
                    if (!wide) {
                        IconButton(onClick = onModel) {
                            Icon(Icons.Outlined.Tune, stringResource(R.string.model_picker_title), tint = Palette.Icon)
                        }
                    } else Box {
                        IconButton(onClick = { menu = true }) {
                            Icon(Icons.Outlined.MoreVert, stringResource(R.string.action_more), tint = Palette.Icon)
                        }
                        GlassDropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.model_picker_title)) },
                                leadingIcon = { Icon(Icons.Outlined.Tune, null) }, onClick = { menu = false; onModel() })
                            Destination.entries.filterNot { it == Destination.Chats }.forEach { dest ->
                                DropdownMenuItem(text = { Text(stringResource(if (dest == Destination.Tasks) R.string.scheduled_tasks else dest.label)) },
                                    leadingIcon = { Icon(dest.icon, null) }, onClick = { menu = false; vm.screen = dest.screen })
                            }
                        }
                    }
                }
            }
            if (!short) item("welcome") {
                Column(Modifier.fillMaxWidth().heightIn(min = heroHeight)
                    .then(welcome).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Daymark(hour)
                    Spacer(Modifier.height(14.dp))
                    Text(if (user.isBlank()) greeting else stringResource(R.string.today_name, greeting, user.trim()),
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Medium),
                        textAlign = TextAlign.Center, color = Palette.TextPrimary)
                    Spacer(Modifier.height(7.dp))
                    Text(summary, color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                }
            }
            if (feed.active.isNotEmpty()) item("activity") {
                Column(Modifier.padding(horizontal = 20.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Palette.ChromeSolid)) {
                    feed.active.take(3).forEachIndexed { index, row ->
                        if (index != 0) HorizontalDivider(Modifier.padding(start = 66.dp, end = 16.dp), color = Palette.Hairline)
                        TodayRow(row) { onChat(row.id) }
                    }
                    if (feed.active.size > 3) {
                        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { vm.screen = Screen.Activity }
                            .heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            BrowseBadge(Icons.Outlined.Timeline)
                            Text(stringResource(R.string.today_all),
                                Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Palette.TextSecondary)
                        }
                    }
                }
            }
            if (sessions.error != null) item {
                TextButton(onClick = vm::refreshSessions, modifier = Modifier.padding(horizontal = 20.dp)) {
                    Text(stringResource(R.string.activity_offline) + " " + stringResource(R.string.action_retry))
                }
            }
            feed.resume?.let { row ->
                item("resume") {
                    Text(stringResource(R.string.today_continue), Modifier.padding(start = 34.dp, top = 18.dp, bottom = 8.dp),
                        style = MaterialTheme.typography.labelLarge, color = Palette.TextSecondary)
                    Box(Modifier.padding(horizontal = 20.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp))
                        .background(Color(0xFF0D203C)).clickable(role = Role.Button) { onChat(row.id) }) {
                        Horizon(Modifier.matchParentSize())
                        Row(Modifier.fillMaxWidth().heightIn(min = 108.dp).padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(row.title, style = MaterialTheme.typography.titleMedium, color = Color.White,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.height(4.dp))
                                Text(row.preview ?: stringResource(R.string.today_open), color = Color(0xFFE1EBFF),
                                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.fillMaxWidth(.19f))
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Color.White)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun TodayRow(row: InboxRow, onClick: () -> Unit) {
    val approval = row.work?.state == WorkState.Approval
    val status = when (row.work?.state) {
        WorkState.Approval -> R.string.activity_approval
        WorkState.Reconnecting -> R.string.activity_reconnecting
        WorkState.Stopping -> R.string.status_stopping
        WorkState.Running -> R.string.activity_running
        WorkState.Background -> R.string.activity_background
        null -> when (row.mark.unread) {
            Arrival.Scheduled -> R.string.activity_scheduled
            Arrival.Background -> R.string.activity_result
            else -> R.string.activity_reply
        }
    }
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 76.dp)
        .padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        when {
            approval -> BrowseBadge(Icons.Outlined.Shield, Color(0xFFC55C00))
            row.work == null -> BrowseBadge(Icons.Outlined.ChatBubbleOutline, Color(0xFF118062))
            else -> BrowseBadge(Icons.Outlined.Timeline)
        }
        Column(Modifier.weight(1f)) {
            Text(row.title.ifBlank { stringResource(R.string.untitled_chat) }, style = MaterialTheme.typography.titleMedium,
                color = Palette.TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(stringResource(status), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Palette.TextSecondary)
    }
}

@Composable
private fun Daymark(hour: Int) {
    val night = hour < 6 || hour >= 18
    Canvas(Modifier.size(86.dp, 64.dp)) {
        fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
        val gold = Color(0xFFFFCB54)
        val centre = point(.62f,.42f)
        val r = size.height * .34f
        val disc = Brush.verticalGradient(listOf(Color(0xFFFFEDA5),gold),centre.y-r,centre.y+r)
        if (night) {
            val crescent = Path().apply {
                moveTo(centre.x,centre.y-r)
                cubicTo(centre.x-1.42f*r,centre.y-r,centre.x-1.3f*r,centre.y+1.25f*r,centre.x,centre.y+r)
                cubicTo(centre.x+.6f*r,centre.y+.91f*r,centre.x+.96f*r,centre.y+.44f*r,centre.x+r,centre.y+.12f*r)
                cubicTo(centre.x+.29f*r,centre.y+.37f*r,centre.x-.35f*r,centre.y-.38f*r,centre.x,centre.y-r)
            }
            drawPath(crescent,disc)
        } else drawCircle(disc,r,centre)
        for ((x,y) in listOf(.15f to .34f,.78f to .14f,.91f to .55f)) {
            val p = point(x,y)
            drawOval(gold,p - Offset(1.dp.toPx(),4.dp.toPx()),Size(2.dp.toPx(),8.dp.toPx()))
            drawOval(gold,p - Offset(3.dp.toPx(),1.dp.toPx()),Size(6.dp.toPx(),2.dp.toPx()))
        }
        val cloud = Brush.verticalGradient(listOf(Color.White,Color(0xFF8BB7FE)),size.height*.39f,size.height*.95f)
        drawRoundRect(cloud,point(.12f,.62f),Size(size.width*.58f,size.height*.33f),androidx.compose.ui.geometry.CornerRadius(r))
        drawCircle(cloud,size.height*.225f,point(.39f,.63f))
        drawCircle(cloud,size.height*.17f,point(.57f,.74f))
    }
}

/** An illustration, never a downloaded thumbnail from the user's chat. */
@Composable
internal fun Horizon(modifier: Modifier, sky: Sky = LocalSky.current, preview: Boolean = false) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRect(Brush.verticalGradient(listOf(sky.top,sky.mid,Color(0xFFFFAC7F),sky.deep)))
        drawCircle(Color(0xFFFFEDB0),h*.105f,Offset(w*.78f,h*.52f))
        for (i in 0..2) {
            val ridge = Path().apply {
                moveTo(0f,h)
                lineTo(0f,h*.45f)
                quadraticTo(w*.44f,h*(.18f+i*.41f),w*.75f,h*(.69f+i*.11f))
                lineTo(w,h*(.4f+i*.14f))
                lineTo(w,h)
                close()
            }
            drawPath(ridge,lerp(sky.mid,Color(0xFF071831),.32f+i*.29f))
        }
        if (!preview) drawRect(Brush.horizontalGradient(0f to Color(0xFF0C1C37),.55f to Color(0xEF0C1C37),.82f to Color.Transparent,1f to Color(0x77061329)))
    }
}
