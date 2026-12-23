package pl.rycerz.apofis.ui.drawer

import pl.rycerz.apofis.ui.theme.claimSideways
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.PulsingDot
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import pl.rycerz.apofis.ui.theme.transparent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import pl.rycerz.apofis.R
import pl.rycerz.apofis.sync.OtherRef
import pl.rycerz.apofis.sync.isTemporaryKey

/** What a chat row can do besides opening; the same actions are offered to accessibility services on the row. */
interface DrawerActions {
    fun onSelect(key: String) {}
    fun onLongPress(key: String) {}
    fun onRenameRequest(key: String) {}
    fun onPin(key: String, pinned: Boolean) {}
    fun onArchive(key: String, archived: Boolean) {}
    fun onDeleteRequest(key: String) {}

    /** A read-only chat has one action: Archive, or Unarchive. */
    fun onOtherLongPress(ref: OtherRef) {}
    fun onArchiveOther(ref: OtherRef, archived: Boolean) {}
}

/** Every drawer row's key: each kind in its own namespace, apart from the "archived" shortcut; the lazy list, the short layout and Archived use it. */
internal fun drawerKey(row: DrawerRow): String = when (row) {
    is DrawerRow.Chat -> "chat:${row.key}"
    is DrawerRow.Other -> row.ref.key
    is DrawerRow.Header -> "header:${row.label}"
}

/** Rows are keyed, so a list keeps its first row in place and a row that arrives above it stays out of view. A list that stands at its top stays there instead. */
internal fun LazyListState.keepTop() {
    if (firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset == 0 && !isScrollInProgress) requestScrollToItem(0)
}

/**
 * The drawer body: search, a new-chat entry, the grouped chats, an "Archived" row when there are archived chats, and
 * the Settings footer. With no chats at all only the new-chat entry and the footer show.
 */
@Composable
fun DrawerContent(
    rows: List<DrawerRow>,
    query: String,
    refreshFailed: Boolean,
    hasArchived: Boolean,
    actions: DrawerActions,
    onQuery: (String) -> Unit,
    onNewChat: () -> Unit,
    onArchived: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenOther: (OtherRef) -> Unit = {},
    transientSearch: Boolean = false,
    list: LazyListState = rememberLazyListState(),
) {
    val empty = rows.isEmpty() && query.isEmpty() && !hasArchived
    val minList = with(LocalDensity.current) { (48 * fontScale).dp.roundToPx() } // one row at the current text size
    BoxWithConstraints(modifier.fillMaxHeight()) {
        val viewport = constraints.maxHeight
        var fixed by remember { mutableIntStateOf(0) } // header plus footer, px, from the last layout
        // Header, list and footer fill the panel, the list scrolling between them. When that leaves the list less than
        // one row (keyboard, landscape, large text) the rows become part of the one scrolling column: one swipe moves
        // header, rows and footer together. The header stays the same composition, so the search keeps its focus.
        val short = fixed > 0 && viewport - fixed < minList
        Layout(
            content = {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp)) {
                    if (refreshFailed) {
                        Text(
                            stringResource(R.string.drawer_refresh_failed),
                            Modifier.padding(start = 14.dp, bottom = 4.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (!empty) SearchField(query, onQuery, transient = transientSearch)
                    Box(Modifier.padding(top = 8.dp)) { IconRow(R.drawable.lucide_square_pen, stringResource(R.string.drawer_new_chat), onNewChat) }
                }
                ChatList(rows, query, hasArchived, actions, onArchived, onOpenOther, list, lazy = !short)
                val surface = MaterialTheme.colorScheme.surface
                Box(
                    Modifier
                        .drawBehind { // the list fades out under the footer over 20 dp
                            val fade = 20.dp.toPx()
                            drawRect(Brush.verticalGradient(listOf(surface.transparent(), surface), startY = -fade, endY = 0f), Offset(0f, -fade), Size(size.width, fade))
                        }
                        .padding(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 12.dp),
                ) {
                    IconRow(R.drawable.lucide_settings, stringResource(R.string.settings_title), onSettings, navigation = true)
                }
            },
            modifier = Modifier.verticalScroll(rememberScrollState()),
        ) { measurables, constraints ->
            val width = constraints.maxWidth
            val loose = Constraints(maxWidth = width)
            val header = measurables[0].measure(loose)
            val footer = measurables[2].measure(loose)
            if (header.height + footer.height != fixed) fixed = header.height + footer.height
            val list = if (short) measurables[1].measure(loose) else measurables[1].measure(Constraints.fixed(width, maxOf(viewport - fixed, minList)))
            val listHeight = list.height
            layout(width, header.height + listHeight + footer.height) {
                header.place(0, 0)
                list.place(0, header.height)
                footer.place(0, header.height + listHeight)
            }
        }
    }
}

/** The rows: a lazy list of their own, or ([lazy] false, a short window) plain rows inside the panel's one scroll. */
@Composable
private fun ChatList(rows: List<DrawerRow>, query: String, hasArchived: Boolean, actions: DrawerActions, onArchived: () -> Unit, onOpenOther: (OtherRef) -> Unit, list: LazyListState, lazy: Boolean) {
    var pinned = false
    val labelled = rows.map { row ->
        if (row is DrawerRow.Header) pinned = row.label == GroupLabel.Pinned
        row to pinned
    }
    val keyOf = ::drawerKey
    val row: @Composable (DrawerRow, Boolean) -> Unit = { row, isPinned ->
        when (row) {
            is DrawerRow.Header -> GroupHeader(row.label)
            is DrawerRow.Chat -> ChatRow(
                row,
                onClick = { actions.onSelect(row.key) },
                onLongPress = { actions.onLongPress(row.key) },
                a11yActions = listOf(
                    stringResource(R.string.drawer_rename) to { actions.onRenameRequest(row.key) },
                    stringResource(if (isPinned) R.string.drawer_unpin else R.string.drawer_pin) to { actions.onPin(row.key, !isPinned) },
                    stringResource(R.string.drawer_archive) to { actions.onArchive(row.key, true) },
                    stringResource(R.string.drawer_delete) to { actions.onDeleteRequest(row.key) },
                ),
            )
            is DrawerRow.Other -> OtherRow(
                row,
                onClick = { onOpenOther(row.ref) },
                onLongPress = { actions.onOtherLongPress(row.ref) },
                a11yActions = listOf(stringResource(R.string.drawer_archive) to { actions.onArchiveOther(row.ref, true) }),
            )
        }
    }
    val noMatch: @Composable () -> Unit = {
        Text(
            stringResource(R.string.drawer_no_match),
            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    val archived: @Composable () -> Unit = {
        Box(Modifier.padding(top = 8.dp)) { IconRow(R.drawable.lucide_archive, stringResource(R.string.drawer_archived), onArchived, chevron = true, navigation = true) }
    }
    val showNoMatch = query.isNotEmpty() && rows.isEmpty()
    if (lazy) {
        SideEffect { list.keepTop() }
        LazyColumn(state = list, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(labelled, key = { (r, _) -> keyOf(r) }) { (r, isPinned) -> row(r, isPinned) }
            if (showNoMatch) item { noMatch() }
            if (hasArchived) item(key = "archived") { archived() }
        }
    } else {
        // shortcut: composes every row while the window is short (keyboard up, large text); a search usually narrows them.
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            labelled.forEach { (r, isPinned) -> key(keyOf(r)) { row(r, isPinned) } }
            if (showNoMatch) noMatch()
            if (hasArchived) archived()
        }
    }
}

@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit, transient: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface)
    val hint = stringResource(R.string.drawer_search_hint)
    val state = if (transient) remember { TextFieldState(query) } else rememberTextFieldState(query) // with Others exposed an Other's title is never saved
    val latest by rememberUpdatedState(onQuery)
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect { latest(it) } }
    BasicTextField(
        state,
        Modifier.fillMaxWidth().heightIn(min = 48.dp).claimSideways().semantics { contentDescription = hint },
        textStyle = style,
        lineLimits = TextFieldLineLimits.SingleLine,
        cursorBrush = SolidColor(scheme.primary),
        decorator = { field ->
            Row(
                Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(scheme.surfaceContainerHighest)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.lucide_search), null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
                Box(Modifier.padding(start = 10.dp).weight(1f)) {
                    if (state.text.isEmpty()) Text(hint, style = style, color = scheme.onSurfaceVariant)
                    field()
                }
            }
        },
    )
}

@Composable
private fun GroupHeader(label: GroupLabel) {
    val text = stringResource(
        when (label) {
            GroupLabel.Pinned -> R.string.drawer_pinned
            GroupLabel.Today -> R.string.chat_today
            GroupLabel.LastWeek -> R.string.drawer_last_week
            GroupLabel.Older -> R.string.drawer_older
        },
    )
    Text(
        text,
        Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp).semantics { heading() },
        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
        color = MaterialTheme.colorScheme.primary,
    )
}

/** What every row of the list offers: a tap opens it; a long press, and the same actions on the row for accessibility services. */
@Composable
private fun Modifier.rowActions(onClick: () -> Unit, onLongPress: () -> Unit, a11yActions: List<Pair<String, () -> Unit>>): Modifier {
    val haptics = ApofisTheme.haptics
    return combinedClickable(
        onLongClickLabel = stringResource(R.string.drawer_more_actions),
        onLongClick = {
            haptics.light()
            onLongPress()
        },
        hapticFeedbackEnabled = false, // the app's own light() is the one feedback for this gesture
        onClick = onClick,
    ).semantics { customActions = a11yActions.map { (label, run) -> CustomAccessibilityAction(label) { run(); true } } }
}

/** A chat row: at least 48 dp, radius 16, one-line title; the open chat is tinted. */
@Composable
internal fun ChatRow(row: DrawerRow.Chat, onClick: () -> Unit, onLongPress: () -> Unit, a11yActions: List<Pair<String, () -> Unit>>) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (row.selected) ApofisTheme.colors.selectedRow else Color.Transparent)
            .rowActions(onClick, onLongPress, a11yActions)
            .padding(start = 14.dp, top = 10.dp, end = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (isTemporaryKey(row.key)) stringResource(R.string.chat_temporary_title) else row.title.ifEmpty { stringResource(R.string.chat_new_title) },
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (row.needsInput) {
            val label = stringResource(R.string.drawer_needs_answer)
            Box(
                Modifier
                    .padding(start = 8.dp, end = 4.dp)
                    .size(9.dp)
                    .background(scheme.primary, CircleShape)
                    .semantics { contentDescription = label },
            )
        } else if (row.running) {
            val label = stringResource(R.string.drawer_working)
            // The panel stays composed while closed: the dot runs only while the drawer shows it.
            PulsingDot(scheme.primary, Modifier.padding(start = 8.dp, end = 4.dp).semantics { contentDescription = label }, active = LocalDrawerExposed.current)
        }
    }
}

/** Another client's conversation: the chat row's look, its title or "Conversation", then the mark. */
@Composable
internal fun OtherRow(row: DrawerRow.Other, onClick: () -> Unit, onLongPress: () -> Unit, a11yActions: List<Pair<String, () -> Unit>>) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(16.dp))
            .rowActions(onClick, onLongPress, a11yActions)
            .padding(start = 14.dp, top = 10.dp, end = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(row.title.ifEmpty { stringResource(R.string.chat_conversation) }, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(painterResource(R.drawable.lucide_lock), stringResource(R.string.chat_read_only), Modifier.padding(start = 8.dp).size(16.dp), tint = scheme.onSurfaceVariant)
    }
}

/** A plain drawer entry with a leading icon: new chat, Archived, Settings; [navigation] (another page) gives one selection. */
@Composable
private fun IconRow(@DrawableRes icon: Int, label: String, onClick: () -> Unit, chevron: Boolean = false, navigation: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val haptics = ApofisTheme.haptics
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button) {
                if (navigation) haptics.selection()
                onClick()
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), tint = scheme.onSurface)
        Text(label, Modifier.padding(start = 12.dp).weight(1f), style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface)
        if (chevron) Icon(painterResource(R.drawable.lucide_chevron_right), null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
    }
}
