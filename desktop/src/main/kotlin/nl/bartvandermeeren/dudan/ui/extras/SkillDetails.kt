package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import nl.bartvandermeeren.dudan.data.SkillDetail
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.CtaButton
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.components.SheetChoice
import nl.bartvandermeeren.dudan.ui.theme.GoogleSansCode
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

internal const val SKILL_MAIN = "SKILL.md"

internal data class SkillEntry(val path: String, val folder: Boolean)

/** Keep paths relative and unmodified. Only leaves advertised by the server can be requested. */
internal fun skillEntries(paths: List<String>, directory: String): List<SkillEntry> {
    val prefix = if (directory.isEmpty()) "" else "$directory/"
    return (paths + SKILL_MAIN).asSequence()
        .filter { it.startsWith(prefix) && '\\' !in it && it.split('/').none { part -> part.isBlank() || part == "." || part == ".." } }
        .map {
            val rest = it.removePrefix(prefix)
            SkillEntry(prefix + rest.substringBefore('/'), '/' in rest)
        }
        .distinct()
        .sortedWith(compareBy<SkillEntry> { it.path != SKILL_MAIN }.thenByDescending { it.folder }.thenBy { it.path.lowercase() })
        .toList()
}

@Composable
internal fun SkillDetails(
    vm: MainViewModel,
    skill: SkillInfo,
    readable: Boolean,
    readsFiles: Boolean,
    file: String,
    filesOpen: Boolean,
    onDismiss: () -> Unit,
    onFile: (String) -> Unit,
) {
    var detail by remember(readable) { mutableStateOf<SkillDetail?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(readable, retry) {
        failed = false
        if (!readable) return@LaunchedEffect
        try {
            detail = vm.api.skill(skill.name)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val loaded = detail
    // Keep the reading position while following a reference or resizing the window.
    val mainScroll = rememberScrollState()
    if (filesOpen) {
        GlassSheet(onDismiss) {
            when {
                failed -> BrowseFailure(Res.string.skill_detail_failed) { retry++ }
                loaded == null -> LoadingOrError(true, null) {}
                else -> SkillFolder(loaded, file, readsFiles, onFile)
            }
        }
    }
    if (file != SKILL_MAIN && loaded != null) {
        key(file) { LinkedDocument(vm, skill.name, file, readsFiles && file in loaded.files) }
        return
    }
    val summaryScroll = rememberScrollState()
    SkillDocument(if (loaded == null) summaryScroll else mainScroll) {
        Text(skill.name, style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
        (loaded?.description ?: skill.description)?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary)
        }
        (loaded?.category ?: skill.category)?.takeIf { it.isNotBlank() }?.let {
            Text(categoryLabel(it), style = MaterialTheme.typography.labelMedium, color = LocalAccent.current.soft)
        }
        loaded?.path?.let { FilePath(it) }
        CtaButton(stringResource(Res.string.skill_use), onClick = { vm.useSkill(skill) })
        when {
            !readable || loaded?.body?.isBlank() == true -> Text(stringResource(Res.string.skill_summary_only), color = Palette.TextSecondary)
            failed -> BrowseFailure(Res.string.skill_detail_failed) { retry++ }
            loaded == null -> LoadingOrError(true, null) {}
            else -> SelectionContainer { Markdown(loaded.body.trim(), style = MaterialTheme.typography.bodyLarge) }
        }
    }
}

@Composable
private fun FilePath(path: String) {
    Text(path, style = MaterialTheme.typography.bodySmall.copy(fontFamily = GoogleSansCode), color = Palette.TextSecondary)
}

@Composable
private fun LinkedDocument(vm: MainViewModel, name: String, path: String, readable: Boolean) {
    var text by remember(readable) { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(readable, retry) {
        failed = false
        if (!readable) return@LaunchedEffect
        try {
            text = vm.api.skillFile(name, path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val body = text
    val fileScroll = rememberScrollState()
    val loadingScroll = rememberScrollState()
    SkillDocument(if (body == null) loadingScroll else fileScroll) {
        FilePath("$name/$path")
        when {
            !readable -> Text(stringResource(Res.string.skill_files_limited), color = Palette.TextSecondary)
            failed -> BrowseFailure(Res.string.skill_file_unavailable) { retry++ }
            body == null -> LoadingOrError(true, null) {}
            body.isEmpty() -> Text(stringResource(Res.string.skill_file_empty), color = Palette.TextSecondary)
            else -> SelectionContainer {
                if (path.endsWith(".md", ignoreCase = true)) Markdown(body)
                else Text(body, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = GoogleSansCode), color = Palette.TextPrimary)
            }
        }
    }
}

@Composable
private fun ColumnScope.SkillFolder(detail: SkillDetail, file: String, readable: Boolean, onFile: (String) -> Unit) {
    var directory by rememberSaveable { mutableStateOf(file.substringBeforeLast('/', "")) }
    val entries = remember(detail.files, directory) { skillEntries(detail.files, directory) }
    val root = directory.isEmpty()
    Row(
        Modifier.fillMaxWidth().clickable(enabled = !root, role = Role.Button) {
            directory = directory.substringBeforeLast('/', "")
        }.heightIn(min = 48.dp).padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!root) Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(Res.string.action_back), tint = Palette.Icon)
        Text(
            if (root) detail.name else directory,
            Modifier.padding(horizontal = 8.dp),
            style = MaterialTheme.typography.titleMedium,
            color = Palette.TextPrimary,
        )
    }
    if (!readable && detail.files.isNotEmpty()) {
        Text(
            stringResource(Res.string.skill_files_limited),
            Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.TextSecondary,
        )
    }
    key(directory) {
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(entries, key = { (if (it.folder) "/" else "") + it.path }) { entry ->
                val label = entry.path.substringAfterLast('/')
                if (entry.folder) {
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { directory = entry.path }
                            .heightIn(min = 52.dp).padding(horizontal = 24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Outlined.FolderOpen, null, tint = LocalAccent.current.soft)
                        Text(label, Modifier.padding(start = 12.dp), color = Palette.TextPrimary)
                    }
                } else {
                    SheetChoice(label, null, entry.path == file, onClick = { onFile(entry.path) })
                }
            }
        }
    }
}
