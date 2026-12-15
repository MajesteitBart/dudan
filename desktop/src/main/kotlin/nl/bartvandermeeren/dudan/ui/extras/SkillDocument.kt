package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/** A markdown block may span dozens of viewports. Measure progress in pixels, not list indices. */
@Composable
internal fun SkillDocument(scroll: ScrollState, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
        if (scroll.maxValue in 1 until Int.MAX_VALUE) {
            SkillThumb(scroll, Modifier.align(Alignment.CenterEnd))
        }
    }
}

@Composable
private fun SkillThumb(scroll: ScrollState, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val accent = LocalAccent.current.soft
    val label = stringResource(Res.string.skill_scroll)
    BoxWithConstraints(modifier.fillMaxHeight()) {
        val height = 56.dp
        val travel = constraints.maxHeight - with(LocalDensity.current) { height.roundToPx() }
        if (travel <= 0) return@BoxWithConstraints
        var dragging by remember { mutableStateOf(false) }
        var target by remember { mutableFloatStateOf(0f) }
        val progress = scroll.value.toFloat() / scroll.maxValue.coerceAtLeast(1)
        val drag = rememberDraggableState { delta ->
            target = (target + delta / travel).coerceIn(0f, 1f)
            val position = (target * scroll.maxValue).roundToInt()
            scope.launch { scroll.scrollTo(position) }
        }
        Row(
            Modifier.offset { IntOffset(0, (progress * travel).roundToInt()) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (dragging) {
                Text(
                    "${(progress * 100).roundToInt()}%",
                    color = Palette.TextPrimary,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.background(Palette.SheetSolid, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
            Box(
                Modifier.size(48.dp, height)
                    .semantics {
                        contentDescription = label
                        progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                        setProgress { value ->
                            scope.launch { scroll.scrollTo((value.coerceIn(0f, 1f) * scroll.maxValue).roundToInt()) }
                            true
                        }
                    }
                    .draggable(
                        drag,
                        Orientation.Vertical,
                        startDragImmediately = true,
                        onDragStarted = { target = progress; dragging = true },
                        onDragStopped = { dragging = false },
                    )
                    .padding(end = 7.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Box(
                    Modifier.width(if (dragging) 9.dp else 6.dp).fillMaxHeight()
                        .background(accent.copy(alpha = if (dragging) 1f else 0.72f), CircleShape),
                )
            }
        }
    }
}
