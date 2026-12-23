package pl.rycerz.apofis.ui.settings

import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.apofis.R
import pl.rycerz.apofis.notify.NotificationAccess
import pl.rycerz.apofis.notify.Runtime
import pl.rycerz.apofis.notify.notificationAccess
import pl.rycerz.apofis.notify.rememberAskNotificationsOnce
import pl.rycerz.apofis.push.PushRegistrar
import pl.rycerz.apofis.push.PushState
import pl.rycerz.apofis.push.TestPush
import pl.rycerz.apofis.push.TestPushResult
import pl.rycerz.apofis.ui.theme.ApofisDialog
import pl.rycerz.apofis.ui.theme.ApofisSheet
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.SheetRow

/** What Settings shows about notifications: system access, the push state as the registrar reports it, the last test. */
data class NotificationsUi(val access: NotificationAccess, val push: PushState, val test: TestPushResult?)

internal enum class RowTap { ASK, SYSTEM_SETTINGS, SHEET, GET_NTFY, ENABLE }

internal enum class SheetAction { TEST, RETRY, SYSTEM_SETTINGS, TURN_OFF }

private val NotificationsUi.pushEnabled get() = push is PushState.Registering || push is PushState.On || push is PushState.ServerError
private val NotificationsUi.runtimeBlocked get() = access.runtime == Runtime.NEVER_ASKED || access.runtime == Runtime.DENIED || !access.appEnabled
private val NotificationsUi.channelBlocked get() = !access.repliesEnabled || !access.answersEnabled
private val NotificationsUi.allowed get() = !runtimeBlocked && !channelBlocked

/** The row's value; access problems come first, then the push state. */
internal fun valueOf(ui: NotificationsUi): Int = when {
    ui.runtimeBlocked -> R.string.settings_notif_blocked
    ui.channelBlocked -> R.string.settings_notif_channel_blocked
    else -> when (ui.push) {
        PushState.Off -> R.string.settings_notif_off
        PushState.NoDistributor -> R.string.settings_notif_no_distributor
        PushState.Registering -> R.string.settings_notif_registering
        is PushState.ServerError -> R.string.settings_notif_server_error
        is PushState.On -> R.string.settings_notif_on
    }
}

internal fun summaryOf(ui: NotificationsUi): Int? =
    R.string.settings_notif_fallback.takeIf { ui.push == PushState.Off || ui.push == PushState.NoDistributor }

internal fun tapOf(ui: NotificationsUi): RowTap = when {
    ui.access.runtime == Runtime.NEVER_ASKED -> RowTap.ASK // an explicit user action
    ui.runtimeBlocked -> if (ui.pushEnabled) RowTap.SHEET else RowTap.SYSTEM_SETTINGS
    ui.channelBlocked -> RowTap.SHEET
    ui.push == PushState.NoDistributor -> RowTap.GET_NTFY
    ui.push == PushState.Off -> RowTap.ENABLE
    else -> RowTap.SHEET
}

internal fun actionsOf(ui: NotificationsUi): List<SheetAction> = buildList {
    if (!ui.allowed) add(SheetAction.SYSTEM_SETTINGS)
    else if (ui.push is PushState.On) add(SheetAction.TEST)
    else if (ui.push is PushState.ServerError) add(SheetAction.RETRY)
    if (ui.pushEnabled) add(SheetAction.TURN_OFF)
}

private fun lines(value: String, summary: String?) = listOfNotNull(value, summary).joinToString("\n")

/** The bell only for push On with every part of access allowed. */
internal fun iconOf(ui: NotificationsUi): Int = if (ui.push is PushState.On && ui.allowed) R.drawable.lucide_bell else R.drawable.lucide_bell_off

/** The Settings row: the state, and under it the fallback line while push is off; one selection feedback per tap. */
@Composable
fun NotificationsRow(ui: NotificationsUi, enabled: Boolean = true, onClick: () -> Unit) {
    val haptics = ApofisTheme.haptics
    val value = lines(stringResource(valueOf(ui)), summaryOf(ui)?.let { stringResource(it) })
    // Unavailable: faded as a disabled sheet row is (0.38), its value and fallback line still there to read.
    RowLayout(
        Modifier.clickable(enabled = enabled, role = Role.Button) { haptics.selection(); onClick() }.alpha(if (enabled) 1f else 0.38f),
        iconOf(ui),
        stringResource(R.string.settings_notifications),
        value,
    ) {
        Icon(painterResource(R.drawable.lucide_chevron_right), null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Before the registrar and the access have been read off the main thread: the title only, no state and no action. */
@Composable
private fun PendingRow() = RowLayout(Modifier, R.drawable.lucide_bell, stringResource(R.string.settings_notifications)) {}

@Composable
private fun ErrorLine(message: Int, modifier: Modifier) = Text(
    stringResource(message),
    modifier.semantics { liveRegion = LiveRegionMode.Polite },
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.error,
)

/**
 * The state as the registrar reports it, the last test result while On, [message] (a command that was not applied, an
 * activity that could not open) and the actions of [actionsOf], disabled while a command is [busy]. "Turn off push"
 * asks first. The sheet stays open after a command, so its outcome shows here.
 */
@Composable
fun NotificationsSheet(
    ui: NotificationsUi,
    onTest: () -> Unit,
    onRetry: () -> Unit,
    onTurnOff: () -> Unit,
    onSystemSettings: () -> Unit,
    onDismiss: () -> Unit,
    busy: Boolean = false,
    message: Int? = null,
) {
    var confirmOff by rememberSaveable { mutableStateOf(false) }
    ApofisSheet(onDismiss) {
        // Scrolls, so the last action stays reachable in a short window with a large font.
        Column(Modifier.testTag(SHEET_TAG).verticalScroll(rememberScrollState())) {
            Text(stringResource(R.string.settings_notifications), Modifier.padding(start = 14.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Text(
                lines(stringResource(valueOf(ui)), summaryOf(ui)?.let { stringResource(it) }),
                Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val test = ui.test?.takeIf { ui.push is PushState.On && ui.allowed }
            if (test != null) {
                Text(
                    stringResource(
                        when (test) {
                            TestPushResult.SENT -> R.string.settings_notif_test_sent
                            TestPushResult.SEND_FAILED -> R.string.settings_notif_test_failed
                            TestPushResult.WAKE_ARRIVED -> R.string.settings_notif_test_received
                            TestPushResult.NO_WAKE -> R.string.settings_notif_test_none
                        },
                    ),
                    Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (message != null) ErrorLine(message, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp))
            val enabled = !busy
            for (action in actionsOf(ui)) {
                when (action) {
                    SheetAction.TEST -> SheetRow(R.drawable.lucide_bell, stringResource(R.string.settings_notif_test), onTest, enabled = enabled)
                    SheetAction.RETRY -> SheetRow(R.drawable.lucide_server, stringResource(R.string.settings_notif_retry), onRetry, enabled = enabled)
                    SheetAction.SYSTEM_SETTINGS -> SheetRow(R.drawable.lucide_settings, stringResource(R.string.settings_notif_system), onSystemSettings, enabled = enabled)
                    SheetAction.TURN_OFF -> SheetRow(R.drawable.lucide_bell_off, stringResource(R.string.settings_notif_turn_off), { confirmOff = true }, enabled = enabled)
                }
            }
        }
    }
    if (confirmOff) {
        ApofisDialog(
            title = stringResource(R.string.settings_notif_turn_off_title),
            confirmLabel = stringResource(R.string.settings_notif_turn_off),
            onConfirm = { confirmOff = false; onTurnOff() },
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = { confirmOff = false },
            destructive = true,
            confirmEnabled = !busy,
        ) { Text(stringResource(R.string.settings_notif_turn_off_text)) }
    }
}

internal const val SHEET_TAG = "notifications.sheet"

/**
 * The Notifications row and its sheet, wired to the registrar and the test push. The lazily built [push] and [testPush]
 * are resolved and the access is read off the main thread; on every resume the access is read again and the registrar
 * recomputes its state in turn with its operations. A command runs in [scope], so leaving Settings does not stop it, one
 * at a time per screen; its outcome shows in the sheet.
 */
@Composable
fun NotificationsSetting(push: () -> PushRegistrar, testPush: () -> TestPush, notifyPrefs: SharedPreferences, scope: CoroutineScope) {
    val context = LocalContext.current
    val local = rememberCoroutineScope()
    var parts by remember { mutableStateOf<Pair<PushRegistrar, TestPush>?>(null) }
    var access by remember { mutableStateOf<NotificationAccess?>(null) }
    suspend fun readAccess() {
        access = withContext(Dispatchers.IO) { notificationAccess(context, notifyPrefs) }
    }
    LifecycleResumeEffect(Unit) {
        val job = local.launch {
            val (p, _) = parts ?: withContext(Dispatchers.IO) { push() to testPush() }.also { parts = it }
            readAccess()
            p.refreshNow()
        }
        onPauseOrDispose { job.cancel() }
    }
    // The dialog's answer and the stored mark are read back at once, so the next tap acts on them.
    val ask = rememberAskNotificationsOnce(notifyPrefs, onSettled = { local.launch { readAccess() } })
    val (p, t) = parts ?: return PendingRow()
    val a = access ?: return PendingRow()

    val state by p.ui.collectAsState()
    val last by t.lastResult.collectAsState()
    val ui = NotificationsUi(a, state, last)
    var open by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }
    fun command(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch { try { block() } finally { busy = false } }
    }
    fun start(failure: Int, activity: () -> Unit) {
        message = null
        if (runCatching(activity).isFailure) message = failure // no app for it: say so, stay here
    }
    val uriHandler = LocalUriHandler.current
    val ntfyUrl = stringResource(R.string.settings_ntfy_url)
    val systemSettings = {
        start(R.string.settings_notif_system_unavailable) {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }
    NotificationsRow(ui, enabled = !(busy && tapOf(ui) == RowTap.ENABLE)) {
        if (!busy) message = null
        when (tapOf(ui)) {
            RowTap.ASK -> ask()
            RowTap.SYSTEM_SETTINGS -> systemSettings()
            RowTap.SHEET -> open = true
            RowTap.GET_NTFY -> start(R.string.settings_link_no_app) { uriHandler.openUri(ntfyUrl) }
            RowTap.ENABLE -> command { p.enableNow() } // awaited, so a second tap meanwhile is refused
        }
    }
    if (!open) message?.let { ErrorLine(it, Modifier.padding(start = 48.dp, end = 12.dp, bottom = 11.dp)) }
    if (open) {
        NotificationsSheet(
            ui,
            onTest = { command { p.endpoint?.let { t.send(it) } } },
            onRetry = { command { p.sync(force = true) } },
            onTurnOff = { command { if (!p.disable()) message = R.string.settings_notif_turn_off_failed } },
            onSystemSettings = systemSettings,
            onDismiss = {
                open = false
                if (!busy) message = null
            },
            busy = busy,
            message = message,
        )
    }
}
