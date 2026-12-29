package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

@Composable
internal fun ChatAddSheet(
    onDismiss: () -> Unit,
    hasSecrets: Boolean,
    onSecret: (() -> Unit)?,
    actions: ChatHostActions,
    onLibrary: () -> Unit,
    onSkill: () -> Unit,
    modelName: String,
    onModel: () -> Unit,
) {
    fun choose(action: () -> Unit) {
        onDismiss()
        action()
    }
    GlassSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            if (!hasSecrets) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Source(Icons.Outlined.PhotoLibrary, stringResource(R.string.attach_photos)) { choose(actions.onPickPhotos) }
                    Source(Icons.Outlined.PhotoCamera, stringResource(R.string.attach_camera)) { choose(actions.onTakePhoto) }
                    Source(Icons.Outlined.AttachFile, stringResource(R.string.attach_files)) { choose(actions.onPickFiles) }
                }
            }
            if (onSecret != null) {
                SheetAction(Icons.Outlined.Lock, stringResource(R.string.secret_add)) { choose(onSecret) }
            }
            SheetAction(Icons.Outlined.FolderOpen, stringResource(R.string.library_title), stringResource(R.string.chat_view_library)) { choose(onLibrary) }
            SheetAction(Icons.Outlined.AutoAwesome, stringResource(R.string.chat_use_skill), stringResource(R.string.attach_skill_detail)) { choose(onSkill) }
            SheetAction(Icons.Outlined.Tune, stringResource(R.string.model_picker_title), modelName) { choose(onModel) }
            SheetAction(DudanIcons.Live, stringResource(R.string.chat_voice)) { choose(actions.onLive) }
        }
    }
}

@Composable
private fun RowScope.Source(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        Modifier.weight(1f)
            .pane(RoundedCornerShape(22.dp), Palette.Card)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 88.dp)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, null, tint = LocalAccent.current.soft, modifier = Modifier.size(24.dp))
        Text(label, color = Palette.TextPrimary, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun SheetAction(icon: ImageVector, title: String, detail: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, null, tint = Palette.Icon, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        }
    }
}
