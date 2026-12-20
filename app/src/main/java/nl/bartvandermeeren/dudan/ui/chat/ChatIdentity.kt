package nl.bartvandermeeren.dudan.ui.chat

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.ModelCatalog
import nl.bartvandermeeren.dudan.data.ModelChoice
import nl.bartvandermeeren.dudan.data.ReasoningEffort
import nl.bartvandermeeren.dudan.ui.theme.Palette

@Composable
internal fun ChatIdentity(
    title: String?, assistant: String, @DrawableRes avatar: Int, model: ModelChoice, catalog: ModelCatalog?,
) {
    val subject = title?.takeIf { it.isNotBlank() } ?: assistant
    val effort = (catalog?.supported(model) ?: model).effort
    val level = if (effort != null || catalog?.optionFor(model)?.efforts?.isNotEmpty() == true) {
        stringResource(R.string.reasoning_title) + " · " + effortLabel(effort)
    } else null
    Row(
        modifier = Modifier.semantics { if (level != null) stateDescription = level },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Image(painterResource(avatar), contentDescription = assistant.takeUnless { subject.equals(it, ignoreCase = true) },
            modifier = Modifier.size(32.dp))
        Text(subject, modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium,
            color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            if (effort != null) EffortGauge(effort)
            Icon(Icons.Rounded.KeyboardArrowDown, null, tint = Palette.TextTertiary.copy(alpha = .8f),
                modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun EffortGauge(effort: ReasoningEffort) {
    val color = Palette.TextTertiary
    Canvas(Modifier.size(15.dp)) {
        val width = size.minDimension
        val radius = width * .4f
        val pivot = Offset(center.x, width * .65f)
        val stroke = width * .105f
        drawArc(color, 160f, 220f, false, pivot - Offset(radius, radius), Size(radius * 2, radius * 2),
            style = Stroke(stroke, cap = StrokeCap.Round))
        // Keep Medium at twelve o’clock, even on models that offer only a subset of levels.
        val angle = Math.toRadians(when (effort) {
            ReasoningEffort.Off -> 160.0
            ReasoningEffort.Minimal -> 190.0
            ReasoningEffort.Low -> 225.0
            ReasoningEffort.Medium -> 270.0
            ReasoningEffort.High -> 310.0
            ReasoningEffort.ExtraHigh -> 340.0
            ReasoningEffort.Max -> 360.0
            ReasoningEffort.Ultra -> 380.0
        })
        val tip = pivot + Offset(cos(angle).toFloat(), sin(angle).toFloat()) * (radius * .72f)
        drawLine(color, pivot, tip, strokeWidth = stroke, cap = StrokeCap.Round)
        drawCircle(color, radius = stroke, center = pivot)
    }
}
