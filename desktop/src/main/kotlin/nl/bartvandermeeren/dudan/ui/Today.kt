package nl.bartvandermeeren.dudan.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.LocalTime
import kotlinx.coroutines.delay
import nl.bartvandermeeren.dudan.desktop.ChatGroups
import nl.bartvandermeeren.dudan.desktop.ChatWork
import nl.bartvandermeeren.dudan.desktop.WorkState
import nl.bartvandermeeren.dudan.desktop.chatPreview
import nl.bartvandermeeren.dudan.desktop.chatTitle
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
import nl.bartvandermeeren.dudan.ui.chat.LiveAction
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.windowDragRegion
import nl.bartvandermeeren.dudan.ui.extras.BrowseBadge
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.LocalReduceTransparency
import nl.bartvandermeeren.dudan.ui.theme.LocalSky
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.theme.Sky
import org.jetbrains.compose.resources.stringResource

internal data class TodayItem(
    val id: String,
    val title: String,
    val preview: String?,
    val work: ChatWork?,
    val unread: Boolean,
    val scheduled: Boolean,
)

internal data class TodayFeed(val active: List<TodayItem>, val resume: TodayItem?)

internal fun todayFeed(groups: ChatGroups, work: Map<String, ChatWork>): TodayFeed {
    val activeRows = listOfNotNull(groups.main) + groups.working + groups.active
    val live = activeRows.filter { it.session.id in work }.map { row ->
        TodayItem(
            id = row.session.id,
            title = row.session.chatTitle.ifBlank { work[row.session.id]?.question.orEmpty() },
            preview = row.session.chatPreview,
            work = work[row.session.id],
            unread = row.unread,
            scheduled = row.session.jobId != null,
        )
    }.sortedBy { it.work?.state }
    val liveIds = live.mapTo(hashSetOf()) { it.id }
    val unread = activeRows.filter { it.unread && it.session.id !in liveIds }.map { row ->
        TodayItem(
            id = row.session.id,
            title = row.session.chatTitle,
            preview = row.session.chatPreview,
            work = null,
            unread = true,
            scheduled = row.session.jobId != null,
        )
    }
    val recent = activeRows.asSequence()
        .filter { !it.unread && it.session.id !in liveIds && it.session.chatTitle.isNotBlank() }
        .maxByOrNull { it.session.lastActive ?: it.session.startedAt ?: 0.0 }
        ?.let { row ->
            TodayItem(
                id = row.session.id,
                title = row.session.chatTitle,
                preview = row.session.chatPreview,
                work = null,
                unread = false,
                scheduled = row.session.jobId != null,
            )
        }
    return TodayFeed(live + unread, recent)
}

@Composable
internal fun Today(
    vm: MainViewModel,
    user: String,
    wide: Boolean,
    panel: Boolean,
    modifier: Modifier,
    onPanel: () -> Unit,
    onModel: () -> Unit,
    onChat: (String) -> Unit,
) {
    val sessions by vm.sessions.collectAsState()
    val allChats by vm.allChats.collectAsState()
    val work by vm.work.collectAsState()
    val feed = remember(allChats, work) { todayFeed(allChats, work) }
    val waiting = work.count { it.value.state == WorkState.Approval }
    val compact = vm.composerText.isNotEmpty()
    var menu by remember { mutableStateOf(false) }
    var hour by remember { mutableIntStateOf(LocalTime.now().hour) }
    LaunchedEffect(Unit) {
        while (true) {
            hour = LocalTime.now().hour
            delay(60_000)
        }
    }
    val greeting = stringResource(
        when (hour) {
            in 5..11 -> Res.string.today_morning
            in 12..17 -> Res.string.today_afternoon
            in 18..23 -> Res.string.today_evening
            else -> Res.string.today_night
        },
    )
    val summary = when {
        waiting > 0 -> stringResource(Res.string.activity_waiting_count, waiting)
        feed.active.size > work.size -> stringResource(Res.string.activity_new_count, feed.active.size - work.size)
        work.isNotEmpty() -> stringResource(Res.string.activity_active_count, work.size)
        else -> stringResource(Res.string.today_ready)
    }
    val base = Palette.Background
    val sky = LocalSky.current
    val fullBg = if (LocalDark.current && !LocalReduceTransparency.current) Modifier else {
        val tint = lerp(base, sky.high, if (LocalDark.current) .30f else .14f)
        Modifier.background(Brush.verticalGradient(0f to base, 0.24f to tint, 0.56f to base))
    }
    BoxWithConstraints(modifier.then(fullBg), contentAlignment = Alignment.TopCenter) {
        val heroHeight = (maxHeight * (if (feed.active.isEmpty()) .52f else .37f)).coerceIn(156.dp, 350.dp)
        val short = compact || maxHeight < 355.dp
        val welcome = Modifier
        val chromeEnd = LocalWindowChrome.current.controlsWidth
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    .padding(start = 6.dp, end = 8.dp + chromeEnd),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (wide) IconButton(onClick = onPanel) {
                    Icon(
                        DudanIcons.SidePanel,
                        stringResource(if (panel) Res.string.today_hide else Res.string.today_show),
                        tint = Palette.Icon,
                    )
                } else IconButton(onClick = onPanel) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(Res.string.inbox_title), tint = Palette.Icon)
                }
                Box(Modifier.weight(1f).heightIn(min = 52.dp).windowDragRegion(), contentAlignment = Alignment.CenterStart) {
                    Text(
                        stringResource(if (wide) Res.string.nav_today else Res.string.new_chat),
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        color = Palette.TextPrimary,
                    )
                }
                nl.bartvandermeeren.dudan.live.CallAction(vm)
                if (!wide || !panel) LiveAction(vm, compact = true)
                IconButton(onClick = { vm.screen = Screen.Search }) {
                    Icon(Icons.Outlined.Search, stringResource(Res.string.today_search), tint = Palette.Icon)
                }
                if (!wide) {
                    IconButton(onClick = onModel) {
                        Icon(Icons.Outlined.Tune, stringResource(Res.string.model_picker_title), tint = Palette.Icon)
                    }
                } else Box {
                    IconButton(onClick = { menu = true }) {
                        Icon(Icons.Outlined.MoreVert, stringResource(Res.string.action_more), tint = Palette.Icon)
                    }
                    GlassDropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(Res.string.model_picker_title)) },
                            leadingIcon = { Icon(Icons.Outlined.Tune, null) },
                            onClick = { menu = false; onModel() },
                        )
                        Destination.entries.filterNot { it == Destination.Chats }.forEach { dest ->
                            DropdownMenuItem(
                                text = { Text(stringResource(if (dest == Destination.Tasks) Res.string.scheduled_tasks else dest.label)) },
                                leadingIcon = { Icon(dest.icon, null) },
                                onClick = { menu = false; vm.screen = dest.screen },
                            )
                        }
                    }
                }
            }
            LazyColumn(Modifier.widthIn(max = 680.dp).weight(1f).fillMaxWidth()) {
            if (!short) item("welcome") {
                Column(
                    Modifier.fillMaxWidth().heightIn(min = heroHeight).then(welcome).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Daymark(hour)
                    Spacer(Modifier.height(14.dp))
                    Text(
                        if (user.isBlank()) greeting else stringResource(Res.string.today_name, greeting, user.trim()),
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Medium),
                        textAlign = TextAlign.Center,
                        color = Palette.TextPrimary,
                    )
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
                        Row(
                            Modifier.fillMaxWidth().clickable(role = Role.Button) { vm.screen = Screen.Activity }
                                .heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BrowseBadge(Icons.Outlined.Timeline)
                            Text(
                                stringResource(Res.string.today_all),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                                color = Palette.TextPrimary,
                            )
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Palette.TextSecondary)
                        }
                    }
                }
            }
            if (sessions.error != null) item {
                TextButton(onClick = vm::refreshSessions, modifier = Modifier.padding(horizontal = 20.dp)) {
                    Text(stringResource(Res.string.activity_offline) + " " + stringResource(Res.string.action_retry))
                }
            }
            feed.resume?.let { row ->
                item("resume") {
                    Text(
                        stringResource(Res.string.today_continue),
                        Modifier.padding(start = 34.dp, top = 18.dp, bottom = 8.dp),
                        style = MaterialTheme.typography.labelLarge,
                        color = Palette.TextSecondary,
                    )
                    Box(
                        Modifier.padding(horizontal = 20.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp))
                            .background(Color(0xFF0D203C)).clickable(role = Role.Button) { onChat(row.id) },
                    ) {
                        Horizon(Modifier.matchParentSize())
                        Row(Modifier.fillMaxWidth().heightIn(min = 108.dp).padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    row.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    row.preview ?: stringResource(Res.string.today_open),
                                    color = Color(0xFFE1EBFF),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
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
}

@Composable
private fun TodayRow(row: TodayItem, onClick: () -> Unit) {
    val approval = row.work?.state == WorkState.Approval
    val status = when (row.work?.state) {
        WorkState.Approval -> Res.string.activity_approval
        WorkState.Reconnecting -> Res.string.activity_reconnecting
        WorkState.Stopping -> Res.string.status_stopping
        WorkState.Running -> Res.string.activity_running
        WorkState.Background -> Res.string.activity_background
        null -> if (row.scheduled) Res.string.activity_scheduled else Res.string.activity_reply
    }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 76.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            approval -> BrowseBadge(Icons.Outlined.Shield, Color(0xFFC55C00))
            row.work == null -> BrowseBadge(Icons.Outlined.ChatBubbleOutline, Color(0xFF118062))
            else -> BrowseBadge(Icons.Outlined.Timeline)
        }
        Column(Modifier.weight(1f)) {
            Text(
                row.title.ifBlank { stringResource(Res.string.untitled_chat) },
                style = MaterialTheme.typography.titleMedium,
                color = Palette.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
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
        val centre = point(.62f, .42f)
        val r = size.height * .34f
        val disc = Brush.verticalGradient(listOf(Color(0xFFFFEDA5), gold), centre.y - r, centre.y + r)
        if (night) {
            val crescent = Path().apply {
                moveTo(centre.x, centre.y - r)
                cubicTo(centre.x - 1.42f * r, centre.y - r, centre.x - 1.3f * r, centre.y + 1.25f * r, centre.x, centre.y + r)
                cubicTo(centre.x + .6f * r, centre.y + .91f * r, centre.x + .96f * r, centre.y + .44f * r, centre.x + r, centre.y + .12f * r)
                cubicTo(centre.x + .29f * r, centre.y + .37f * r, centre.x - .35f * r, centre.y - .38f * r, centre.x, centre.y - r)
            }
            drawPath(crescent, disc)
        } else {
            drawCircle(disc, r, centre)
        }
        for ((x, y) in listOf(.15f to .34f, .78f to .14f, .91f to .55f)) {
            val p = point(x, y)
            drawOval(gold, p - Offset(1.dp.toPx(), 4.dp.toPx()), Size(2.dp.toPx(), 8.dp.toPx()))
            drawOval(gold, p - Offset(3.dp.toPx(), 1.dp.toPx()), Size(6.dp.toPx(), 2.dp.toPx()))
        }
        val cloud = Brush.verticalGradient(listOf(Color.White, Color(0xFF8BB7FE)), size.height * .39f, size.height * .95f)
        drawRoundRect(cloud, point(.12f, .62f), Size(size.width * .58f, size.height * .33f), CornerRadius(r))
        drawCircle(cloud, size.height * .225f, point(.39f, .63f))
        drawCircle(cloud, size.height * .17f, point(.57f, .74f))
    }
}

/** An illustration, never a downloaded thumbnail from the user's chat. */
@Composable
internal fun Horizon(modifier: Modifier, sky: Sky = LocalSky.current, preview: Boolean = false) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRect(Brush.verticalGradient(listOf(sky.top, sky.mid, Color(0xFFFFAC7F), sky.deep)))
        drawCircle(Color(0xFFFFEDB0), h * .105f, Offset(w * .78f, h * .52f))
        for (i in 0..2) {
            val ridge = Path().apply {
                moveTo(0f, h)
                lineTo(0f, h * .45f)
                quadraticTo(w * .44f, h * (.18f + i * .41f), w * .75f, h * (.69f + i * .11f))
                lineTo(w, h * (.4f + i * .14f))
                lineTo(w, h)
                close()
            }
            drawPath(ridge, lerp(sky.mid, Color(0xFF071831), .32f + i * .29f))
        }
        if (!preview) drawRect(
            Brush.horizontalGradient(
                0f to Color(0xFF0C1C37),
                .55f to Color(0xEF0C1C37),
                .82f to Color.Transparent,
                1f to Color(0x77061329),
            ),
        )
    }
}
