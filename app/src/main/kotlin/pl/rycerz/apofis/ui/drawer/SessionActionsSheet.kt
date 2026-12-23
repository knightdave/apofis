package pl.rycerz.apofis.ui.drawer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import pl.rycerz.apofis.R
import pl.rycerz.apofis.sync.TITLE_MAX
import pl.rycerz.apofis.sync.cleanTitle
import pl.rycerz.apofis.sync.takeCodePoints
import pl.rycerz.apofis.ui.theme.ApofisDialog
import pl.rycerz.apofis.ui.theme.ApofisSheet
import pl.rycerz.apofis.ui.theme.SheetRow

/** What the open prompt can ask for; [DrawerViewModel] implements it. */
interface PromptActions {
    fun openRename() {}
    fun openDelete() {}
    fun confirmRename(title: String) {}
    fun pin(pinned: Boolean) {}
    fun archive(archived: Boolean) {}
    fun confirmDelete() {}
    fun dismiss() {}
}

/** Shows the open [prompt]: the long-press sheet, the rename dialog or the delete confirmation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PromptHost(prompt: Prompt, actions: PromptActions) {
    when (prompt.kind) {
        PromptKind.ACTIONS -> SessionActionsSheet(prompt, actions)
        PromptKind.RENAME -> RenameDialog(prompt, actions)
        PromptKind.DELETE -> DeleteDialog(prompt, actions)
    }
}

/** Rename, Pin or Unpin, Archive, Delete; for an archived chat Unarchive and Delete; for a read-only one Archive or Unarchive alone. A failed action shows its error here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionActionsSheet(prompt: Prompt, actions: PromptActions) {
    // Busy: an action is running and its failure shows here, so the sheet cannot be dismissed until it ends.
    // The body scrolls, so the last action stays reachable in a short window.
    ApofisSheet(onDismiss = { actions.dismiss() }, dismissible = !prompt.busy) {
        Column(Modifier.verticalScroll(rememberScrollState())) { SessionActions(prompt, actions) }
    }
}

@Composable
private fun SessionActions(prompt: Prompt, actions: PromptActions) {
    Text(
        chatTitle(prompt.key, prompt.title, prompt.readOnly),
        Modifier.padding(start = 14.dp, bottom = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    val enabled = !prompt.busy
    if (prompt.archived) {
        SheetRow(R.drawable.lucide_archive_arrow_up, stringResource(R.string.drawer_unarchive), { actions.archive(false) }, enabled = enabled)
    } else {
        if (!prompt.readOnly) {
            SheetRow(R.drawable.lucide_pencil, stringResource(R.string.drawer_rename), { actions.openRename() }, enabled = enabled)
            if (prompt.pinned) {
                SheetRow(R.drawable.lucide_pin_off, stringResource(R.string.drawer_unpin), { actions.pin(false) }, enabled = enabled)
            } else {
                SheetRow(R.drawable.lucide_pin, stringResource(R.string.drawer_pin), { actions.pin(true) }, enabled = enabled)
            }
        }
        SheetRow(R.drawable.lucide_archive, stringResource(R.string.drawer_archive), { actions.archive(true) }, enabled = enabled)
    }
    if (!prompt.readOnly) {
        SheetRow(R.drawable.lucide_trash, stringResource(R.string.drawer_delete), { actions.openDelete() }, enabled = enabled, color = MaterialTheme.colorScheme.error)
    }
    ErrorLine(prompt.error, Modifier.padding(start = 14.dp, top = 8.dp))
}

@Composable
private fun RenameDialog(prompt: Prompt, actions: PromptActions) {
    var title by rememberSaveable(prompt.key) { mutableStateOf(prompt.title) }
    ApofisDialog(
        title = stringResource(R.string.drawer_rename_title),
        confirmLabel = stringResource(R.string.drawer_save),
        onConfirm = { actions.confirmRename(title) },
        dismissLabel = stringResource(R.string.cancel),
        onDismiss = { actions.dismiss() },
        confirmEnabled = title != prompt.title && cleanTitle(title) != null && !prompt.busy,
    ) {
        Column {
            OutlinedTextField(
                title,
                { title = it.takeCodePoints(TITLE_MAX) },
                Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.drawer_rename_hint)) },
                singleLine = true,
            )
            ErrorLine(prompt.error, Modifier.padding(top = 8.dp))
        }
    }
}

@Composable
private fun DeleteDialog(prompt: Prompt, actions: PromptActions) = ApofisDialog(
    title = stringResource(R.string.drawer_delete_title),
    confirmLabel = stringResource(R.string.drawer_delete),
    onConfirm = { actions.confirmDelete() },
    dismissLabel = stringResource(R.string.cancel),
    onDismiss = { actions.dismiss() },
    destructive = true,
    confirmEnabled = !prompt.busy,
) {
    Column {
        Text(stringResource(R.string.drawer_delete_text))
        if (prompt.running) Text(stringResource(R.string.drawer_delete_running), Modifier.padding(top = 8.dp))
        ErrorLine(prompt.error, Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun ErrorLine(error: ActionError?, modifier: Modifier = Modifier) {
    error ?: return
    val text = when (error) {
        ActionError.NETWORK -> R.string.chat_status_unreachable
        ActionError.KEY_REJECTED -> R.string.chat_error_unauthorized
        ActionError.NOT_FOUND -> R.string.chat_error_not_found
        ActionError.CLOSED -> R.string.drawer_error_closed
        ActionError.FAILED -> R.string.chat_error_http_error
    }
    Text(stringResource(text), modifier, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
}
