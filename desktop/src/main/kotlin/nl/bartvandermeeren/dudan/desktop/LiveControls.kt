package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit
import java.util.Base64
import java.util.Locale
import nl.bartvandermeeren.dudan.desktop.live.ConversationState
import nl.bartvandermeeren.dudan.desktop.live.LiveApproval
import nl.bartvandermeeren.dudan.desktop.live.LiveClarkNotification
import nl.bartvandermeeren.dudan.desktop.live.LiveClarkNotificationKind
import nl.bartvandermeeren.dudan.desktop.live.LiveConversation
import nl.bartvandermeeren.dudan.desktop.live.RecalledFrame
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.GlassDefaults
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.theme.Sky
import org.jetbrains.skia.Image as SkiaImage

private val FloatingMargin = 14.dp
private val FloatingCardShape = RoundedCornerShape(16.dp)
private const val MAX_VISIBLE_CLARK_CARDS = 3

internal fun liveText(en: String, nl: String) = if (Locale.getDefault().language == "nl") nl else en

internal fun ConversationState.Notice.message() = when (this) {
    ConversationState.Notice.Funding -> liveText(
        "Check your OpenAI API key in Dudan Live settings.",
        "Controleer je OpenAI API-sleutel in de Dudan Live-instellingen.",
    )
    ConversationState.Notice.Connection -> liveText(
        "Check your microphone, OpenAI key, and internet connection, then try again.",
        "Controleer je microfoon, OpenAI-sleutel en internetverbinding en probeer het opnieuw.",
    )
    ConversationState.Notice.Protected -> liveText(
        "No screen image available. Check that Windows is unlocked and the active window allows capture.",
        "Geen schermbeeld beschikbaar. Controleer of Windows ontgrendeld is en het actieve venster opnames toestaat.",
    )
    ConversationState.Notice.ShareFirst -> liveText(
        "Allow screen control to let Dudan operate Windows.",
        "Sta schermbesturing toe om Dudan Windows te laten bedienen.",
    )
    ConversationState.Notice.Handoff -> liveText(
        "Address Clark directly and say which task you mean.",
        "Spreek Clark rechtstreeks aan en noem de taak.",
    )
    ConversationState.Notice.Routing -> liveText(
        "Dudan couldn't process your request. Try again or check your Live settings.",
        "Dudan kon je verzoek niet verwerken. Probeer het opnieuw of controleer je Live-instellingen.",
    )
}

internal fun ConversationState.sessionStatus() = when {
    !connected -> liveText("Connecting…", "Verbinden…")
    paused -> liveText("Microphone paused", "Microfoon gepauzeerd")
    sharing -> liveText("Listening · screen control on", "Luistert · schermbediening aan")
    else -> liveText("Listening · screen private", "Luistert · scherm privé")
}

internal data class LiveFloatingVisibility(
    val showClarkNotifications: Boolean,
    val showAnswerOrNotice: Boolean,
    val showApproval: Boolean,
    val showRecallPreview: Boolean,
) {
    val anyVisible: Boolean
        get() = showClarkNotifications || showAnswerOrNotice || showApproval || showRecallPreview
}

internal fun resolveLiveFloatingVisibility(
    session: ConversationState,
    pendingApproval: LiveApproval?,
    dismissedReply: String? = null,
): LiveFloatingVisibility = LiveFloatingVisibility(
    showClarkNotifications = session.clarkNotifications.isNotEmpty(),
    showAnswerOrNotice = session.notice != null || (session.reply.isNotBlank() && session.reply != dismissedReply),
    showApproval = pendingApproval != null,
    showRecallPreview = session.preview != null,
)

/**
 * Discreet, frameless floating glass surfaces for Dudan Live.
 * Normal listening and acting stay entirely on the native Rust top pill — no persistent session bar
 * window ever pops up. Only transient cards appear when needed:
 * 1. Clark notifications (top-right)
 * 2. Brief Dudan answer / notice card (top-center below the native pill)
 * 3. Compact sensitive-action approval card (center)
 * 4. Earlier-screen recall preview (center)
 */
@Composable
internal fun ApplicationScope.LiveControlWindows(
    vm: MainViewModel,
    onOpenClarkThread: (String) -> Unit = vm::openLiveClarkThread,
) {
    val live = vm.live
    val settings by vm.settings.collectAsState()
    val prefs by vm.prefs.collectAsState()
    val scale = prefs.textScale.coerceAtLeast(1f)
    val session by live.conversation.state.collectAsState()
    val pending by live.approval.collectAsState()

    var dismissedReply by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(session.reply) {
        if (session.reply != dismissedReply) dismissedReply = null
    }

    val visibility = resolveLiveFloatingVisibility(session, pending, dismissedReply)

    @Composable
    fun FloatingWindow(
        title: String,
        size: DpSize,
        position: WindowPosition,
        onCloseRequest: () -> Unit,
        content: @Composable () -> Unit,
    ) {
        Window(
            onCloseRequest = onCloseRequest,
            title = title,
            state = rememberWindowState(position = position, size = size),
            undecorated = true,
            transparent = true,
            resizable = false,
            alwaysOnTop = true,
            focusable = false,
        ) {
            ExcludeLiveWindow(window)
            DudanTheme(
                settings.reduceTransparency,
                Accent.from(settings.accent),
                Sky.from(settings.sky),
                prefs.textScale,
                settings.harness,
                settings.themeMode,
            ) {
                Box(Modifier.fillMaxSize().padding(FloatingMargin)) {
                    content()
                }
            }
        }
    }

    // 1. Discreet Clark Notification Stack (top-right, max 3 cards)
    if (visibility.showClarkNotifications) {
        val visible = session.clarkNotifications.takeLast(MAX_VISIBLE_CLARK_CARDS).reversed()
        val stackHeight = (visible.size * 102 + (visible.size - 1).coerceAtLeast(0) * 8 + 8).dp * scale
        val size = DpSize(368.dp * scale + FloatingMargin * 2, stackHeight + FloatingMargin * 2)
        key(visible.size, scale) {
            FloatingWindow(
                title = "Clark",
                size = size,
                position = topRightPosition(size),
                onCloseRequest = { visible.forEach { live.dismissClarkNotification(it.id) } },
            ) {
                ClarkNotificationStack(
                    notifications = visible,
                    onOpen = { notification ->
                        live.dismissClarkNotification(notification.id)
                        onOpenClarkThread(notification.sessionId)
                    },
                    onDismiss = { notification -> live.dismissClarkNotification(notification.id) },
                )
            }
        }
    }

    // 2. Discreet Answer / Notice Card (top-center below native pill)
    if (visibility.showAnswerOrNotice) {
        val hasAction = session.notice == ConversationState.Notice.ShareFirst
        val isLongReply = session.reply.length > 140
        val cardWidth = (420.dp * scale).coerceAtMost(480.dp)
        val cardHeight = when {
            isLongReply -> 220.dp * scale
            hasAction -> 168.dp * scale
            else -> 136.dp * scale
        }
        val size = DpSize(cardWidth + FloatingMargin * 2, cardHeight + FloatingMargin * 2)
        val dismissCard = {
            if (session.reply.isNotBlank()) {
                dismissedReply = session.reply
                live.conversation.reply("")
            }
            if (session.notice != null) {
                live.conversation.dismissNotice()
            }
        }
        key(hasAction, isLongReply, scale) {
            FloatingWindow(
                title = "Dudan",
                size = size,
                position = topCenterBelowPillPosition(size),
                onCloseRequest = dismissCard,
            ) {
                LiveAnswerNoticeCard(
                    notice = session.notice,
                    reply = session.reply.takeUnless { it == dismissedReply }.orEmpty(),
                    connected = session.connected,
                    onShareScreen = { live.conversation.share() },
                    onDismiss = dismissCard,
                )
            }
        }
    }

    // 3. Compact Frameless Approval Card (only for genuinely sensitive actions)
    pending?.let { request ->
        key(request.id) {
            val size = DpSize(520.dp * scale + FloatingMargin * 2, 420.dp * scale + FloatingMargin * 2)
            FloatingWindow(
                title = "Dudan Live",
                size = size,
                position = WindowPosition(Alignment.Center),
                onCloseRequest = { live.respond(request.id, false) },
            ) {
                ApprovalContent(request) { allow -> live.respond(request.id, allow) }
            }
        }
    }

    // 4. Compact Frameless Recall Preview (only when user asks to look back)
    session.preview?.let { frame ->
        key(frame.capturedMs) {
            val size = DpSize(560.dp * scale + FloatingMargin * 2, 400.dp * scale + FloatingMargin * 2)
            FloatingWindow(
                title = liveText("Earlier screen", "Eerder scherm"),
                size = size,
                position = WindowPosition(Alignment.Center),
                onCloseRequest = live.conversation::dismissPreview,
            ) {
                WindowPreview(frame, session.sharing, live.conversation)
            }
        }
    }
}

@Composable
internal fun LiveFloatingCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .shadow(18.dp, FloatingCardShape)
            .clip(FloatingCardShape)
            .background(Palette.MenuSolid)
            .border(GlassDefaults.Border, FloatingCardShape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

@Composable
internal fun ClarkNotificationStack(
    notifications: List<LiveClarkNotification>,
    onOpen: (LiveClarkNotification) -> Unit,
    onDismiss: (LiveClarkNotification) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        notifications.take(MAX_VISIBLE_CLARK_CARDS).forEach { notification ->
            key(notification.id) {
                ClarkNotificationCard(
                    notification = notification,
                    onOpen = { onOpen(notification) },
                    onDismiss = { onDismiss(notification) },
                )
            }
        }
    }
}

@Composable
internal fun ClarkNotificationCard(
    notification: LiveClarkNotification,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = LocalAccent.current
    val statusDotColor = when (notification.kind) {
        LiveClarkNotificationKind.Accepted -> accent.soft
        LiveClarkNotificationKind.Reply -> Palette.Success
        LiveClarkNotificationKind.ApprovalNeeded -> Palette.SparkAmber
        LiveClarkNotificationKind.Paused -> Palette.TextTertiary
        LiveClarkNotificationKind.Error -> Palette.Danger
    }
    val statusTextColor = when (notification.kind) {
        LiveClarkNotificationKind.ApprovalNeeded -> Palette.SparkAmber
        LiveClarkNotificationKind.Error -> Palette.Danger
        else -> Palette.TextSecondary
    }
    val statusLabel = clarkNotificationKindLabel(notification.kind)

    Column(
        modifier
            .fillMaxWidth()
            .shadow(16.dp, FloatingCardShape)
            .clip(FloatingCardShape)
            .background(Palette.MenuSolid)
            .border(GlassDefaults.Border, FloatingCardShape)
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(statusDotColor))
            Text(
                "Clark · $statusLabel",
                style = MaterialTheme.typography.labelMedium,
                color = statusTextColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = liveText("Dismiss", "Sluiten"),
                    tint = Palette.TextSecondary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Text(
            notification.title,
            style = MaterialTheme.typography.titleSmall,
            color = Palette.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (notification.previewText.isNotBlank()) {
            Text(
                notification.previewText,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

internal fun clarkNotificationKindLabel(kind: LiveClarkNotificationKind): String = when (kind) {
    LiveClarkNotificationKind.Accepted -> liveText("Accepted", "Aangenomen")
    LiveClarkNotificationKind.Reply -> liveText("Reply", "Antwoord")
    LiveClarkNotificationKind.ApprovalNeeded -> liveText("Approval needed", "Goedkeuring nodig")
    LiveClarkNotificationKind.Paused -> liveText("Paused", "Gepauzeerd")
    LiveClarkNotificationKind.Error -> liveText("Needs check", "Controleer chat")
}

@Composable
internal fun LiveAnswerNoticeCard(
    notice: ConversationState.Notice?,
    reply: String,
    connected: Boolean,
    onShareScreen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isNoticeOnly = notice != null && reply.isBlank()
    val dotColor = if (notice != null) Palette.SparkAmber else LocalAccent.current.soft
    val headerLabel = if (isNoticeOnly) liveText("Dudan Live", "Dudan Live") else "Dudan"
    val bodyScroll = rememberScrollState()

    LiveFloatingCard(modifier.widthIn(max = 420.dp).fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
            Text(
                headerLabel,
                style = MaterialTheme.typography.labelMedium,
                color = Palette.TextSecondary,
                modifier = Modifier.weight(1f),
            )
        }
        Box(Modifier.fillMaxWidth().weight(1f, fill = false)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(end = if (bodyScroll.maxValue > 0) 10.dp else 0.dp)
                    .verticalScroll(bodyScroll),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (notice != null) {
                    Text(
                        notice.message(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.TextPrimary,
                    )
                }
                if (reply.isNotBlank()) {
                    Text(
                        reply,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.TextPrimary,
                    )
                }
            }
            if (bodyScroll.maxValue > 0) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(bodyScroll),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                )
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss) {
                Text(liveText("Close", "Sluiten"), color = Palette.TextSecondary)
            }
            if (notice == ConversationState.Notice.ShareFirst) {
                Button(enabled = connected, onClick = onShareScreen) {
                    Text(liveText("Share screen", "Scherm delen"))
                }
            }
        }
    }
}

@Composable
internal fun WindowPreview(
    frame: RecalledFrame,
    sharing: Boolean,
    conversation: LiveConversation,
) = WindowPreview(
    frame = frame,
    sharing = sharing,
    onDismiss = conversation::dismissPreview,
    onAsk = conversation::sendPreview,
)

@Composable
internal fun WindowPreview(
    frame: RecalledFrame,
    sharing: Boolean,
    onDismiss: () -> Unit,
    onAsk: (RecalledFrame) -> Unit,
    modifier: Modifier = Modifier,
) {
    LiveFloatingCard(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                liveText("Earlier screen", "Eerder scherm"),
                style = MaterialTheme.typography.titleSmall,
                color = Palette.TextPrimary,
                modifier = Modifier.weight(1f),
            )
        }
        val bitmap = remember(frame) { SkiaImage.makeFromEncoded(frame.jpeg).toComposeImageBitmap() }
        val previewShape = RoundedCornerShape(10.dp)
        Image(
            bitmap,
            contentDescription = liveText("Earlier screen capture", "Eerder schermbeeld"),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(previewShape)
                .background(Palette.Code)
                .border(1.dp, Palette.Hairline, previewShape),
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss) {
                Text(liveText("Close", "Sluiten"), color = Palette.TextSecondary)
            }
            Button(enabled = sharing, onClick = { onAsk(frame) }) {
                Text(liveText("Ask about this screen", "Vraag over dit scherm"))
            }
        }
    }
}

@Composable
internal fun ApprovalContent(
    request: LiveApproval,
    modifier: Modifier = Modifier,
    answer: (Boolean) -> Unit,
) {
    val detailScroll = rememberScrollState()
    val decoded = remember(request.id) {
        request.frame?.let {
            runCatching { SkiaImage.makeFromEncoded(Base64.getDecoder().decode(it.jpegB64)).toComposeImageBitmap() }.getOrNull()
        }
    }
    LiveFloatingCard(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = Palette.SparkAmber,
                modifier = Modifier.size(20.dp),
            )
            Text(
                liveText("Confirm sensitive action", "Bevestig gevoelige actie"),
                style = MaterialTheme.typography.titleMedium,
                color = Palette.TextPrimary,
                modifier = Modifier.weight(1f),
            )
        }
        if (decoded != null) {
            val previewShape = RoundedCornerShape(10.dp)
            Image(
                decoded,
                contentDescription = liveText("Target screen preview", "Voorbeeld van doelscherm"),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(previewShape)
                    .background(Palette.Code)
                    .border(1.dp, Palette.Hairline, previewShape)
                    .drawWithContent {
                        drawContent()
                        request.target?.let { (x, y) ->
                            val scale = minOf(size.width / decoded.width, size.height / decoded.height)
                            val center = Offset(
                                size.width / 2 + (x - decoded.width / 2f) * scale,
                                size.height / 2 + (y - decoded.height / 2f) * scale,
                            )
                            drawCircle(Color.White, 12.dp.toPx(), center, style = Stroke(5.dp.toPx()))
                            drawCircle(Color.Red, 12.dp.toPx(), center, style = Stroke(2.dp.toPx()))
                        }
                    },
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 88.dp)
                .verticalScroll(detailScroll),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                request.detail,
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.TextPrimary,
            )
            if (request.recipientOrContent.isNotBlank()) {
                Text(
                    request.recipientOrContent,
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextSecondary,
                )
            }
            Text(
                liveText(
                    "Only runs once on this screen. Changes cannot be undone automatically.",
                    "Wordt eenmalig op dit scherm uitgevoerd. Wijzigingen kunnen niet automatisch ongedaan worden gemaakt.",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextTertiary,
            )
        }
        Text(
            liveText("Say “Approve ${request.code}”", "Zeg “Bevestig ${request.code}”"),
            style = MaterialTheme.typography.labelMedium,
            color = LocalAccent.current.soft,
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { answer(false) }) {
                Text(liveText("Cancel", "Annuleren"), color = Palette.TextSecondary)
            }
            Button(onClick = { answer(true) }, enabled = decoded != null) {
                Text(liveText("Allow once", "Een keer toestaan"))
            }
        }
    }
}

private fun primaryWorkArea(): Rectangle {
    val config = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
    val insets = Toolkit.getDefaultToolkit().getScreenInsets(config)
    return Rectangle(config.bounds).apply {
        x += insets.left
        y += insets.top
        width -= insets.left + insets.right
        height -= insets.top + insets.bottom
    }
}

private fun topRightPosition(size: DpSize): WindowPosition {
    val area = primaryWorkArea()
    val w = size.width.value.toInt()
    val h = size.height.value.toInt()
    val x = (area.x + area.width - w - 12).coerceIn(area.x, (area.x + area.width - w).coerceAtLeast(area.x))
    val y = (area.y + 12).coerceIn(area.y, (area.y + area.height - h).coerceAtLeast(area.y))
    return WindowPosition(x.dp, y.dp)
}

private fun topCenterBelowPillPosition(size: DpSize): WindowPosition {
    val area = primaryWorkArea()
    val w = size.width.value.toInt()
    val h = size.height.value.toInt()
    val x = (area.x + (area.width - w) / 2).coerceIn(area.x, (area.x + area.width - w).coerceAtLeast(area.x))
    val y = (area.y + 72).coerceIn(area.y, (area.y + area.height - h).coerceAtLeast(area.y))
    return WindowPosition(x.dp, y.dp)
}

// Keep the transcript and approval code out of subsequent screen captures on supported Windows versions.
private interface CaptureAffinity : StdCallLibrary {
    fun SetWindowDisplayAffinity(hwnd: Pointer, affinity: Int): Boolean
}

@Composable
private fun ExcludeLiveWindow(window: java.awt.Window) {
    LaunchedEffect(window) {
        runCatching {
            Native.load("user32", CaptureAffinity::class.java)
                .SetWindowDisplayAffinity(Native.getWindowPointer(window), 0x11)
        }
    }
}
