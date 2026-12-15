package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.outlined
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalHarness
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/** Where the docs explain stock Hermes' 500 for the skill list and its one-line fix. */
private const val SKILLS_FIX_URL = "https://github.com/MajesteitBart/dudan/blob/main/docs/setup.md#skills"

@Composable
fun SkillsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val catalog by vm.skillCatalog.state.collectAsState()
    LaunchedEffect(Unit) { vm.skillCatalog.refresh() }
    var openSkill by rememberSaveable { mutableStateOf(vm.browseTargets.skill) }
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        vm.browseTargets.skill?.let {
            query = ""
            category = null
            openSkill = it
            vm.browseTargets.skill = null
        }
    }
    val focus = LocalFocusManager.current
    val listState = rememberLazyListState()
    val skills = catalog.skills
    val all = remember(skills) { skills.orEmpty().distinctBy { it.name }.sortedBy { it.name.lowercase() } }
    val groups = remember(all) { all.map { it.group }.distinct().sorted() }
    val filtered = remember(all, category, query) {
        all.filter { (category == null || category == it.group) && browseMatches(query, it.name, it.description, it.group) }
    }
    val index = filtered.indexOfFirst { it.name == openSkill }
    LaunchedEffect(query, category) { if (openSkill == null) listState.scrollToItem(0) }
    LaunchedEffect(index) {
        if (index >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.key == openSkill }) {
            listState.scrollToItem(index)
        }
    }
    val wide = LocalChatPanel.current != null
    val skill = filtered.getOrNull(if (wide) index.coerceAtLeast(0) else index)
    val showDetail = !wide && skill != null
    var file by rememberSaveable(skill?.name) { mutableStateOf(SKILL_MAIN) }
    var filesOpen by rememberSaveable(skill?.name) { mutableStateOf(false) }
    val back: () -> Unit = when {
        file != SKILL_MAIN && skill != null -> ({ file = SKILL_MAIN })
        showDetail -> ({ openSkill = null })
        else -> onBack
    }
    val directory: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize()) {
            BrowseSearch(query, stringResource(Res.string.skill_search)) { query = it; openSkill = null }
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    Row(
                        Modifier.clickable(role = Role.Button) { focus.clearFocus(); menu = true }
                            .heightIn(min = 48.dp).padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            category?.let(::categoryLabel) ?: stringResource(Res.string.skill_categories),
                            Modifier.weight(1f, fill = false),
                            color = LocalAccent.current.soft,
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Icon(Icons.Rounded.KeyboardArrowDown, null, tint = LocalAccent.current.soft)
                    }
                    GlassDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        (listOf<String?>(null) + groups).forEach { group ->
                            DropdownMenuItem(
                                text = { Text(group?.let(::categoryLabel) ?: stringResource(Res.string.skill_categories), color = Palette.TextPrimary) },
                                modifier = Modifier.semantics { selected = group == category },
                                onClick = { menu = false; category = group; openSkill = null },
                            )
                        }
                    }
                }
                Text(stringResource(Res.string.skill_count, filtered.size), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            }
            val active = if (wide) skill else null
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 6.dp),
                    state = listState,
                    contentPadding = PaddingValues(vertical = 6.dp),
                ) {
                    if (skills != null && catalog.error != null) item { BrowseFailure { vm.skillCatalog.refresh() } }
                    if (!wide && filtered.isEmpty()) item {
                        Text(
                            stringResource(if (all.isEmpty()) Res.string.skill_empty else Res.string.browse_empty),
                            Modifier.padding(18.dp),
                            color = Palette.TextSecondary,
                        )
                    }
                    items(filtered, key = { it.name }) { item ->
                        val current = active == item
                        val highlight = if (current) Modifier.pane(RoundedCornerShape(17.dp), LocalAccent.current.soft.copy(alpha = 0.14f)) else Modifier
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 6.dp).then(highlight).semantics { if (wide) selected = current }
                                .clickable(role = Role.Button) { focus.clearFocus(); openSkill = item.name }
                                .heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(item.name, style = MaterialTheme.typography.titleMedium, color = if (current) LocalAccent.current.soft else Palette.TextPrimary)
                                if (category == null) Text(categoryLabel(item.group), style = MaterialTheme.typography.labelMedium, color = LocalAccent.current.soft)
                                item.description?.takeIf { it.isNotBlank() }?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Palette.TextSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (!wide) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Palette.TextSecondary)
                        }
                    }
                }
                VerticalScrollbar(
                    rememberScrollbarAdapter(listState),
                    Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 6.dp, horizontal = 2.dp),
                )
            }
        }
    }
    ScreenFrame(
        stringResource(Res.string.skills),
        back,
        sidebar = directory,
        action = {
            if (skill != null && catalog.readsSkills) {
                PlainIconButton(
                    Icons.Outlined.FolderOpen,
                    stringResource(Res.string.skill_files),
                    { filesOpen = true },
                    size = 48.dp,
                )
            }
        },
    ) {
        when {
            skills == null && catalog.errorStatus == 500 && LocalHarness.current == Harness.Hermes -> HermesSkillsBug()
            skills == null && catalog.error != null -> BrowseFailure { vm.skillCatalog.refresh() }
            skills == null -> LoadingOrError(true, null) {}
            !wide && skill == null -> directory()
            skill == null -> Text(
                stringResource(if (all.isEmpty()) Res.string.skill_empty else Res.string.browse_empty),
                Modifier.padding(24.dp),
                color = Palette.TextSecondary,
            )
            else -> Column(Modifier.fillMaxSize()) {
                if (!wide) BrowsePager(index, filtered.size) { openSkill = filtered[it].name }
                key(skill.name) {
                    SkillDetails(
                        vm,
                        skill,
                        catalog.readsSkills,
                        catalog.readsSkillFiles,
                        file,
                        filesOpen,
                        onDismiss = { filesOpen = false },
                        onFile = { file = it; filesOpen = false },
                    )
                }
            }
        }
    }
}

private val SkillInfo.group get() = category?.takeIf { it.isNotBlank() } ?: "general"

internal fun categoryLabel(category: String) = category.replace('_', ' ').replace('-', ' ').replaceFirstChar { it.uppercase() }

/** Stock Hermes answers 500 for the skill list until upstream merges a one-line fix; docs/setup.md has it. */
@Composable
private fun HermesSkillsBug() {
    val uriHandler = LocalUriHandler.current
    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(stringResource(Res.string.skills_hermes_bug, LocalHarness.current.name), style = MaterialTheme.typography.bodyLarge, color = Palette.TextSecondary)
        PillButton(Icons.AutoMirrored.Outlined.OpenInNew, stringResource(Res.string.skills_hermes_bug_fix)) { uriHandler.openUri(SKILLS_FIX_URL) }
    }
}

/** An outlined pill with a line icon; [color] tints both, such as Palette.Danger for Delete. */
@Composable
internal fun PillButton(icon: ImageVector, label: String, color: Color = Palette.TextPrimary, onClick: () -> Unit) {
    Row(
        Modifier
            .outlined(CircleShape, outline = if (color == Palette.TextPrimary) Palette.Outline else color.copy(alpha = 0.5f))
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = if (color == Palette.TextPrimary) Palette.Icon else color, modifier = Modifier.size(18.dp))
        Text(label, style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp), color = color)
    }
}

@Composable
internal fun LoadingOrError(loading: Boolean, error: String?, content: @Composable () -> Unit) {
    when {
        error != null -> Text(error, color = Palette.TextSecondary, modifier = Modifier.padding(24.dp))
        loading -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(strokeWidth = 2.dp, color = Palette.TextSecondary, modifier = Modifier.size(28.dp))
        }
        else -> content()
    }
}
