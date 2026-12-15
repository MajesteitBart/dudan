package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** Automatic sync stays quiet. A pull reveals the mark and keeps the ring moving until the data arrives. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RefreshList(
    loading: Boolean, onRefresh: () -> Unit, modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val state = rememberPullToRefreshState()
    var pulled by remember { mutableStateOf(false) }
    LaunchedEffect(loading) { if (!loading) pulled = false }
    PullToRefreshBox(
        isRefreshing = pulled && loading, state = state, modifier = modifier,
        onRefresh = { if (!loading) { pulled = true; onRefresh() } },
        indicator = {
            if (state.distanceFraction > 0f || pulled && loading) {
                Box(Modifier.align(Alignment.TopCenter).graphicsLayer {
                    translationY = (64.dp.toPx() * state.distanceFraction - size.height)
                    alpha = state.distanceFraction.coerceIn(0f, 1f)
                }.size(42.dp).background(Palette.Surface, CircleShape), contentAlignment = Alignment.Center) {
                    DudanMark(22.dp)
                    val ring = Modifier.size(36.dp)
                    if (loading) CircularProgressIndicator(ring, color = LocalAccent.current.soft, strokeWidth = 2.dp)
                    else CircularProgressIndicator(progress = { state.distanceFraction.coerceIn(0f, 1f) },
                        modifier = ring, color = LocalAccent.current.soft, strokeWidth = 2.dp)
                }
            }
        }, content = content,
    )
}
