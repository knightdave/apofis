package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Scaffold
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import pl.rycerz.apofis.ui.drawer.chatTitle
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.ui.input.pointer.pointerInput
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import pl.rycerz.apofis.ui.theme.backdropSource
import pl.rycerz.apofis.ui.theme.rememberBackdropState
import pl.rycerz.apofis.ui.theme.transparent
import pl.rycerz.apofis.ui.theme.ApofisDialog
import pl.rycerz.apofis.ui.theme.LocalChatFontScale
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import pl.rycerz.apofis.ui.theme.BackdropState
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.key
import androidx.compose.ui.keepScreenOn
import pl.rycerz.apofis.chat.SendState
import androidx.compose.runtime.saveable.rememberSaveable
import pl.rycerz.apofis.chat.Command
import kotlin.math.ceil
import kotlinx.coroutines.launch
import pl.rycerz.apofis.R
import pl.rycerz.apofis.chat.ComposeError
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.chat.Parsed
import pl.rycerz.apofis.chat.parseCommand
import pl.rycerz.apofis.images.ImageLimits
import pl.rycerz.apofis.chat.UnsentText
import pl.rycerz.apofis.chat.UserMessage
import java.time.LocalDate
import java.time.ZoneId
import pl.rycerz.apofis.speech.SpeechPhase
import pl.rycerz.apofis.speech.SpeechState
import pl.rycerz.apofis.ui.settings.SpeechSheet
import pl.rycerz.apofis.ui.settings.SpeechUse
import pl.rycerz.apofis.ui.theme.wash
import pl.rycerz.apofis.ui.image.ImageViewer
import pl.rycerz.apofis.ui.image.LocalImageOpen
import pl.rycerz.apofis.ui.image.ViewerImage
import pl.rycerz.apofis.ui.image.ViewerImageSaver

/**
 * The chat: the message list fills the screen under a transparent top bar (title and status line) and the bottom area
 * (notes and the composer). Stateless: [state] comes from [ChatViewModel], which also implements [actions].
 * [onOpenConnection] is called when the user taps a rejected key; [onRetryLoad] when the chat could not be opened
 * ([StatusLine.LOAD_FAILED]) and the user asks to try again. [zone] and [today] label the date separators.
 */
@Composable
fun ChatScreen(
    state: ChatUiState,
    actions: ChatActions,
    onOpenConnection: () -> Unit,
    modifier: Modifier = Modifier,
    onRetryLoad: () -> Unit = {},
    navigationIcon: @Composable () -> Unit = {},
    appBarActions: @Composable RowScope.() -> Unit = {},
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
    listState: LazyListState = rememberLazyListState(),
    enterToSend: Boolean = false, // Return sends (the setting); off, it starts a new line
    dragArea: Modifier = Modifier, // where a horizontal drag may start (the push drawer): the top bar and the transcript, never the composer
    covered: Boolean = false, // the drawer covers the chat and owns Back (for composition)
    chatFontScale: Float = 1f, // the chat text size setting: the conversation transcript
) {
    val scope = rememberCoroutineScope()
    var detail by remember { mutableStateOf<StepSubject?>(null) } // the tool step shown in the sheet, fixed when opened
    val uriHandler = LocalUriHandler.current
    var linkFailed by remember { mutableStateOf(false) } // shown until the next send or the next link that opens
    var viewer by rememberSaveable(stateSaver = ViewerImageSaver) { mutableStateOf<ViewerImage?>(null) } // the open image
    // The request sits at the bottom; a same-id request with a new generation is a new request and is revealed again.
    val pending = state.live?.pending?.let { RequestRef(it.requestId, it.executionGeneration) }
    LaunchedEffect(pending) { if (pending != null) listState.animateScrollToItem(0) }
    val follow = rememberFollow(listState)
    val backdrop = rememberBackdropState()
    var barHeight by remember { mutableIntStateOf(0) } // the top bar, with the status inset
    var bottomContent by remember { mutableIntStateOf(0) } // the bottom area without the larger of keyboard and navigation bar, px
    // The editor grown to the available height; the chat never changes under this screen. Not saved: it resets on recreation.
    var expanded by remember { mutableStateOf(false) }
    BackHandler(enabled = expanded && !covered) { expanded = false } // collapses before Back leaves the chat
    val openImage: (ViewerImage) -> Unit = remember { { image -> viewer = image } } // one instance: a new one recomposes the rows
    val selection = remember { ActiveConversationSelection() }
    val selected = selection.takeIf { it.hasSelection }
    BackHandler(enabled = selected != null && !covered) { selected?.clear() }
    // The photo picker, registered here: its result goes to the actions current when it arrives.
    val one = rememberLauncherForActivityResult(remember { PickVisualMedia() }) { uri -> uri?.let { actions.onImagesPicked(listOf(it)) } }
    val left = ImageLimits.MAX_IMAGES - state.images.size // every entry counts, failed and processing ones too
    val many = rememberLauncherForActivityResult(remember(left) { PickMultipleVisualMedia(left.coerceAtLeast(2)) }) { actions.onImagesPicked(it) }
    val attach = {
        val request = PickVisualMediaRequest(PickVisualMedia.ImageOnly)
        // A launch that fails (no picker on the device) does nothing.
        when {
            left >= 2 -> runCatching { many.launch(request) }
            left == 1 -> runCatching { one.launch(request) }
            else -> actions.onImagesLimit()
        }
        Unit
    }

    CompositionLocalProvider(
        LocalConversationSelection provides selection, LocalImageOpen provides openImage, LocalAttachments provides actions.attachments,
    ) {
        BoxWithConstraints(
            modifier.dismissSelectionOnTap(selected.takeUnless { covered }).then(if (state.reading?.active == true) Modifier.keepScreenOn() else Modifier).fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("chat.key:${state.sessionKey}").semantics { isTraversalGroup = true }, // the end-to-end tests read the open chat's key here
        ) {
            val density = LocalDensity.current
            // The status inset is the system's: reserved at the top whether the bar is shown or not. The band is what it
            // leaves above the keyboard or navigation inset; a low one has no bar.
            val status = with(density) { WindowInsets.statusBars.getTop(this).toDp() }
            val band = maxHeight - status - with(density) { WindowInsets.ime.union(WindowInsets.navigationBars).getBottom(this).toDp() }
            val barShown = band >= LOW_BAND
            // Like a scaffold does: the bars are measured first, so the list's padding never lags a frame behind them.
            Scaffold(
                topBar = {
                    if (barShown) {
                        ChatTopBar(
                            chatTitle(state.sessionKey, state.title, state.readOnly), state.status, state.host, state.readOnly,
                            onOpenConnection, onRetryLoad, navigationIcon,
                            actions = {
                                // The reply's own button may be scrolled away, or gone while the next message is answered.
                                if (state.reading?.active == true) {
                                    ApofisIconButton(actions::onReadStop, stringResource(R.string.read_stop), visualSize = 24.dp) {
                                        Icon(painterResource(R.drawable.lucide_volume_x), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                                    }
                                }
                                appBarActions()
                            },
                            modifier = Modifier.onSizeChanged { barHeight = it.height }.then(dragArea).blockTouchesBelow().coverForAccessibility(order = -1f),
                        )
                    }
                },
                bottomBar = {
                    if (state.readOnly) { // no message field: the list ends above the navigation bar
                        Box(Modifier.testTag("chat.bottom").navigationBarsPadding()) {
                            if (linkFailed) Box(Modifier.background(MaterialTheme.colorScheme.surface)) { NoteLine(R.string.settings_link_no_app, oneLine = true) }
                        }
                    } else {
                        ChatBottom(
                            state, actions, backdrop, band,
                            bar = if (barShown) (with(density) { barHeight.toDp() } - status).coerceAtLeast(0.dp) else 0.dp,
                            expanded = expanded,
                            onExpandedChange = { expanded = it },
                            linkFailed = linkFailed,
                            onSent = { toEnd ->
                                linkFailed = false
                                if (toEnd) {
                                    follow.following = true
                                    scope.launch { listState.scrollToItem(0) } // ends a fling that is still running
                                }
                            },
                            enterToSend = enterToSend,
                            onAttach = attach,
                            modifier = Modifier.onSizeChanged { bottomContent = it.height },
                        )
                    }
                },
                containerColor = Color.Transparent,
                contentColor = LocalContentColor.current,
                contentWindowInsets = WindowInsets.statusBars,
            ) { bars ->
                val top = bars.calculateTopPadding()
                val bottom = bars.calculateBottomPadding()
                val surface = MaterialTheme.colorScheme.surface
                if (state.status == StatusLine.LOAD_FAILED) {
                    Uncovered(top, bottom, fullScreen = false, dragArea) {
                        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            // With room, the text and Retry. With less, the title's own retry stays while the bar is shown;
                            // with the bar hidden, a compact Retry alone wherever its 48 dp target fits. Below that nothing:
                            // a control in a viewport too small to reach would only promise a tap that cannot happen.
                            if (maxHeight >= 96.dp) {
                                Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(stringResource(R.string.chat_load_failed_text), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                                    WashTextButton(R.string.chat_load_retry, onRetryLoad)
                                }
                            } else if (!barShown && maxHeight >= 48.dp) {
                                WashTextButton(R.string.chat_load_retry, onRetryLoad)
                            }
                        }
                    }
                } else {
                    val sides = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal).asPaddingValues()
                    val direction = LocalLayoutDirection.current
                    val padding = PaddingValues(
                        start = sides.calculateStartPadding(direction),
                        end = sides.calculateEndPadding(direction),
                        top = top + 8.dp,
                        bottom = bottom + 8.dp,
                    )
                    Uncovered(top, bottom, fullScreen = true, dragArea) {
                        Box(propagateMinConstraints = true) { // the list keeps the whole screen; the skeleton lies over it
                            CompositionLocalProvider(LocalChatFontScale provides chatFontScale) {
                                MessageList(
                                    state.items,
                                    state.live,
                                    state.notes,
                                    state.answering,
                                    actions,
                                    onCancel = { it.idempotencyKey?.let(actions::onCancel) },
                                    onStep = { step -> detail = step },
                                    listState = listState,
                                    contentPadding = padding,
                                    zone = zone,
                                    today = today,
                                    modifier = Modifier
                                        .backdropSource(backdrop, surface)
                                        .drawWithContent {
                                            drawContent()
                                            if (!barShown) drawRect(surface, size = Size(size.width, top.toPx())) // no text among the status icons
                                            if (state.readOnly) return@drawWithContent // no composer to fade behind
                                            // Inside the source, so the sharp list and any blurred sample of it both fade. Clear where
                                            // the last row rests (8 dp above the bottom area), opaque at the composer card's bottom
                                            // edge (above the insets and the card's outer margin, Composer.kt) and below it: text
                                            // and controls at the bottom are never washed out, text passing behind the composer fades.
                                            val area = bottom.roundToPx()
                                            val rest = size.height - area - 8.dp.toPx()
                                            val edge = size.height - (area - bottomContent) - COMPOSER_MARGIN.toPx()
                                            if (edge > rest) {
                                                drawRect(Brush.verticalGradient(0f to surface.transparent(), 1f to surface, startY = rest, endY = edge), Offset(0f, rest), Size(size.width, edge - rest))
                                            }
                                            drawRect(surface, Offset(0f, edge), Size(size.width, size.height - edge))
                                        },
                                    onLink = { url -> linkFailed = runCatching { uriHandler.openUri(url) }.isFailure },
                                    liveItem = state.liveItem,
                                    onApplied = follow::pin,
                                    canRead = state.voices.any,
                                    reading = state.reading,
                                )
                            }
                            // The first fetch of a chat with no stored rows, over the still empty list (shown without a delay).
                            if (state.firstLoad && state.items.isEmpty() && state.liveItem == null) {
                                // Clipped above the line where the list's last row rests: in a short window (landscape, the
                                // keyboard, the expanded editor) no bar draws under or around the composer.
                                ChatSkeleton(
                                    Modifier
                                        .padding(
                                            start = padding.calculateStartPadding(direction) + 16.dp,
                                            end = padding.calculateEndPadding(direction) + 16.dp,
                                            top = top + 24.dp,
                                            bottom = padding.calculateBottomPadding(),
                                        )
                                        .clipToBounds(),
                                )
                            }
                        }
                    }
                    // The scroll button, only where its 48 dp target fits in the uncovered band: otherwise not composed at
                    // all, so a button that kept keyboard focus gives it up and no key reaches it; it returns unfocused.
                    BoxWithConstraints(Modifier.fillMaxSize().padding(top = top, bottom = bottom)) {
                        if (maxHeight >= 48.dp) {
                            ScrollToBottomButton(
                                visible = follow.buttonVisible,
                                backdrop = backdrop,
                                onClick = {
                                    follow.dismissed = true
                                    scope.launch { listState.animateScrollToItem(0) }
                                },
                                // The 28 dp circle sits 12 dp from the end and 12 dp above the bottom area; its 48 dp target
                                // extends 10 dp around it. The 2 dp gap under the target shrinks first.
                                Modifier.align(Alignment.BottomEnd)
                                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                                    .padding(end = 2.dp, bottom = minOf(2.dp, maxHeight - 48.dp)),
                            )
                        }
                    }
                }
            }
            // Just below the bar, above everything, so neither the bar nor the composer ever covers it.
            RunEndAnnouncer(state.live?.runId, Modifier.align(Alignment.TopCenter).padding(top = if (barShown) with(density) { barHeight.toDp() } else status))
        }
    }

    state.confirmCancel?.let { id ->
        // The dialog follows its own row: it rewords once a request may have gone out, and closes once the row is
        // gone or has started sending. Confirm says which wording was shown; the view model deletes only if it still holds.
        val row = state.items.asReversed().firstOrNull { it is UserMessage && it.idempotencyKey == id } as UserMessage?
        val open = row != null && (row.state == SendState.QUEUED || row.state == SendState.FAILED)
        LaunchedEffect(id, open) { if (!open) actions.onDismissCancel(id) }
        if (open) {
            key(id) {
                val attempted = row.attempted
                ConfirmDialog(
                    title = R.string.chat_cancel_title,
                    text = if (attempted) R.string.chat_cancel_text_attempted else R.string.chat_cancel_text,
                    quote = row.text,
                    confirm = R.string.chat_cancel_confirm,
                    dismiss = R.string.chat_keep,
                    onConfirm = { actions.onConfirmCancel(id, mayHaveSentShown = attempted) },
                    onDismiss = { actions.onDismissCancel(id) },
                    destructive = true,
                )
            }
        }
    }
    state.confirmDiscard?.let { unsent ->
        key(unsent.id) {
            ConfirmDialog(
                title = R.string.chat_discard_title,
                text = if (unsent.images.isEmpty()) R.string.chat_discard_text else R.string.chat_discard_text_images,
                quote = unsent.text,
                confirm = R.string.chat_unsent_discard,
                dismiss = R.string.chat_keep,
                onConfirm = { actions.onConfirmDiscard(unsent.id) },
                onDismiss = actions::onDismissDiscard,
                destructive = true,
            )
        }
    }
    state.confirmRetry?.let { message ->
        val key = message.idempotencyKey ?: return@let
        key(key) { // a dialog for another message is a new dialog, never the old one with a swapped subject
            ConfirmDialog(
                title = R.string.chat_retry_title,
                text = R.string.chat_retry_text,
                quote = message.text,
                confirm = R.string.chat_retry_confirm,
                dismiss = R.string.cancel,
                onConfirm = { actions.onConfirmRetry(key) },
                onDismiss = { actions.onDismissRetry(key) },
            )
        }
    }
    detail?.let { subject ->
        // Looked up on every change, so full arguments and the result show as soon as they exist; closes once gone.
        val found = findStep(state.items, state.liveItem, subject)
        LaunchedEffect(found == null) { if (found == null) detail = null }
        found?.let {
            ToolDetailSheet(it.first, it.second, onDismiss = { detail = null })
        }
    }
    viewer?.let { image ->
        ImageViewer(image, onClose = { viewer = null })
    }
    when (val sheet = state.sheet) {
        is ChoiceSheet.Model -> ModelSheet(sheet, state.choice, actions::pickModel, { actions.pickReasoning(it, close = false) }, actions::openModelSheet, actions::closeSheet)
        ChoiceSheet.Speech -> SpeechSheet(SpeechUse.WRITE, state.ways, actions::pickSpeechWay, actions::closeSheet)
        is ChoiceSheet.Voice -> SpeechSheet(SpeechUse.READ, state.voices, { actions.pickVoiceWay(it, sheet.reply) }, actions::closeSheet)
        ChoiceSheet.Reasoning -> ReasoningSheet(state.choice, state.models, { actions.pickReasoning(it) }, actions::closeSheet)
        null -> {}
    }
}

/** The notes, the slash palette and the composer, in the [band] above the keyboard under a top bar [bar] high. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatBottom(
    state: ChatUiState,
    actions: ChatActions,
    backdrop: BackdropState,
    band: Dp,
    bar: Dp,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    linkFailed: Boolean,
    onSent: (toEnd: Boolean) -> Unit,
    enterToSend: Boolean,
    onAttach: () -> Unit,
    modifier: Modifier,
) {
    val loadFailed = state.status == StatusLine.LOAD_FAILED
    val mode = if (loadFailed) ComposerMode.SEND_DISABLED else state.composer
    val runId = state.live?.runId
    val model = remember(state.choice, state.models) { modelLabel(state.choice, state.models) }
    val scanned = remember(state.draft) { scanPalette(state.draft) } // once per draft, never per streamed update
    // The bar stays until a spoken message is stored, so its words do not flash up in the field on their way out.
    val held = remember { arrayOfNulls<Pair<SpeechState, String>>(1) } // not state: the bar drawn last
    if (state.speech != null) held[0] = state.speech to state.draft else if (!state.sending || state.answer != null) held[0] = null
    val spoken = held[0]
    val matches = if (expanded || state.sending || loadFailed || spoken != null) emptyList() else scanned
    val fieldFocus = remember { FocusRequester() } // a row run or filled from a keyboard leaves; the field takes focus
    val speak = rememberSpeak(actions)
    var toField by remember { mutableStateOf(false) } // the spoken words are to be typed on: the field gets the focus once they are there
    LaunchedEffect(state.speech == null) {
        if (state.speech != null || !toField) return@LaunchedEffect
        toField = false
        if (state.composerNote == null) fieldFocus.requestFocus()
    }
    // Stop takes the place of Send or the microphone, and Answer comes with its question: they count from when they appeared.
    val asked = state.answer?.takeIf { mode == ComposerMode.ANSWER }?.question
    val settled = rememberSettled(mode == ComposerMode.STOP, runId, asked, spoken == null)
    var focused by remember { mutableStateOf(false) }
    val status = WindowInsets.statusBars
    // In a short band the palette gives way first, then what the composer can spare, then the transcript's 64 dp: those
    // go to the palette while it is wanted, or there would be no whole row of it.
    val notice = if (state.unsent != null) 54.dp else 0.dp // the unsent entry's row
    fun limit(band: Dp) = (band - bar - if (matches.isNotEmpty()) 0.dp else 64.dp).coerceAtLeast(minOf(band, 48.dp + notice))
    val height = limit(band)
    // The composer's second line is judged by the height once a moving keyboard stands still, under the notes.
    var notes by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val rising = with(density) { (WindowInsets.imeAnimationTarget.getBottom(this) - WindowInsets.ime.getBottom(this)).coerceAtLeast(0).toDp() }
    val room = height - rising - with(density) { notes.toDp() } - if (matches.isEmpty()) 0.dp else 48.dp
    Column(
        Modifier
            .fillMaxWidth()
            .testTag("chat.bottom")
            .onFocusChanged { focused = it.hasFocus }
            .blockTouchesBelow()
            .coverForAccessibility(order = 1f)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .navigationBarsPadding()
            .imePadding() // max(keyboard, navigation bar), applied once
            .then(modifier)
            // Measured, not composed: a frame that draws before the recomposition still leaves the composer its room.
            .layout { measurable, constraints ->
                val most = limit((constraints.maxHeight - status.getTop(this)).toDp()).roundToPx()
                val placeable = measurable.measure(constraints.copy(maxHeight = most.coerceIn(constraints.minHeight, constraints.maxHeight)))
                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            },
    ) {
        // Notes keep a backing of their own over scrolled text, and scroll when taller than what the field's line leaves.
        // The unsent entry comes first, so its row is the one a short window shows.
        Column(
            Modifier
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    val most = (constraints.maxHeight - 48.dp.roundToPx()).coerceAtLeast(0) // never the field's line
                    val placeable = measurable.measure(constraints.copy(maxHeight = most))
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                }
                .semantics { traversalIndex = -2f }
                .testTag("chat.notes")
                .onSizeChanged { notes = it.height }
                .background(MaterialTheme.colorScheme.surface)
                .verticalScroll(rememberScrollState()),
        ) {
            state.unsent?.let { UnsentNotice(it, actions::onPutBack, actions::onDiscardUnsent, putBackEnabled = state.answer == null) }
            state.composerNote?.let { ComposerNoteLine(it) }
            if (linkFailed) NoteLine(R.string.settings_link_no_app, oneLine = true)
        }
        // Measured after the composer: the palette has what it leaves, at most 4.5 rows of SheetRow's metrics (48 dp,
        // or one bodyLarge line and 24 dp of padding) with its 1 dp borders, and half the band.
        if (matches.isNotEmpty()) {
            val line = with(density) { ceil(lineHeightPx(MaterialTheme.typography.bodyLarge)).toDp() }
            SlashPalette(
                matches,
                model.name ?: stringResource(R.string.model_default),
                onRun = { c -> if (actions.onCommand(c, runId)) fieldFocus.requestFocus() },
                onFill = { c ->
                    actions.onDraftChange(state.draft, "/${c.word} ")
                    fieldFocus.requestFocus()
                },
                modifier = Modifier
                    .weight(1f, fill = false)
                    .layout { measurable, constraints -> // less than a row is no list
                        val list = measurable.measure(constraints)
                        val shown = list.height >= 48.dp.roundToPx()
                        layout(list.width, if (shown) list.height else 0) { if (shown) list.place(0, 0) }
                    }
                    .padding(horizontal = MARGIN_X)
                    .heightIn(max = minOf(maxOf(48.dp, line + 24.dp) * 4.5f + 2.dp, band / 2))
                    .fillMaxWidth()
                    .semantics { traversalIndex = -2f },
                stopRun = runId, // the run a Stop row stops: the one drawn, as the Stop button's
            )
        }
        Composer(
            state.draft,
            mode,
            actions::onDraftChange,
            onSend = {
                // The holder decides at dispatch time.
                val accepted = !loadFailed && actions.onSendClick(runId, state.answer?.question) // the drawn run and field
                // The list goes to the end only for what stores a row: not for another command or an answer.
                val command = (parseCommand(state.draft) as? Parsed.Run)?.command
                if (accepted) onSent(command?.let { it == Command.STEER || it == Command.QUEUE } ?: (state.answer == null))
                accepted
            },
            onStop = { runId?.let(actions::onStopClick) }, // the run drawn, not whatever runs at tap time
            busy = state.sending,
            enterToSend = enterToSend,
            expanded = expanded,
            onExpandedChange = onExpandedChange,
            backdrop = backdrop,
            settled = settled,
            images = state.images,
            attachEnabled = !state.sending && !loadFailed && state.sessionKey.isNotEmpty() && state.answer == null,
            onAttach = onAttach,
            onRemoveImage = actions::onRemoveImage,
            focusRequester = fieldFocus,
            focused = focused,
            model = model.takeIf { !loadFailed && state.sessionKey.isNotEmpty() },
            onModel = actions::openModelSheet,
            onTyping = actions::loadModels,
            low = band < LOW_BAND,
            room = room,
            onSpeak = if (!state.ways.any) null else {
                {
                    onExpandedChange(false)
                    speak()
                }
            },
            bar = spoken?.let { (speech, draft) ->
                {
                    SpeechBar(
                        speech, draft, actions.speechWave,
                        onDrop = {
                            toField = false
                            actions.onSpeechDrop()
                        },
                        onDone = { send ->
                            toField = !send
                            if (send) onSent(true) // the message follows once its words are there
                            actions.onSpeechDone(send, runId)
                        },
                        onRetry = actions::onSpeechRetry,
                        // Not while it waits for the user.
                        modifier = if (speech.phase == SpeechPhase.LISTENING || speech.phase == SpeechPhase.WORKING) Modifier.keepScreenOn() else Modifier,
                    )
                }
            },
        )
    }
}

@Composable
private fun ComposerNoteLine(note: ComposerNote) = NoteLine(
    when (note.kind) {
        NoteKind.REMOVED_MAY_HAVE_SENT -> R.string.chat_note_removed_may_have_sent
        NoteKind.CANCEL_TOO_LATE -> R.string.chat_note_cancel_too_late
        NoteKind.IMAGE_FAILED -> R.string.chat_image_failed
        NoteKind.IMAGES_LIMIT -> R.string.chat_images_limit
        NoteKind.IMAGES_TOO_LARGE -> R.string.chat_images_too_large
        NoteKind.SHARE_TOO_MANY -> R.string.share_too_many
        NoteKind.SHARE_IMAGES_FAILED -> R.string.share_images_failed
        NoteKind.SHARE_TEXT_CUT -> R.string.share_text_cut
        NoteKind.CMD_UNKNOWN -> R.string.cmd_unknown
        NoteKind.CMD_NO_TEXT -> R.string.cmd_no_text
        NoteKind.CMD_NOTHING_RUNNING -> R.string.cmd_nothing_running
        NoteKind.CMD_NEEDS_TEXT -> R.string.cmd_needs_text
        NoteKind.CMD_STEER_NO_IMAGES -> R.string.cmd_steer_no_images
        NoteKind.CMD_TITLE_REFUSED -> R.string.cmd_title_refused
        NoteKind.FAST_ON -> R.string.fast_on
        NoteKind.FAST_OFF -> R.string.fast_off
        NoteKind.TEMPORARY_NOT_DELETED -> R.string.chat_temporary_not_deleted
        NoteKind.SPEECH_NOTHING -> R.string.speech_nothing
        NoteKind.SPEECH_FAILED -> R.string.speech_failed
        NoteKind.SPEECH_NOT_SET_UP -> R.string.speech_not_set_up
        NoteKind.MIC_BUSY -> R.string.mic_busy
        NoteKind.MIC_DENIED -> R.string.mic_denied
    },
    arg = note.arg,
)

/**
 * A note above the composer; [oneLine] keeps it to one line (the full text stays readable to accessibility). [arg]
 * fills the string's one argument, when it takes one.
 */
@Composable
private fun NoteLine(text: Int, oneLine: Boolean = false, arg: String? = null) {
    val full = if (arg != null) stringResource(text, arg) else stringResource(text)
    Text(
        full,
        Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite; contentDescription = full },
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = if (oneLine) 1 else Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * Text a send could not store, or an answer whose question expired: the reason, the start of the text, and Put back /
 * Discard. Put back is disabled while [putBackEnabled] is false (the field shows an answer, the draft is set aside).
 */
@Composable
private fun UnsentNotice(unsent: UnsentText, onPutBack: () -> Unit, onDiscard: () -> Unit, putBackEnabled: Boolean) {
    val reason = when (unsent.error) {
        ComposeError.NOT_STORED -> R.string.chat_unsent_not_stored
        ComposeError.ANSWER_EXPIRED -> R.string.chat_unsent_answer_expired
    }
    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp).padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text(stringResource(reason), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
            Text(
                unsent.text,
                style = MaterialTheme.typography.labelMedium,
                fontStyle = FontStyle.Italic,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        WashTextButton(R.string.chat_unsent_put_back, onPutBack, enabled = putBackEnabled)
        WashTextButton(R.string.chat_unsent_discard, onDiscard)
    }
}

@Composable
private fun ConfirmDialog(title: Int, text: Int, quote: String, confirm: Int, dismiss: Int, onConfirm: () -> Unit, onDismiss: () -> Unit, destructive: Boolean = false) {
    ApofisDialog(stringResource(title), stringResource(confirm), onConfirm, stringResource(dismiss), onDismiss, destructive) {
        Column {
            // The message itself, so a dialog for another message is visibly another dialog.
            Text(quote, style = MaterialTheme.typography.bodyMedium, fontStyle = FontStyle.Italic, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text(stringResource(text), Modifier.padding(top = 12.dp))
        }
    }
}

@Composable
internal fun WashTextButton(label: Int, onClick: () -> Unit, enabled: Boolean = true) {
    val source = remember { MutableInteractionSource() }
    TextButton(onClick = onClick, Modifier.wash(source, ButtonDefaults.textShape), enabled = enabled, interactionSource = source) { Text(stringResource(label)) }
}

/**
 * The part of the screen the bars leave uncovered, between [top] and [bottom]. With [fullScreen] the content keeps the
 * whole screen (the list draws under the bars) but its parent spans only the uncovered part, so whatever lies under the
 * bars gets no accessibility focus (semantic bounds are clipped to the parent; touches are stopped by the bars
 * themselves); otherwise the content is laid out inside it.
 */
@Composable
private fun Uncovered(top: Dp, bottom: Dp, fullScreen: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content, Modifier.offset(y = top).then(modifier)) { measurables, constraints ->
        val above = top.roundToPx()
        val height = (constraints.maxHeight - above - bottom.roundToPx()).coerceAtLeast(0)
        val full = Constraints.fixed(constraints.maxWidth, constraints.maxHeight)
        val placeable = measurables.single().measure(if (fullScreen) full else Constraints.fixed(constraints.maxWidth, height))
        layout(constraints.maxWidth, height) { placeable.place(0, if (fullScreen) -above else 0) }
    }
}

/**
 * An opaque overlay hides from accessibility what lies under it: Compose leaves out of the tree the parts of nodes
 * covered by an "important" node drawn above them. A blank pane title makes this container important without making it
 * focusable or read; its own buttons and texts stay separate nodes.
 */
private fun Modifier.coverForAccessibility(order: Float) = semantics {
    paneTitle = ""
    isTraversalGroup = true // so the index orders the container's controls as one unit, not one by one by position
    traversalIndex = order // read top to bottom: the bar (-1), the list (0), the bottom area (1), whatever the drawing order
}

/**
 * Makes this opaque overlay a hit-test target, so a touch on its blank parts stops here and never reaches the list
 * drawn underneath (Compose tests lower siblings only when no higher one is hit). Nothing is consumed: the overlay's
 * own buttons and fields still get their touches.
 */
private fun Modifier.blockTouchesBelow() = pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
