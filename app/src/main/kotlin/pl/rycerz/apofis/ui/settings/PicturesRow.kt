package pl.rycerz.apofis.ui.settings

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import pl.rycerz.apofis.BuildConfig
import pl.rycerz.apofis.R
import pl.rycerz.apofis.media.AddonStatus
import pl.rycerz.apofis.ui.markdown.CopyResult
import pl.rycerz.apofis.ui.markdown.copyText
import pl.rycerz.apofis.ui.theme.ApofisSheet
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.ChatText
import pl.rycerz.apofis.ui.theme.SheetRow

private val AddonStatus.label get() = when (this) {
    AddonStatus.CHECKING -> R.string.settings_pictures_checking
    AddonStatus.READY -> R.string.settings_pictures_ready
    AddonStatus.NEEDED -> R.string.settings_pictures_needed
    AddonStatus.NOT_READY -> R.string.settings_pictures_not_working
    AddonStatus.APP_OLD -> R.string.settings_pictures_app_old
    AddonStatus.ERROR -> R.string.settings_pictures_error
}

private val AddonStatus.detail get() = when (this) {
    AddonStatus.CHECKING -> null
    AddonStatus.READY -> R.string.pictures_ready
    AddonStatus.NEEDED -> R.string.pictures_install
    AddonStatus.NOT_READY -> R.string.pictures_not_working
    AddonStatus.APP_OLD -> R.string.pictures_app_old
    AddonStatus.ERROR -> R.string.pictures_error
}

private val pinnedCommit = Regex("[0-9a-f]{40}")

@Composable
internal fun PicturesSheet(
    status: AddonStatus,
    commit: String,
    onCheck: () -> Unit,
    onDismiss: () -> Unit,
) {
    ApofisSheet(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            val paragraph = Modifier.padding(horizontal = 14.dp).padding(bottom = 8.dp)
            Text(
                stringResource(R.string.settings_pictures),
                paragraph.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            Text(stringResource(R.string.pictures_about), paragraph, style = MaterialTheme.typography.bodyMedium)
            val value = stringResource(status.label)
            val detail = status.detail?.let { stringResource(it) }
            Text(
                if (detail == null) value else "$value\n$detail",
                paragraph.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (status == AddonStatus.NEEDED) AddonCommand(commit)
            SheetRow(R.drawable.lucide_server, stringResource(R.string.pictures_check_again), onClick = onCheck)
        }
    }
}

/** The command that installs the add-on of [commit], over the one that is there with [replace], and what it means; a build without a published commit has none. */
@Composable
internal fun AddonCommand(commit: String, replace: Boolean = false) {
    val inset = Modifier.padding(horizontal = 14.dp)
    val paragraph = inset.padding(bottom = 8.dp)
    if (pinnedCommit.matches(commit)) {
        val clipboard = LocalClipboard.current
        val scope = rememberCoroutineScope()
        val repo = Uri.parse(stringResource(R.string.settings_source_url)).path.orEmpty().trim('/')
        val command = (if (replace) "hermes plugins remove apofis-media && " else "") + "hermes plugins install $repo/server/apofis-media --ref $commit --enable"
        var copied by remember(command) { mutableStateOf<CopyResult?>(null) }
        Text(
            command,
            inset.fillMaxWidth()
                .background(ApofisTheme.colors.codeFill, MaterialTheme.shapes.small)
                .padding(8.dp),
            style = ChatText.code,
            color = MaterialTheme.colorScheme.onSurface,
        )
        copied?.let { Text(stringResource(it.note), inset.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium) }
        SheetRow(R.drawable.lucide_copy, stringResource(R.string.chat_copy), onClick = { scope.launch { copied = copyText(clipboard, command) } })
    } else {
        Text(stringResource(R.string.pictures_no_commit), paragraph, style = MaterialTheme.typography.bodyMedium)
    }
    Text(stringResource(R.string.pictures_key_warning), paragraph, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun PicturesSetting(status: StateFlow<AddonStatus>, onCheck: () -> Unit, commit: String = BuildConfig.SERVER_COMMIT) {
    val value by status.collectAsState()
    var open by rememberSaveable { mutableStateOf(false) }
    InfoRow(R.drawable.lucide_image, stringResource(R.string.settings_pictures), stringResource(value.label)) { open = true }
    if (open) PicturesSheet(value, commit, onCheck, onDismiss = { open = false })
}
