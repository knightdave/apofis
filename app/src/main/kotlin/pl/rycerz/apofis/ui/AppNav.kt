package pl.rycerz.apofis.ui

import pl.rycerz.apofis.ui.theme.ApofisIconButton
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.lifecycle.ViewModelStoreOwner
import pl.rycerz.apofis.ui.drawer.ArchivedScreen
import pl.rycerz.apofis.ui.drawer.DrawerActions
import pl.rycerz.apofis.ui.drawer.DrawerContent
import pl.rycerz.apofis.ui.drawer.DrawerViewModel
import pl.rycerz.apofis.ui.drawer.NewChat
import pl.rycerz.apofis.ui.drawer.NewChatState
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.drawer.PromptHost
import pl.rycerz.apofis.ui.drawer.Prompt
import pl.rycerz.apofis.ui.drawer.PromptActions
import pl.rycerz.apofis.ui.chat.LocalOverlays
import pl.rycerz.apofis.ui.chat.OverChat
import pl.rycerz.apofis.ui.chat.Overlays
import pl.rycerz.apofis.ui.drawer.PushDrawer
import pl.rycerz.apofis.ui.drawer.PushDrawerState
import pl.rycerz.apofis.ui.drawer.productionDrawer
import kotlinx.coroutines.CoroutineScope
import pl.rycerz.apofis.ui.drawer.rememberPushDrawerState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.R
import pl.rycerz.apofis.ShareToken
import pl.rycerz.apofis.share.ShareSheet
import pl.rycerz.apofis.sync.OtherRef
import pl.rycerz.apofis.ui.chat.ChatScreen
import pl.rycerz.apofis.ui.chat.LocalChatGate
import pl.rycerz.apofis.ui.chat.ChatViewModel
import pl.rycerz.apofis.ui.chat.ChatActions
import pl.rycerz.apofis.ui.chat.ChatUiState
import pl.rycerz.apofis.ui.chat.ComposerMode
import pl.rycerz.apofis.ui.chat.StatusLine
import pl.rycerz.apofis.ui.chat.OtherReaderPage
import pl.rycerz.apofis.ui.chat.ReaderNav
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import androidx.compose.foundation.layout.RowScope
import pl.rycerz.apofis.ui.connect.ConnectScreen
import pl.rycerz.apofis.ui.connect.ConnectState
import pl.rycerz.apofis.ui.connect.ConnectViewModel
import pl.rycerz.apofis.ui.connect.LOCAL_NETWORK_MIN_SDK
import pl.rycerz.apofis.ui.connect.LOCAL_NETWORK_PERMISSION
import pl.rycerz.apofis.ui.settings.SettingsScreen
import pl.rycerz.apofis.ui.settings.NotificationsSetting
import pl.rycerz.apofis.ui.settings.PicturesSetting
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.compose.runtime.mutableIntStateOf
import pl.rycerz.apofis.notify.rememberAskNotificationsOnce

enum class Screen { CONNECT, CHAT, SETTINGS, RECONNECT, LICENSES }

/** State-based navigation: Connect when not connected, otherwise the chat; Settings and Connection from there. */
@Composable
fun AppNav(container: AppContainer) {
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        container.load() // decrypts the stored key off the main thread
        loaded = true
    }
    val connection by container.connection.collectAsState()
    var chosen by rememberSaveable { mutableStateOf<Screen?>(null) }
    if (!loaded) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
        return
    }
    val conn = connection
    var taps by remember(conn) { mutableIntStateOf(0) } // taps this graph selected, for the chat route to show
    // Without a connection only Connect makes sense; a failed reconnect that ended disconnected stays on its screen.
    val screen = when {
        conn == null && chosen != Screen.RECONNECT -> Screen.CONNECT
        else -> chosen ?: Screen.CHAT
    }

    // Holds the drawer (open chat, drafts): outlives the chat screen (Settings, Connection), not the connection.
    val chatOwner = key(conn) { rememberViewModelStoreOwner() }

    // The one consumer of a tap. Its epoch is checked where the drawer selects and stores the chat, in the same step;
    // only a selection that happened changes the screen, so a stale tap changes nothing.
    if (conn != null) {
        val drawer = drawerOf(container, conn, chatOwner)
        // Keyed by the drawer only: acknowledging a tap must not cancel the selection it is making.
        LaunchedEffect(drawer) {
            container.consumeTaps(conn, drawer::selectTapped) {
                taps++
                chosen = Screen.CHAT
            }
        }
    }

    when (screen) {
        Screen.CONNECT, Screen.RECONNECT -> key(screen) {
            val reconnect = screen == Screen.RECONNECT
            // Scoped to this screen's presence: leaving clears the view model, which cancels its probe and drops the key.
            val owner = rememberViewModelStoreOwner()
            val context = LocalContext.current.applicationContext
            val vm = viewModel(viewModelStoreOwner = owner) {
                ConnectViewModel(
                    current = if (reconnect) conn?.credentials else null,
                    willClearCache = container::willClearCache,
                    save = container::connect,
                    failedBefore = !reconnect && container.consumeSwitchFailure(),
                    back = container.connectBack,
                    localNetworkGranted = {
                        Build.VERSION.SDK_INT < LOCAL_NETWORK_MIN_SDK ||
                            context.checkSelfPermission(LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED
                    },
                )
            }
            LaunchedEffect(vm.state) { if (vm.state == ConnectState.Connected) chosen = Screen.CHAT }
            // Back cancels a running check synchronously before returning to Settings; while saving, cancel() refuses
            // and Back is swallowed. Without a screen to return to, the activity's callback handles a busy Back.
            val canGoBack = reconnect && conn != null
            val leave = { if (vm.cancel()) chosen = Screen.SETTINGS }
            BackHandler(enabled = canGoBack, onBack = leave)
            ConnectScreen(vm, onBack = if (canGoBack) leave else null)
        }
        Screen.CHAT -> if (conn != null) ChatRoute(container, conn, chatOwner, taps, onSettings = { chosen = Screen.SETTINGS }, onConnection = { chosen = Screen.RECONNECT })
        Screen.SETTINGS -> {
            BackHandler { chosen = Screen.CHAT }
            val prefs = container.preferences
            val context = LocalContext.current
            val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
            SettingsScreen(
                prefs,
                serverUrl = conn?.credentials?.baseUrl.orEmpty(),
                versionName = version,
                notifications = { NotificationsSetting({ container.push }, { container.testPush }, container.notifyPrefs, container.pushCommands, conn?.generation ?: 0) },
                pictures = conn?.agentFiles?.let { files -> { key(files) { PicturesSetting(files.status, files::check) } } },
                onConnection = { chosen = Screen.RECONNECT },
                onLicenses = { chosen = Screen.LICENSES },
                onBack = { chosen = Screen.CHAT },
            )
        }
        Screen.LICENSES -> {
            BackHandler { chosen = Screen.SETTINGS }
            LicensesScreen(onBack = { chosen = Screen.SETTINGS })
        }
    }
}

/**
 * The chat with the drawer. [owner] lives as long as the connection and holds the drawer, which owns the open chat. Only the chat on screen has a view model: switching chats clears the old one.
 * Choosing never leaves a blank screen: while loading, or after a failure (with Retry), the chat screen itself shows.
 */
@Composable
internal fun ChatRoute(container: AppContainer, conn: Connected, owner: ViewModelStoreOwner, taps: Int, onSettings: () -> Unit, onConnection: () -> Unit, reader: ReaderNav = rememberReaderNav(conn)) {
    val prefs = container.preferences
    val drawer = drawerOf(container, conn, owner)
    val selected by drawer.selected.collectAsState()
    val loadFailed by drawer.loadFailed.collectAsState()
    val rows by drawer.rows.collectAsState()
    val archived by drawer.archivedRows.collectAsState()
    val query by drawer.query.collectAsState()
    val refreshFailed by drawer.refreshFailed.collectAsState()
    val prompt by drawer.prompt.collectAsState()
    val share by container.pendingShare.collectAsState()
    var showArchived by rememberSaveable { mutableStateOf(false) }
    val drawerState = rememberPushDrawerState()
    // Held here, not in the lists: the read-only page takes the place of the drawer or Archived, and Back returns to the same row.
    val drawerList = key(conn) { rememberLazyListState() }
    val archivedList = key(conn, showArchived) { rememberLazyListState() } // Archived opened anew starts at its top
    LaunchedEffect(drawer, drawerList) { drawer.query.drop(1).collect { drawerList.requestScrollToItem(0) } } // another search starts at its first hit
    val scope = rememberCoroutineScope()
    /** A tap on an Other row opens the page only on a current decision of the graph's authority: a stale row whose offer was withdrawn, or whose id an own row now claims, opens nothing. */
    val openOther: (OtherRef) -> Unit = { ref -> scope.launch { if (conn.others.admission.confirm(ref, ref.lease)) reader.open(ref) } }
    val drawerButtonFocus = remember { FocusRequester() }
    LaunchedEffect(showArchived, archived.isEmpty()) { if (showArchived && archived.isEmpty()) showArchived = false }
    LaunchedEffect(taps) {
        if (taps == 0) return@LaunchedEffect
        reader.close()
        showArchived = false // a tapped chat is shown, not the archive or the drawer over it
        drawerState.close()
    }
    LaunchedEffect(share, reader.reading) { if (share != null && reader.reading != null) reader.close() } // a share is offered in the own context, never behind the reader
    val askNotifications = rememberAskNotificationsOnce(container.notifyPrefs) // this activity's launcher

    val open = closingOnSelect(drawer, drawerState, scope) { showArchived = false }
    val drawerButton: @Composable () -> Unit = {
        DrawerButton(Modifier.focusRequester(drawerButtonFocus)) { scope.launch { drawerState.open() } }
    }
    val newChatButton: @Composable RowScope.() -> Unit = {
        val haptics = ApofisTheme.haptics
        val button = drawer.newChatButton.collectAsState().value
        // A state computed for another chat (the selection just changed) is never drawn: New chat until it catches up.
        val shown = if (button.key == drawer.selected.collectAsState().value) button else NewChat(button.key, NewChatState.NEW)
        // A new node when what it shows changes: a press that began on the old one ends without a click.
        key(shown) { NewChatButton(shown.state) { drawer.newChat(shown, haptics::selection) } }
    }
    // One mark for every window over the chat and its drawer (the answer guard, see [Overlays]).
    val overlays = remember { Overlays() }
    CompositionLocalProvider(LocalOverlays provides overlays) {
        val page = reader.reading
        if (page != null) {
            key(conn, page) {
                LaunchedEffect(Unit) { conn.others.host(container.online) } // the page's admission host: answers its questions, feeds connectivity and samples own claims; ends with the page
                OtherReaderPage(page, conn.others.admission, conn.otherReads, container.online, prefs.chatFontScale.collectAsState().value, onBack = reader::close)
            }
        } else if (showArchived) {
            BackHandler { showArchived = false }
            ArchivedScreen(archived, open, onBack = { showArchived = false }, onOpenOther = openOther, list = archivedList)
        } else {
            PushDrawer(
                drawerState,
                drawerContent = {
                    DrawerContent(
                        rows,
                        query,
                        refreshFailed,
                        hasArchived = archived.isNotEmpty(),
                        actions = open,
                        onQuery = drawer::onQuery,
                        onNewChat = {
                            drawer.newChat()
                            scope.launch { drawerState.close() }
                        },
                        onArchived = { showArchived = true },
                        onSettings = onSettings,
                        onOpenOther = openOther,
                        transientSearch = drawer.othersEnabled,
                        list = drawerList,
                    )
                },
                onOpening = drawer::onOpen,
                restoreFocus = drawerButtonFocus,
            ) { dragArea ->
                val sessionKey = selected
                if (sessionKey == null) {
                    ChatScreen(
                        ChatUiState("", "", if (loadFailed) StatusLine.LOAD_FAILED else StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, ""),
                        object : ChatActions {},
                        onOpenConnection = onConnection,
                        onRetryLoad = drawer::retryLoad,
                        navigationIcon = drawerButton,
                        appBarActions = newChatButton,
                        dragArea = dragArea,
                        covered = drawerState.covered,
                        coveredNow = { drawerState.covered },
                    )
                } else {
                    key(sessionKey) {
                        // Scoped to this chat being on screen: leaving clears the view model, its collectors and its
                        // connectivity subscription. Its draft lives in the connection's holder, not here.
                        val chatOwner = rememberViewModelStoreOwner()
                        val vm = viewModel(viewModelStoreOwner = chatOwner) { ChatViewModel(sessionKey, conn, container.online, onNew = { drawer.newChat() }) }
                        // The first send the composer accepts asks for the notification permission, once ever, through the
                        // launcher of the composition that is collecting (the view model holds none).
                        LaunchedEffect(vm, askNotifications) { vm.sendAccepted.collect { askNotifications() } }
                        LaunchedEffect(vm) { drawer.reopened.drop(1).filterNotNull().filter { it.key == sessionKey }.collect { vm.onOpened() } }
                        val state by vm.state.collectAsState()
                        // Its notification is never posted while it is on screen in a started activity.
                        LifecycleStartEffect(conn, sessionKey) {
                            container.chatShown(conn.generation, sessionKey, true, lifecycle)
                            onStopOrDispose { container.chatShown(conn.generation, sessionKey, false, lifecycle) }
                        }
                        ChatScreen(state, vm, onOpenConnection = onConnection, navigationIcon = drawerButton, appBarActions = newChatButton, currentState = { vm.state.value }, enterToSend = prefs.enterToSend.collectAsState().value, chatFontScale = prefs.chatFontScale.collectAsState().value, dragArea = dragArea, covered = drawerState.covered, coveredNow = { drawerState.covered })
                    }
                }
            }
        }
        if (page == null) {
            val p = prompt
            val shared = share
            val sel = selected
            if (p != null) {
                PromptOverChat(p, drawer) // the share waits until the prompt closes
            } else if (shared != null && sel != null) {
                val token = ShareToken(shared.version, conn.generation, sel)
                // A new window for every share, connection and open chat: a press held in an old one accepts nothing.
                key(token) {
                    OverChat(LocalOverlays.current, token)
                    ShareSheet(
                        shared,
                        temporary = drawer.leaveDeletes.collectAsState().value,
                        onAccept = {
                            scope.launch {
                                if (container.acceptShare(token, drawer::openFreshChatIf)) {
                                    showArchived = false
                                    drawerState.close()
                                }
                            }
                        },
                        onCancel = { container.cancelShare(shared.version) },
                    )
                }
            }
        }
    }
}

/** ChatRoute's reader page state for [conn]: one per connection, plain remember, never saved; ChatRoute's default, which the route tests call too. */
@Composable
internal fun rememberReaderNav(conn: Connected): ReaderNav = remember(conn) { ReaderNav() }

/**
 * A drawer prompt, a window over the chat: each showing marks the answer guard ([OverChat]), and a change of kind (a
 * new window); a new token for the same kind (a reworded Delete confirmation) is the same window and does not.
 */
@Composable
internal fun PromptOverChat(prompt: Prompt, actions: PromptActions) {
    OverChat(LocalOverlays.current, prompt.kind)
    PromptHost(prompt, actions)
}

/** The chat bar's drawer button: a 20 dp glyph in a 40 dp box, 48 dp target. */
@Composable
internal fun DrawerButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    val gate = LocalChatGate.current // a press held while the drawer came out does nothing
    ApofisIconButton({ gate(onClick) }, contentDescription = stringResource(R.string.drawer_open), modifier, visualSize = 40.dp) {
        Icon(painterResource(R.drawable.lucide_menu), contentDescription = null, Modifier.size(20.dp))
    }
}

/** The chat bar's New chat button, through the chat's action gate; on a never-created empty chat, the temporary toggle. */
@Composable
internal fun NewChatButton(state: NewChatState = NewChatState.NEW, onNewChat: () -> Unit) {
    val gate = LocalChatGate.current
    val label = when (state) {
        NewChatState.NEW -> R.string.drawer_new_chat
        NewChatState.TEMPORARY_OFF -> R.string.chat_temporary_on
        NewChatState.TEMPORARY_ON -> R.string.chat_temporary_off
    }
    ApofisIconButton(onClick = { gate(onNewChat) }, contentDescription = stringResource(label)) {
        Icon(
            painterResource(if (state == NewChatState.NEW) R.drawable.lucide_square_pen else R.drawable.lucide_message_square_dashed),
            contentDescription = null,
            Modifier.size(20.dp),
            tint = if (state == NewChatState.TEMPORARY_ON) MaterialTheme.colorScheme.primary else LocalContentColor.current,
        )
    }
}

/**
 * The drawer's actions with selection that also closes [drawer] (and runs [onSelected]): every row, archived ones too.
 * The gesture never selects; only this does.
 */
internal fun closingOnSelect(delegate: DrawerActions, drawer: PushDrawerState, scope: CoroutineScope, onSelected: () -> Unit): DrawerActions =
    object : DrawerActions by delegate {
        override fun onSelect(key: String) {
            delegate.onSelect(key)
            onSelected()
            scope.launch { drawer.close() }
        }
    }

/** The drawer of [conn], held by [owner]; the same instance wherever it is asked for. */
@Composable
internal fun drawerOf(container: AppContainer, conn: Connected, owner: ViewModelStoreOwner, now: () -> Long = System::currentTimeMillis): DrawerViewModel {
    val prefs = container.preferences
    val app = LocalContext.current.applicationContext
    return viewModel(viewModelStoreOwner = owner) {
        productionDrawer(conn, prefs.lastChat, { if (conn.isOpen) prefs.lastChat = it }, container.online, { app.getString(R.string.chat_conversation) }, now)
    }
}
