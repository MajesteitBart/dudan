package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Image as Photo
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.GraphicsEnvironment
import java.awt.Insets
import java.awt.MouseInfo
import java.awt.Rectangle
import java.awt.Toolkit
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.desktop.live.HelperMonitor
import nl.bartvandermeeren.dudan.desktop.live.ResearchCard
import nl.bartvandermeeren.dudan.desktop.live.ResearchPanel
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.openui.openExternalUrl
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

internal fun researchWindowBounds(scale: Float, monitor: HelperMonitor?): Rectangle {
    val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val device = if (monitor == null) MouseInfo.getPointerInfo()?.device else env.screenDevices.firstOrNull {
        val origin = it.defaultConfiguration.bounds
        origin.x == monitor.x && origin.y == monitor.y
    }
    val config = (device ?: env.defaultScreenDevice).defaultConfiguration
    return researchWindowBounds(scale, config.bounds, Toolkit.getDefaultToolkit().getScreenInsets(config))
}

// Reserve the full AgentBarWindow peer, including the expanded approval controls.
internal fun researchWindowBounds(scale: Float, screen: Rectangle, insets: Insets): Rectangle {
    val margin = (2 * FloatingMargin.value).roundToInt()
    val width = minOf((480 * scale).roundToInt() + margin, screen.width - insets.left - insets.right)
    val left = screen.width - insets.right - width
    val below = left < screen.width / 2 + (232 * scale).roundToInt()
    val top = insets.top + if (below) (260 * scale).roundToInt() else 0
    val available = (screen.height - top - insets.bottom).coerceAtLeast(1)
    val height = maxOf((560 * scale).roundToInt() + margin, (.74f * available).roundToInt())
    return Rectangle(screen.x + left, screen.y + top, width, minOf(height, available))
}

@Composable
internal fun LiveResearchPanel(
    panel: ResearchPanel,
    loadImage: suspend (String) -> ByteArray?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onOpen: (String) -> Unit = ::openExternalUrl,
) {
    val images = remember { ResearchImages() }
    // A short list hugs its contents. Only the Compose surface changes size, never the native window.
    LiveFloatingCard(modifier.fillMaxWidth().wrapContentHeight(Alignment.Top)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val mode = when {
                panel.paused -> BarMode.Paused
                panel.busy -> BarMode.Thinking
                panel.items.isEmpty() -> BarMode.Question
                else -> BarMode.Message
            }
            AgentFace(mode, Modifier.size(38.dp))
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (panel.pageUrl.isNotBlank()) {
                        ResearchLink(panel.source) { onOpen(panel.pageUrl) }
                    } else {
                        Text(panel.source, style = MaterialTheme.typography.labelMedium, color = Palette.TextSecondary)
                    }
                    val status = when {
                        panel.paused -> liveText("Paused", "Gepauzeerd")
                        panel.busy && panel.items.isNotEmpty() -> liveText("Updating…", "Bijwerken…")
                        panel.items.size == 1 -> liveText("1 result", "1 resultaat")
                        panel.items.isNotEmpty() -> liveText("${panel.items.size} results", "${panel.items.size} resultaten")
                        else -> ""
                    }
                    if (status.isNotEmpty()) {
                        Text("  ·  $status", style = MaterialTheme.typography.labelMedium,
                            color = Palette.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Text(panel.title, style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            PlainIconButton(Icons.Rounded.Close, liveText("Close", "Sluiten"), onDismiss,
                size = 38.dp, iconSize = 21.dp, tint = Palette.TextSecondary)
        }
        if (panel.message.isNotBlank() || (panel.items.isEmpty() && !panel.paused)) {
            Text(panel.message.ifBlank {
                if (panel.busy) liveText("Searching…", "Zoeken…") else liveText("No matches", "Geen resultaten")
            }, Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                color = Palette.TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
        if (panel.items.isNotEmpty()) key(panel.source, panel.title) {
            val list = rememberLazyListState()
            Box(Modifier.weight(1f, fill = false)) {
                LazyColumn(Modifier.fillMaxWidth().padding(end = 8.dp), state = list) {
                    items(panel.items, key = { it.url }) { card ->
                        ResearchRow(card, panel.source == "YouTube", images, loadImage, onOpen)
                    }
                }
                Box(Modifier.matchParentSize()) {
                    VerticalScrollbar(
                        rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                        style = LocalScrollbarStyle.current.copy(
                            thickness = 6.dp, unhoverColor = Palette.Outline, hoverColor = Palette.TextSecondary,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun ResearchLink(label: String, onClick: () -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick).heightIn(min = 26.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = LocalAccent.current.soft, style = MaterialTheme.typography.labelMedium)
        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(14.dp), tint = LocalAccent.current.soft)
    }
}

@Composable
private fun ResearchRow(
    card: ResearchCard,
    video: Boolean,
    images: ResearchImages,
    loadImage: suspend (String) -> ByteArray?,
    onOpen: (String) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .clickable(onClickLabel = liveText("Open result", "Resultaat openen")) { onOpen(card.url) }
            .padding(horizontal = 6.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (card.imageUrl.isNotBlank()) key(card.imageUrl) {
            val image by produceState(images[card.imageUrl]) {
                if (value == null) {
                    value = images.load(card.imageUrl, loadImage)
                }
            }
            Column(Modifier.fillMaxWidth(.32f), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth().aspectRatio(if (video) 16f / 9 else 4f / 3)
                    .clip(RoundedCornerShape(10.dp)).background(Palette.Code), contentAlignment = Alignment.Center) {
                    val bitmap = image
                    if (bitmap != null) {
                        Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    } else {
                        Icon(if (video) Icons.Rounded.PlayArrow else Icons.Rounded.Photo, null, tint = Palette.TextTertiary)
                    }
                }
                if (card.creditUrl.isNotBlank()) {
                    ResearchLink(liveText("Photo credit", "Fotobron")) { onOpen(card.creditUrl) }
                }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(card.title, style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (card.years.isNotBlank()) {
                Text(card.years, style = MaterialTheme.typography.labelLarge, color = LocalAccent.current.soft)
            }
            if (card.engines.isNotEmpty()) {
                Text(liveText("Engines", "Motoren") + "  " + card.engines.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextPrimary)
            }
            if (card.description.isNotBlank()) {
                Text(card.description, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            }
        }
    }
}

// One small cache per open panel. Restrict fetching to the controller's validated image loader.
private class ResearchImages : LinkedHashMap<String, ImageBitmap>(32, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > 24

    suspend fun load(url: String, loadImage: suspend (String) -> ByteArray?): ImageBitmap? {
        val bitmap = try {
            withContext(Dispatchers.IO) { loadImage(url)?.let { ImageCodec.decodeFrame(it, 480) } }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (bitmap != null) put(url, bitmap)
        return bitmap
    }
}
