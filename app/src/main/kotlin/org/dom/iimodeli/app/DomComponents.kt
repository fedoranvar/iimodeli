package org.dom.iimodeli.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import org.dom.design.tokens.DomTokens.Size
import org.dom.design.tokens.DomTokens.Space

@Composable
internal fun DomList(
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = state,
        contentPadding = PaddingValues(horizontal = Space.step4, vertical = Space.step3),
        verticalArrangement = Arrangement.spacedBy(Space.step3),
        content = content,
    )
}

@Composable
internal fun Section(
    title: String,
    panel: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (panel) {
        Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.medium) {
            SectionContent(title, Modifier.padding(Space.step3), content)
        }
    } else {
        SectionContent(title, Modifier.padding(vertical = Space.step1), content)
    }
}

@Composable
private fun SectionContent(
    title: String,
    modifier: Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.step2)) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        content()
    }
}

@Composable
internal fun ModelRow(
    title: String,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column {
        val interaction = if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick)
        Column(
            Modifier.fillMaxWidth().then(interaction).padding(vertical = Space.step2),
            verticalArrangement = Arrangement.spacedBy(Space.step1),
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            content()
        }
        HorizontalDivider()
    }
}

@Composable
internal fun Actions(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.step2), content = content)
}

@Composable
internal fun PrimaryAction(
    onClick: () -> Unit,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        colors =
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
        content = content,
    )
}

@Composable
internal fun SecondaryAction(
    onClick: () -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(onClick = onClick, shape = MaterialTheme.shapes.small, content = content)
}

@Composable
internal fun Choice(
    label: String,
    values: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        SecondaryAction(onClick = { expanded = true }) {
            Text("$label · ${values.find { it.first == selected }?.second ?: selected}")
        }
        DropdownMenu(expanded, { expanded = false }) {
            values.forEach { (key, value) ->
                val active = key == selected
                Surface(
                    color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = Size.touch)
                            .selectable(active, role = Role.RadioButton, onClick = {
                                expanded = false
                                onSelect(key)
                            })
                            .padding(horizontal = Space.step4, vertical = Space.step2),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(if (active) "✓  $value" else value)
                    }
                }
            }
        }
    }
}

@Composable
internal fun Meta(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun Empty(
    ru: String,
    en: String,
) {
    Text(tr(ru, en), Modifier.padding(vertical = Space.step3), style = MaterialTheme.typography.bodyLarge)
}

@Composable
internal fun StateText(
    text: String,
    modifier: Modifier = Modifier,
    error: Boolean = false,
) {
    Text(
        text,
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
internal fun DomDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (Modifier) -> Unit,
) {
    val safeFocus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = title,
        text = text,
        confirmButton = confirmButton,
        dismissButton = { dismissButton(Modifier.focusRequester(safeFocus)) },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
    )
    LaunchedEffect(Unit) { safeFocus.requestFocus() }
}

@Composable
internal fun DomTabs(
    selected: Int,
    titles: List<String>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    PrimaryScrollableTabRow(
        selectedTabIndex = selected,
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surface,
        edgePadding = Space.step1,
    ) {
        titles.forEachIndexed { index, title ->
            Tab(
                selected = selected == index,
                onClick = { onSelect(index) },
                modifier =
                    if (selected == index) {
                        Modifier.background(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.shapes.small)
                    } else {
                        Modifier
                    },
                selectedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                unselectedContentColor = MaterialTheme.colorScheme.onSurface,
                text = { Text(title) },
            )
        }
    }
}

@Composable
internal fun DomFilter(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        modifier = Modifier.heightIn(min = Size.touch),
        label = { Text(if (selected) "✓  $label" else label) },
        shape = MaterialTheme.shapes.small,
        colors =
            FilterChipDefaults.filterChipColors(
                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ),
    )
}
