package xyz.rycerz.apofis.ui.chat

import android.content.Context
import android.content.ContextWrapper
import android.view.textclassifier.TextClassificationContext
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.createCoroutineUnintercepted
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import xyz.rycerz.apofis.R
import xyz.rycerz.apofis.sync.OtherAdmission
import xyz.rycerz.apofis.sync.OtherReadSource
import xyz.rycerz.apofis.sync.OtherRef
import xyz.rycerz.apofis.ui.image.LocalImageOpen
import xyz.rycerz.apofis.ui.image.LocalImageStore
import xyz.rycerz.apofis.ui.image.LocalThumbCache
import xyz.rycerz.apofis.ui.theme.ApofisIconButton
import xyz.rycerz.apofis.ui.theme.LocalChatFontScale

/** The reader page over the own chat: which Other is read, if any. One per connection (ChatRoute remembers it by connection), never saved. */
@Stable
class ReaderNav {
    /** One opening of the page: its handle and its lifetime, which open and close end before the composition is disposed. */
    class Page internal constructor(val ref: OtherRef, internal val life: ReadLife)

    var reading by mutableStateOf<Page?>(null)
        private set

    /** Opens the page of [ref]; ChatRoute calls it only after a current decision. Ends an earlier page's lifetime first. */
    fun open(ref: OtherRef) {
        reading?.life?.end()
        reading = Page(ref, ReadLife())
    }

    /** Back, a notification tap or a share: ends the page's lifetime synchronously, then removes the page. */
    fun close() {
        reading?.life?.end()
        reading = null
    }
}

/**
 * The page of [page], with a view model store of its own: every way the page leaves the composition (Back, a notification
 * tap, the route replaced, the activity recreated) ends its lifetime and clears the store, which clears the view model and
 * cancels every read. The page's lifetime alone decides, whatever a store provider would keep across a configuration change.
 */
@Composable
internal fun OtherReaderPage(page: ReaderNav.Page, admission: OtherAdmission, source: OtherReadSource, online: Flow<Boolean>, chatFontScale: Float, onBack: () -> Unit) {
    val store = remember { ViewModelStore() }
    DisposableEffect(store) {
        onDispose {
            page.life.end()
            store.clear()
        }
    }
    val owner = remember(store) { object : ViewModelStoreOwner { override val viewModelStore = store } }
    val vm = viewModel(viewModelStoreOwner = owner) { OtherReaderViewModel(page.ref, admission, source, online, life = page.life) }
    OtherReaderScreen(vm.state.collectAsState().value, onBack, vm::retry, chatFontScale = chatFontScale, currentState = vm::actionState)
}

/**
 * Every capability local a parent may provide, shadowed for the reader: no attachment
 * capability, image store, thumbnail cache, viewer or saved-state registry from any parent. The real shell uses it, and
 * OtherReaderTest reads its effective locals from a child under non-null sentinel parents.
 */
@Composable
internal fun ReaderLocals(chatFontScale: Float, content: @Composable () -> Unit) = CompositionLocalProvider(
    LocalAttachments provides null, LocalImageStore provides null, LocalThumbCache provides null, LocalImageOpen provides null,
    LocalSaveableStateRegistry provides null, LocalChatFontScale provides chatFontScale, content = content,
)

/**
 * The clipboard every Compose write of this page goes through (whole, block, table and file path Copy, and the stock selection
 * Copy of the toolbar, the copy key and the mouse menu). Each write is handed to [base] inside [commit], so it happens only while
 * this attempt is still shown with a live offer and an open page, ordered against the offer's retirement. A refused write throws
 * CancellationException: no caller shows or announces a Copy result for it, and the writing coroutine ends without failing its
 * parent. No reader route clears the clipboard, so a null entry is refused too.
 */
private class LiveClipboard(private val base: Clipboard, private val commit: (() -> Unit) -> Boolean) : Clipboard by base {
    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        var written = false
        if (clipEntry != null) commit { written = base.writeInPlace(clipEntry) }
        if (!written) throw CancellationException()
    }
}

/**
 * Runs this clipboard's write to its end on the calling thread, for a commit section that may not suspend; true when it
 * completed there. The platform clipboard of this Compose version writes in place (AndroidClipboardImpl.setClipEntry calls
 * ClipboardManager.setPrimaryClip with no suspension point). False for a write that suspends: a dispatch to another thread
 * is refused before it starts and a resumption after a suspension is dropped. Work a suspending block starts before it
 * suspends is not stopped, and a write enqueued elsewhere that reports success at once is not detected, so this is no guard
 * for a clipboard that writes asynchronously: a dependency change must re-check that the write is still synchronous. False
 * also for a cancellation of the write; any other exception of the write propagates.
 */
private fun Clipboard.writeInPlace(entry: ClipEntry): Boolean {
    var done = false
    suspend { setClipEntry(entry) }.createCoroutineUnintercepted(Continuation(InPlace) { result ->
        result.exceptionOrNull()?.let { if (it !is CancellationException) throw it }
        done = result.isSuccess
    }).resume(Unit)
    return done
}

/** The context of an in-place write: a cancelled job, and an interceptor that never resumes what suspended. */
private val InPlace: CoroutineContext = Job().apply { cancel() } +
    object : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor {
        override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> = Continuation(continuation.context) {}
    }

/**
 * The host context for the transcript, except that text classification answers from a manager of its own whose classifier and
 * sessions classify nothing: the stock selection then sends no text or range of this page to a system classifier, while every
 * other service (the clipboard above all), the resources and the window stay the host's. Null when this runtime gives no such
 * manager apart from the host's and the application's, or ignores what is set on it.
 */
private fun readerContext(host: Context): Context? = try {
    val own = host.createConfigurationContext(host.resources.configuration).getSystemService(TextClassificationManager::class.java)
    val shared = listOf(host, host.applicationContext).map { it.getSystemService(TextClassificationManager::class.java) }
    if (own == null || shared.any { it === own }) {
        null
    } else {
        own.setTextClassifier(TextClassifier.NO_OP)
        own.setTextClassificationSessionFactory { TextClassifier.NO_OP }
        val probe = TextClassificationContext.Builder(host.packageName, TextClassifier.WIDGET_TYPE_TEXTVIEW).build()
        if (own.textClassifier !== TextClassifier.NO_OP || own.createTextClassificationSession(probe) !== TextClassifier.NO_OP) {
            null
        } else {
            object : ContextWrapper(host) {
                override fun getSystemService(name: String): Any? =
                    if (name == Context.TEXT_CLASSIFICATION_SERVICE) own else super.getSystemService(name)
            }
        }
    }
} catch (_: RuntimeException) {
    null
}

/**
 * The read-only shell: the header with the mark, then the state's body; the shared stored-message rendering, its Copy and its
 * in-place selection, and nothing else. No attachment capability, image store, thumbnail cache or viewer from any parent,
 * nothing of it in the saved state, and no system classification of its text. [currentState] is the page's state at action time.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OtherReaderScreen(
    state: ReaderUiState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
    chatFontScale: Float = 1f,
    currentState: () -> ReaderUiState = { state },
) {
    ReaderLocals(chatFontScale) {
        val uri = LocalUriHandler.current
        val clipboard = LocalClipboard.current
        val host = LocalContext.current
        val isolated = remember(host) { readerContext(host) } // null: this runtime cannot keep the text from a system classifier
        BackHandler(onBack = onBack)
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                TopAppBar(
                    title = {
                        Column(Modifier.semantics(mergeDescendants = true) { heading() }) {
                            Text(state.title.ifEmpty { stringResource(R.string.chat_conversation) }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(stringResource(R.string.chat_read_only), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    navigationIcon = {
                        ApofisIconButton(onClick = onBack, contentDescription = stringResource(R.string.back)) {
                            Icon(painterResource(R.drawable.lucide_arrow_left), contentDescription = null, Modifier.size(20.dp))
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                )
            },
        ) { padding ->
            when (val body = state.body) {
                ReaderBody.Loading -> ChatSkeleton(Modifier.padding(padding).padding(horizontal = 16.dp, vertical = 24.dp))
                ReaderBody.Offline -> ReaderNote(R.string.chat_status_offline, null, padding) // a lost connection retired the offer: no Retry
                ReaderBody.TooLarge -> ReaderNote(R.string.reader_too_long, null, padding)
                ReaderBody.Withdrawn -> ReaderNote(R.string.chat_load_failed_text, null, padding) // the existing generic text, no Retry
                is ReaderBody.Failed -> ReaderNote(failureText(body.reason), onRetry, padding)
                is ReaderBody.Shown -> if (isolated == null) {
                    ReaderNote(R.string.chat_load_failed_text, null, padding) // the transcript is not laid out where it could be classified
                } else key(body.tag) {
                    // Bound to this shown attempt: a new attempt or a withdrawal removes this subtree, and with it the list
                    // state, every selection with its handles and toolbar, the step index and the detail.
                    val stillShown = { body.tag.live && currentState().body === body }
                    // The one commit point of this attempt's effects: the lease's section orders each handoff against a
                    // retirement on a worker; the page lifetime and the shown body change only on Main, where every effect runs.
                    val effect: (() -> Unit) -> Boolean = { handoff ->
                        body.tag.lease.commit({ body.tag.life.isOpen && currentState().body === body }, handoff)
                    }
                    val selection = remember {
                        object : ActiveConversationSelection() {
                            override fun commit(handoff: () -> Unit) = effect(handoff)
                        }
                    }
                    val selected = selection.takeIf { it.hasSelection }
                    BackHandler(enabled = selected != null) { selection.clear() } // Back clears a selection before it leaves, as in the own chat
                    var detail by remember { mutableStateOf<StepSubject?>(null) }
                    val steps = remember { StepIndex() }
                    val items = body.items
                    CompositionLocalProvider(
                        LocalClipboard provides remember(clipboard) { LiveClipboard(clipboard, effect) },
                        LocalConversationSelection provides selection,
                    ) {
                        // Only the transcript: every stock container under it classifies through this context's own manager.
                        CompositionLocalProvider(LocalContext provides isolated) {
                            MessageList(
                                items, live = null, notes = emptyMap(), answering = false, actions = Inert,
                                onCancel = {}, onStep = { if (stillShown()) detail = it }, listState = rememberLazyListState(), contentPadding = padding,
                                zone = zone, today = today,
                                modifier = Modifier
                                    .dismissSelectionOnTap(selected)
                                    // Copy and Select All only: no other app's text action and no classifier action on this page.
                                    .filterTextContextMenuComponents { it.key === TextContextMenuKeys.CopyKey || it.key === TextContextMenuKeys.SelectAllKey },
                                onLink = { url -> runCatching { effect { uri.openUri(url) } } }, // an explicit activation only; nothing is fetched (Markdown.kt safeUrl)
                                current = { if (stillShown()) items else emptyList() },
                            )
                        }
                        detail?.let { subject ->
                            val found = steps.find(items, subject)
                            if (found == null || !stillShown()) LaunchedEffect(subject) { detail = null } else ToolDetailSheet(found.step, live = false, onDismiss = { detail = null })
                        }
                    }
                }
            }
        }
    }
}

/** The one adapter the shared row rendering needs: it takes no action of any chat and never receives own actions. */
private object Inert : ChatActions

@Composable
private fun ReaderNote(@StringRes text: Int, onRetry: (() -> Unit)?, padding: PaddingValues) {
    Column(
        Modifier.fillMaxSize().padding(padding).padding(24.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(stringResource(text), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_load_retry)) }
    }
}

@StringRes
private fun failureText(reason: ReadFailure) = when (reason) {
    ReadFailure.UNREACHABLE -> R.string.chat_status_unreachable
    ReadFailure.KEY_REJECTED -> R.string.chat_status_key_rejected
    ReadFailure.SERVER -> R.string.chat_status_server_error
    ReadFailure.GONE -> R.string.chat_status_chat_gone
    ReadFailure.CHANGED -> R.string.chat_load_failed_text
}
