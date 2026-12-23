package pl.rycerz.apofis.ui.chat

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.ApprovalChoice
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.ModelOptions
import pl.rycerz.apofis.chat.Answer
import pl.rycerz.apofis.chat.AnswerSettle
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.Command
import pl.rycerz.apofis.chat.ComposerState
import pl.rycerz.apofis.chat.Parsed
import pl.rycerz.apofis.chat.Shown
import pl.rycerz.apofis.chat.parseCommand
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.DraftImage
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.chat.UnsentText
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.db.choice
import pl.rycerz.apofis.media.Attachments
import pl.rycerz.apofis.run.AnswerResult
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.sync.CancelResult
import pl.rycerz.apofis.sync.RetryResult
import pl.rycerz.apofis.sync.cleanTitle
import pl.rycerz.apofis.sync.takeCodePoints

data class ChatUiState(
    val sessionKey: String,
    val title: String, // empty: untitled, shown as "New chat"
    val status: StatusLine,
    val items: List<ChatItem>,
    val composer: ComposerMode,
    val draft: String,
    val host: String = "",
    val live: LiveReply? = null, // the run in progress: its pending approval or clarify, connection and status
    val notes: Map<RequestRef, AnswerNote> = emptyMap(), // by the answered request, kept until the next message is sent
    val answering: Boolean = false,
    val confirmRetry: UserMessage? = null, // the failed send whose retry waits for the user's consent
    val composerNote: ComposerNote? = null, // the composer's one note (the holder's): about the last send, cancel or photo
    val sending: Boolean = false, // a send is being stored; the send button is disabled meanwhile
    val confirmCancel: String? = null, // the idempotency key of the unsent message the user asked to remove
    val unsent: UnsentText? = null, // text a send could not store, in its own notice above the composer
    val confirmDiscard: UnsentText? = null, // the unsent entry the user asked to discard, while it is still the one shown
    val draftRevision: Long = 0, // the draft's revision: an edit is applied only on the revision it was typed on
    val loaded: Boolean = true, // false only before the stored transcript first arrives (items empty but not known empty)
    val choice: ChatModel = ChatModel(), // the chat's model choice, stored on this phone only
    val models: ModelOptions? = null, // the server's models as last read on this connection
    val sheet: ChoiceSheet? = null, // the model or reasoning sheet while it is open
    // From the moment an open decides to fetch the history of a chat with no stored rows until that fetch ends, the wait
    // for the repository's lock included (another request may hold it meanwhile).
    val firstLoad: Boolean = false,
    val images: List<DraftImage> = emptyList(), // the draft's photos, in pick order
    val storedSends: Long = 0, // sends of this view model whose row was stored: the screen pins the list on each
    val storedKey: String? = null, // the idempotency key of the latest of them: the pin waits until the transcript shows it
    val answer: Answer? = null, // the clarify answer the field shows instead of the draft (see [ComposerMode.ANSWER])
    val readOnly: Boolean = false, // the server takes no message here: there is no message field
)

/** The thinking levels offered: null is the server's default, "none" is Off; the ones every kind of model knows. */
val REASONING_LEVELS = listOf(null, "none", "low", "medium", "high", "xhigh", "max")

/** An open choice sheet. */
sealed interface ChoiceSheet {
    /**
     * [options]: the server's models, the last known ones until this sheet's own read answers; [failed]: none are known
     * and the read failed; [used]: the models this phone's chats used last. [id]: each open is its own sheet, so a second
     * open while the first is loading replaces it.
     */
    data class Model(val options: ModelOptions? = null, val failed: Boolean = false, val used: List<ChatModel> = emptyList(), val id: Any = Any()) : ChoiceSheet
    data object Reasoning : ChoiceSheet
}

/** A request Hermes waits on, by id and execution generation: a new generation is a different request. */
data class RequestRef(val requestId: String, val executionGeneration: Long)

/**
 * What came of an answer that was not sent. CHANGED names the request displayed right after the refusal
 * ([successor]); the note shows only with that request's block. [run]: for CHANGED, the run whose block the note
 * belongs to.
 */
data class AnswerNote(val result: AnswerResult, val successor: RequestRef? = null, val run: String? = null)

enum class StatusLine { IDLE, WORKING, QUEUED, OFFLINE, UNREACHABLE, KEY_REJECTED, SERVER_ERROR, CHAT_GONE, LOAD_FAILED }

/**
 * SEND_AFTER: a run is live and the draft holds a ready photo; it is sent after the reply (a photo never steers).
 * ANSWER: the live run asks a clarify question; the field edits its answer and the draft waits.
 */
enum class ComposerMode { SEND_DISABLED, SEND, STEER, STOP, SEND_AFTER, ANSWER }

/** Everything the chat screen can ask for; no-ops by default so previews and screenshots need no view model. */
interface ChatActions {
    /** [basedOnRevision]: [ChatUiState.draftRevision] of the state the field showed. */
    fun onDraftChange(text: String, basedOnRevision: Long) {}

    /**
     * Asks the draft holder to send the draft now, or runs it when it is a command line; true when it took it (nothing
     * to send, a send in flight or a refused command: false).
     */
    fun onSendClick(): Boolean = false

    /** [onSendClick] from the screen; [steerRun]: the run the Steer button was drawn for (a send steers only that run). */
    fun onSendClick(steerRun: String?): Boolean = onSendClick()

    /** [onSendClick] for the field the screen drew: refused unless the holder is still on [drawnRevision]. */
    fun onSendClick(steerRun: String?, drawnRevision: Long): Boolean = onSendClick(steerRun)

    /** A no-text command tapped in the palette, for the field ([drawnRevision]) and the run ([drawnRun]) the palette was drawn with: the same dispatch, claim, refusals and return value as [onSendClick]. */
    fun onCommand(command: Command, drawnRevision: Long, drawnRun: String?): Boolean = false
    /** [runId]: the run the Stop button was drawn for. */
    fun onStopClick(runId: String) {}
    fun onRetry(idempotencyKey: String) {}
    fun onConfirmRetry(idempotencyKey: String) {}
    fun onDismissRetry(idempotencyKey: String) {}

    /** Asks before removing an unsent message ([ChatUiState.confirmCancel]). */
    fun onCancel(idempotencyKey: String) {}

    /** [mayHaveSentShown]: the dialog said it may already have been sent. Removes only if that still describes the row. */
    fun onConfirmCancel(idempotencyKey: String, mayHaveSentShown: Boolean) {}
    fun onDismissCancel(idempotencyKey: String) {}

    /** Puts the unsent text back into the composer, before what is typed there. */
    fun onPutBack() {}

    /** Asks before discarding the unsent text ([ChatUiState.confirmDiscard]). */
    fun onDiscardUnsent() {}

    /** [id]: the unsent entry the dialog showed; discarded only if it is still that entry. */
    fun onConfirmDiscard(id: Long) {}
    fun onDismissDiscard() {}

    /** Answers the request the block was drawing, by its run and ids. */
    fun onApproval(runId: String, requestId: String, executionGeneration: Long, choice: ApprovalChoice) {}
    fun onClarify(runId: String, requestId: String, executionGeneration: Long, answer: String) {}
    fun onResolveUnknown() {}

    /** Reads the server's models once per connection, quietly, so the model button can name the default. */
    fun loadModels() {}

    /** Opens the model sheet and asks the server for its models; again while open, asks again (Retry). */
    fun openModelSheet() {}
    fun openReasoningSheet() {}
    fun closeSheet() {}

    /** Stores the chat's model on this phone (null and null: the server's default) and closes the sheet; no request. */
    fun pickModel(provider: String?, model: String?) {}

    /** Stores the chat's thinking level on this phone; [close]: and closes the sheet. */
    fun pickReasoning(level: String?, close: Boolean = true) {}

    /** Flips this chat's stored fast mode on this phone (unset counts as off). */
    fun toggleFast() {}

    /** The photo picker's result: adds the photos to the draft (on the connection current when it arrives). */
    fun onImagesPicked(uris: List<Uri>) {}
    fun onRemoveImage(id: Long) {}

    /** Plus with ten photos attached: the limit note instead of a picker. */
    fun onImagesLimit() {}

    /** The chat's picture coordinator, provided to the attachment rows; not an action, so the gate leaves it null. */
    val attachments: Attachments? get() = null
}

private enum class Failure { NETWORK, UNAUTHORIZED, SERVER, GONE }

private data class Local(
    val failure: Failure? = null,
    val started: Long = 0, // requests of this view model started so far; only the newest writes [failure]
    val notes: Map<RequestRef, AnswerNote> = emptyMap(),
    val answering: Boolean = false,
    val confirmRetry: UserMessage? = null,
    val confirmCancel: String? = null,
    val confirmDiscard: Long? = null,
    val sheet: ChoiceSheet? = null,
    val firstLoad: Boolean = false,
    val storedSends: Long = 0,
    val storedKey: String? = null,
)

private data class Env(val title: String, val online: Boolean, val rejected: Boolean, val choice: ChatModel, val models: ModelOptions?, val readOnly: Boolean)

/** One chat. [online] is the device's connectivity (see [onlineFlow]); it defaults to always online for tests. [readOnly]: what is known before the row is read. */
class ChatViewModel(
    private val sessionKey: String,
    private val connected: Connected,
    online: Flow<Boolean> = flowOf(true),
    private val onNew: () -> Unit = {}, // /new: the drawer's New chat
    readOnly: Boolean = false,
) : ViewModel(), ChatActions {
    private val accepted = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits when the composer took a send; the screen asks for notifications on the first (the view model holds no UI). */
    val sendAccepted: SharedFlow<Unit> = accepted.asSharedFlow()

    /** Made once: a new object per read would recompose every row and collect every state again. */
    override val attachments: Attachments? = connected.agentFiles?.forChat(sessionKey)

    private val repo = connected.repo
    private val follower = connected.follower
    private val composer = connected.composer // draft, send in flight and send failure: outlive this view model
    private val local = MutableStateFlow(Local())
    private val host = connected.credentials.baseUrl.toHttpUrlOrNull()?.host.orEmpty()
    private val merger = LiveMerger()

    private val content = combine(repo.transcript(sessionKey), follower.live(sessionKey)) { t, l -> merger.merge(t, l) to l }

    private val env = combine(repo.session(sessionKey), online.distinctUntilChanged(), follower.credentialsRejected, connected.models) { s, o, r, m ->
        Env(s?.title.orEmpty(), o, r, s?.choice() ?: ChatModel(), m, s?.readOnly ?: readOnly)
    }

    val state: StateFlow<ChatUiState> = combine(content, composer.state(sessionKey), env, local) { (items, live), c, e, l ->
        val d = c.draft
        // What sendWithImages would send: nothing while a photo is processing; text or a ready photo otherwise.
        val sendable = c.images.none { it.processing } && (d.isNotBlank() || c.images.any { it.digest != null })
        val photos = c.images.any { !it.failed }
        val a = c.answer
        // A displayed clarify takes a choice only while the field holds its own buffer, not being sent.
        val asked = live?.pending?.takeIf { it.kind == "clarify" }
        val choosable = asked != null && a != null && !a.sending && a.runId == live.runId && a.requestId == asked.requestId && a.generation == asked.executionGeneration
        ChatUiState(
            sessionKey = sessionKey,
            title = e.title,
            status = when {
                e.rejected || l.failure == Failure.UNAUTHORIZED -> StatusLine.KEY_REJECTED
                !e.online -> StatusLine.OFFLINE
                l.failure == Failure.NETWORK -> StatusLine.UNREACHABLE
                l.failure == Failure.GONE -> StatusLine.CHAT_GONE
                l.failure == Failure.SERVER -> StatusLine.SERVER_ERROR
                live?.status == "queued" -> StatusLine.QUEUED
                live != null -> StatusLine.WORKING
                else -> StatusLine.IDLE
            },
            items = items,
            composer = when {
                a?.expired == true -> ComposerMode.SEND_DISABLED
                a != null -> ComposerMode.ANSWER
                live == null -> if (sendable) ComposerMode.SEND else ComposerMode.SEND_DISABLED
                photos -> if (sendable) ComposerMode.SEND_AFTER else ComposerMode.STOP
                d.isBlank() -> ComposerMode.STOP
                else -> ComposerMode.STEER // a draft of text and only failed photos: the failed ones leave with it
            },
            draft = a?.text ?: d,
            host = host,
            live = live,
            notes = l.notes,
            answering = l.answering || a?.sending == true || asked != null && !choosable,
            confirmRetry = l.confirmRetry,
            composerNote = c.note,
            sending = a?.sending ?: c.sending,
            confirmCancel = l.confirmCancel,
            unsent = c.unsent,
            confirmDiscard = c.unsent?.takeIf { it.id == l.confirmDiscard },
            draftRevision = c.revision,
            choice = e.choice,
            models = e.models,
            sheet = l.sheet,
            firstLoad = l.firstLoad,
            images = if (a != null) emptyList() else c.images,
            storedSends = l.storedSends,
            storedKey = l.storedKey,
            answer = a,
            readOnly = e.readOnly,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        composer.current(sessionKey).let {
            val a = it.answer // as the combine shows it, so a new screen never shows the draft for a frame
            ChatUiState(
                sessionKey, "", StatusLine.IDLE, emptyList(), if (a != null && !a.expired) ComposerMode.ANSWER else ComposerMode.SEND_DISABLED,
                a?.text ?: it.draft, host, answering = a?.sending == true, sending = a?.sending ?: it.sending, unsent = it.unsent,
                draftRevision = it.revision, loaded = false, images = if (a != null) emptyList() else it.images, answer = a, readOnly = readOnly,
            )
        },
    )

    @Volatile // tests read it from another thread
    internal var opening: Job? = null // the running or last open; read by tests to wait for it
        private set
    private var fetch: Job? = null // the model sheet's request
    private var naming: Job? = null // the quiet read of the models
    @Volatile private var recheck = false // an open was asked for while one was running

    /** Test-only: runs just before an open's first-load write. */
    internal var beforeFirstLoad: suspend () -> Unit = {}

    init {
        // One check now, again whenever the chat turns stale, and again after every completed session refresh (on return
        // to the foreground, from the drawer, after a run): a chat still stale after a failed fetch is fetched then.
        viewModelScope.launch {
            combine(repo.refreshed, repo.session(sessionKey).map { it?.stale == true }, ::Pair)
                .distinctUntilChanged { (refresh, _), (now, stale) -> refresh == now && !stale }
                .collect { onOpened() }
        }
        // While the app looks for what other programs wrote: only a chat still stale, whose last fetch failed, is fetched again.
        viewModelScope.launch {
            repo.looked.drop(1).collect { if (repo.session(sessionKey).first()?.stale == true) onOpened() }
        }
        // The answer buffer follows the clarify request the live run displays.
        viewModelScope.launch {
            follower.live(sessionKey)
                .map { l -> l?.pending?.takeIf { it.kind == "clarify" }?.let { Triple(l.runId, it.requestId, it.executionGeneration) } }
                .distinctUntilChanged()
                .collect { observe() }
        }
    }

    /** The clarify request the live run displays now (read now, not from the flow's last value); null once closed. */
    private fun shown(): Shown? {
        if (!connected.isOpen) return null
        val live = follower.live(sessionKey).value
        val p = live?.pending?.takeIf { it.kind == "clarify" }
        return Shown(live?.runId, p?.requestId, p?.executionGeneration ?: 0)
    }

    /** Tells the holder which clarify request the live run displays now; nothing once this connection is closed. */
    private fun observe() {
        val now = shown() ?: return
        composer.showQuestion(sessionKey, now.runId, now.requestId, now.generation) { connected.isOpen }
    }

    /**
     * The chat was opened, now or again (a tap on its row while it is shown): fetches its history when it needs it.
     * Decided by the session row alone; unsent bubbles say nothing about the cache. A local-only chat makes no request.
     * A failure shows on the status line. When it decides to fetch a chat with no stored rows, [ChatUiState.firstLoad]
     * (the skeleton) is set until that fetch ends (success, failure or cancellation), the wait for the repository's lock
     * included. When the skeleton is set, the open clears the previous local failure (including a 401) only if it is
     * still the newest request. Device connectivity and the follower's rejected-key flag are tracked separately and
     * stay in effect. A stale chat with stored rows is fetched without either. The newest request this view model
     * started owns the last failure: its end, a failure or none, replaces it (an open that fetches nothing included); an
     * older request ending later leaves the local failure unchanged.
     */
    fun onOpened() {
        // One load at a time; a trigger during it asks for one more check when it ends (a cancelled load asks for none).
        if (opening?.isActive == true) {
            recheck = true
            return
        }
        recheck = false
        opening = launchRequest { stamp ->
            val session = repo.session(sessionKey).first()
            if (session == null || !session.existsOnServer) return@launchRequest
            val first = !repo.hasCachedMessages(sessionKey)
            val unwatched = session.readOnly && session.archived // no refresh asks about it, so each opening does
            if (!first && !session.stale && !unwatched) return@launchRequest
            if (first) { beforeFirstLoad(); local.update { it.copy(firstLoad = true, failure = if (it.started == stamp) null else it.failure) } }
            try {
                repo.syncMessages(sessionKey)
            } finally {
                local.update { it.copy(firstLoad = false) } // single flight: no other open can have set it meanwhile
            }
        }
        opening!!.invokeOnCompletion { cause -> if (cause == null && recheck) onOpened() }
    }

    override fun onDraftChange(text: String, basedOnRevision: Long) {
        val a = composer.current(sessionKey).answer
        if (a != null) {
            composer.editAnswer(sessionKey, a.runId, a.requestId, a.generation, text, basedOnRevision)
            observe() // an emptied expired answer has gone: the question displayed now gets its buffer
        } else {
            composer.edit(sessionKey, text, basedOnRevision)
        }
        if (composer.current(sessionKey).note != null) composer.setNote(sessionKey, null) // any keystroke clears the note
    }

    // The claimed draft and revision of the command still running that stores nothing (/queue and /steer are claimed by
    // the holder like a send): Enter again on the same draft does nothing meanwhile.
    private var commandInFlight: Pair<String, Long>? = null

    /** The live run this view model shows: what the screen draws its Steer and Stop for. */
    // Without a drawn field (tests), the holder's revision now: nothing was drawn that could be stale.
    override fun onSendClick(): Boolean = onSendClick(state.value.live?.runId)

    override fun onSendClick(steerRun: String?): Boolean = dispatch(steerRun, composer.current(sessionKey).revision)

    override fun onSendClick(steerRun: String?, drawnRevision: Long): Boolean = dispatch(steerRun, drawnRevision)

    override fun onCommand(command: Command, drawnRevision: Long, drawnRun: String?): Boolean = dispatch(drawnRun, drawnRevision, command)

    /**
     * The one submit path (button, IME action, hardware Enter, palette): reads the holder now and decides from the
     * claimed draft whether it is a message or a command line. A command line is never sent as text; a refusal sets
     * its note and keeps the draft's text and photos; a command that ran clears the draft only if it still holds the
     * claimed text at the claimed revision. [runId]: the run a steer or /stop is for. A cleared view model takes nothing.
     * While the field shows an answer buffer, its text is what is parsed, and a message answers the displayed question.
     * [drawnRevision]: the holder's revision the screen drew the field from. Every change of what the field shows that
     * is not a user edit ticks it, so a submit drawn for one buffer never acts on another.
     */
    private fun dispatch(runId: String?, drawnRevision: Long, tapped: Command? = null): Boolean {
        if (!viewModelScope.isActive) return false
        val claim = composer.current(sessionKey)
        if (claim.revision != drawnRevision) return false
        val a = claim.answer
        // The holder takes nothing while a send is being stored, nor from an answer being sent or expired.
        if (if (a != null) a.sending || a.expired else claim.sending) return false
        val shown = a?.text ?: claim.draft
        val (command, text) = when (val parsed = tapped?.let { Parsed.Run(it, "") } ?: parseCommand(shown)) {
            Parsed.Message -> return if (a == null) send(runId) else {
                // The question displayed now, by its ids read at dispatch: the claim takes only that request's buffer.
                val live = follower.live(sessionKey).value ?: return false
                val p = live.pending?.takeIf { it.kind == "clarify" } ?: return false
                answerClarify(live.runId, p.requestId, p.executionGeneration, choice = null)
            }
            is Parsed.Unknown -> return refuse(NoteKind.CMD_UNKNOWN, "/${parsed.word}".takeCodePoints(32))
            is Parsed.Run -> parsed
        }
        val claimed = shown to claim.revision
        if (commandInFlight == claimed) return false
        when {
            !command.takesText && text.isNotBlank() -> return refuse(NoteKind.CMD_NO_TEXT, "/${command.word}")
            command.takesText && text.isBlank() -> return refuse(NoteKind.CMD_NEEDS_TEXT)
            command == Command.STEER && a == null && claim.images.isNotEmpty() -> return refuse(NoteKind.CMD_STEER_NO_IMAGES) // a draft's photos; an answer's are set aside
            (command == Command.STEER || command == Command.STOP) && runId == null -> return refuse(NoteKind.CMD_NOTHING_RUNNING)
            command == Command.STEER && state.value.live?.status != "running" -> return refuse(NoteKind.CMD_NOTHING_RUNNING)
            command == Command.STEER || command == Command.QUEUE -> return if (a == null) send(runId, command) else storeAnswer(a, runId, command, text) // stored like a message
        }
        val title = if (command == Command.TITLE) cleanTitle(text) ?: return refuse(NoteKind.CMD_NEEDS_TEXT) else null
        commandInFlight = claimed
        val running: Job? = when (command) {
            Command.NEW -> {
                clearIfClaimed(claim) // first: the chat left behind is empty, so New chat can reuse it
                onNew()
                null
            }
            Command.MODEL -> {
                openModelSheet()
                clearIfClaimed(claim)
                null
            }
            Command.REASONING -> {
                openReasoningSheet()
                clearIfClaimed(claim)
                null
            }
            Command.STOP -> launchRequest {
                follower.stop(sessionKey, checkNotNull(runId))
                clearIfClaimed(claim)
            }
            Command.FAST -> choose(close = false, onStored = {
                composer.setNote(sessionKey, ComposerNote(if (it.fast == true) NoteKind.FAST_ON else NoteKind.FAST_OFF))
                clearIfClaimed(claim)
            }) { it.copy(fast = it.fast != true) }
            Command.TITLE -> launchRequest {
                withContext(NonCancellable) { // it may wait behind another request: leaving the chat meanwhile does not undo it
                    try {
                        repo.rename(sessionKey, checkNotNull(title))
                        clearIfClaimed(claim)
                    } catch (e: ApiError.Http) {
                        if (e.code != "invalid_title") throw e
                        composer.setNote(sessionKey, ComposerNote(NoteKind.CMD_TITLE_REFUSED))
                    }
                }
            }
            Command.STEER, Command.QUEUE -> error("stored through send")
        }
        if (running == null) commandInFlight = null else running.invokeOnCompletion { if (commandInFlight == claimed) commandInFlight = null }
        return true
    }

    private fun refuse(kind: NoteKind, arg: String? = null): Boolean {
        composer.setNote(sessionKey, ComposerNote(kind, arg))
        return false
    }

    /**
     * Clears the line a command ran from, in one holder update, only if it still holds [claim]'s text at its revision (a
     * user edit keeps the revision, so the text is compared too); the clear gives a fresh revision, so a second submit
     * drawn from that line takes nothing. A note set just before stays.
     */
    private fun clearIfClaimed(claim: ComposerState) = composer.clearCommand(sessionKey, claim.answer?.text ?: claim.draft, claim.revision)

    /**
     * A row of this view model's send, plain or by command, was stored with [key]: the screen pins the list once the
     * transcript shows it. Harmless once this view model was cleared.
     */
    private fun published(key: String) = local.update { it.copy(storedSends = it.storedSends + 1, storedKey = key) }

    /**
     * A message, or with [command] a /queue (always queued) or /steer (only the drawn run [runId], never a run send),
     * claimed and stored by the draft holder: the field, the photos and a second send wait for the store, and a store
     * that fails leaves the text in the unsent notice. A command stores only its argument, parsed again from the claimed
     * text. A steer whose run ended before the insert stores nothing, so it fails like any store.
     */
    private fun send(runId: String?, command: Command? = null): Boolean {
        // Runs in the composer's scope: leaving the chat right after the tap must not cancel storing the message.
        val started = composer.sendWithImages(sessionKey) { draft, images ->
            // The field empties only once the text is stored; delivery problems after that show on the bubble. Published
            // before stored() releases the claim: the next send of this chat cannot be claimed, so cannot publish its
            // key, before this one has.
            var storedKey: String? = null
            val onStored = { key: String ->
                storedKey = key
                published(key)
                stored()
            }
            val text = if (command == null) draft else (parseCommand(draft) as? Parsed.Run)?.takeIf { it.command == command }?.text ?: error("not $command")
            when (command) {
                null -> repo.send(sessionKey, text, images, steerRun = runId, onStored = onStored)
                Command.QUEUE -> repo.queue(sessionKey, text, images, onStored)
                else -> repo.send(sessionKey, text, steerRun = runId, steerOnly = true, onStored = onStored)
            }
            checkNotNull(storedKey) { "nothing running" } // a steer with no run at the insert: nothing was stored
            local.update { it.copy(notes = emptyMap()) }
        }
        if (started != null) accepted.tryEmit(Unit)
        return started != null
    }

    /**
     * Posts the answer to that clarify request: [choice] when a choice button gave it, else the buffer's text. Claimed by
     * the holder for exactly those ids (false when it refused); the claim ends only in the job's finally, so leaving the
     * chat does not cancel a post that may already have been taken. A question gone or changed expires the buffer;
     * any other failure keeps it editable and shows on the status line.
     */
    private fun answerClarify(runId: String, requestId: String, generation: Long, choice: String?): Boolean {
        if (!viewModelScope.isActive) return false // the claim would never settle
        val text = composer.claimAnswer(sessionKey, runId, requestId, generation, choice) ?: return false
        request {
            var result = AnswerSettle.UNCLEAR
            try {
                withContext(NonCancellable) {
                    result = try {
                        if (follower.answerClarify(sessionKey, runId, requestId, generation, text) == AnswerResult.SENT) AnswerSettle.SENT else AnswerSettle.EXPIRED
                    } catch (_: ApiError.NotFound) {
                        AnswerSettle.EXPIRED // the run is gone
                    }
                }
            } finally {
                composer.settleAnswer(sessionKey, runId, requestId, generation, result, ::shown)
            }
        }
        return true
    }

    /**
     * /queue or /steer typed as the answer: stores only [arg] (no photo: the draft's are set aside), claimed through the
     * answer buffer like an answer. The buffer empties only once the row is stored (the question still waits for its
     * answer); a failed store keeps the text.
     */
    private fun storeAnswer(a: Answer, runId: String?, command: Command, arg: String): Boolean {
        if (!viewModelScope.isActive) return false
        composer.claimAnswer(sessionKey, a.runId, a.requestId, a.generation) ?: return false
        request {
            var result = AnswerSettle.UNCLEAR
            var note: ComposerNote? = null
            try {
                withContext(NonCancellable) {
                    var storedKey: String? = null
                    // Not settled here: a settle now would let a fresh buffer of the same ids be claimed before this job ends.
                    val onStored = { key: String ->
                        storedKey = key
                        published(key)
                        result = AnswerSettle.STORED
                    }
                    val returned = try {
                        if (command == Command.QUEUE) {
                            repo.queue(sessionKey, arg, emptyList(), onStored)
                        } else {
                            repo.send(sessionKey, arg, steerRun = runId, steerOnly = true, onStored = onStored)
                        }
                        true
                    } catch (_: Exception) {
                        false // nothing stored: the text stays in the field, with no note (as for a draft)
                    }
                    if (storedKey != null) local.update { it.copy(notes = emptyMap()) }
                    // A steer that returned without a row: its run no longer runs.
                    if (returned && storedKey == null && command == Command.STEER) note = ComposerNote(NoteKind.CMD_NOTHING_RUNNING)
                }
            } finally {
                composer.settleAnswer(sessionKey, a.runId, a.requestId, a.generation, result, ::shown, note)
            }
        }
        accepted.tryEmit(Unit)
        return true
    }

    override fun onStopClick(runId: String) = request { follower.stop(sessionKey, runId) }

    override fun onRetry(idempotencyKey: String) = request {
        // NOT_FOUND needs nothing: the transcript already follows the stored rows.
        if (repo.retrySend(idempotencyKey) == RetryResult.NEEDS_CONFIRMATION) {
            val message = state.value.items.asReversed().firstOrNull { it is UserMessage && it.idempotencyKey == idempotencyKey } as UserMessage?
            if (message != null) local.update { it.copy(confirmRetry = message) }
        }
    }

    override fun onConfirmRetry(idempotencyKey: String) {
        onDismissRetry(idempotencyKey)
        request { repo.retrySend(idempotencyKey, confirmedDuplicateRisk = true) }
    }

    /** Closes the confirmation only if it is still the one for [idempotencyKey]. */
    override fun onDismissRetry(idempotencyKey: String) =
        local.update { if (it.confirmRetry?.idempotencyKey == idempotencyKey) it.copy(confirmRetry = null) else it }

    override fun onImagesPicked(uris: List<Uri>) {
        if (uris.isNotEmpty()) connected.attachImages(sessionKey, uris)
    }

    override fun onRemoveImage(id: Long) = composer.removeImage(sessionKey, id)

    override fun onImagesLimit() = composer.setNote(sessionKey, ComposerNote(NoteKind.IMAGES_LIMIT))

    override fun onPutBack() = composer.putBack(sessionKey)

    override fun onDiscardUnsent() {
        val id = composer.current(sessionKey).unsent?.id ?: return
        local.update { it.copy(confirmDiscard = id) }
    }

    override fun onConfirmDiscard(id: Long) {
        composer.discard(sessionKey, id)
        observe()
        onDismissDiscard()
    }

    override fun onDismissDiscard() = local.update { it.copy(confirmDiscard = null) }

    override fun onCancel(idempotencyKey: String) = local.update { it.copy(confirmCancel = idempotencyKey) }

    override fun onDismissCancel(idempotencyKey: String) =
        local.update { if (it.confirmCancel == idempotencyKey) it.copy(confirmCancel = null) else it }

    override fun onConfirmCancel(idempotencyKey: String, mayHaveSentShown: Boolean) = request {
        val note = when (repo.cancelSend(idempotencyKey, mayHaveSentShown)) {
            // Tried since the dialog said it was not: the dialog stays open and rewords as the row redraws.
            CancelResult.NOW_ATTEMPTED -> return@request
            CancelResult.REMOVED_MAY_HAVE_SENT -> ComposerNote(NoteKind.REMOVED_MAY_HAVE_SENT)
            CancelResult.STARTED -> ComposerNote(NoteKind.CANCEL_TOO_LATE)
            CancelResult.REMOVED, CancelResult.NOT_FOUND -> null
        }
        composer.setNote(sessionKey, note) // before the dialog closes: the note is in the state when it is gone
        local.update { it.copy(confirmCancel = it.confirmCancel.takeIf { k -> k != idempotencyKey }) }
    }

    override fun onApproval(runId: String, requestId: String, executionGeneration: Long, choice: ApprovalChoice) =
        answer(runId, requestId, executionGeneration) { follower.answerApproval(sessionKey, runId, requestId, executionGeneration, choice) }

    /** A choice button: answers with its exact label, only while the live run still displays exactly that request. */
    override fun onClarify(runId: String, requestId: String, executionGeneration: Long, answer: String) {
        val live = follower.live(sessionKey).value ?: return
        if (live.runId != runId) return // drawn for another run
        if (live.pending?.let { it.kind == "clarify" && it.requestId == requestId && it.executionGeneration == executionGeneration } != true) return
        answerClarify(runId, requestId, executionGeneration, choice = answer)
    }

    override fun onResolveUnknown() = request { follower.resolveUnknown(sessionKey) }

    /** The server's models, kept for the connection; null when they could not be read or the connection was closed meanwhile. */
    private suspend fun readModels(): ModelOptions? = try {
        connected.api.modelOptions().takeIf { connected.isOpen }?.also { connected.models.value = it }
    } catch (_: ApiError) {
        null
    } catch (_: IllegalStateException) {
        null // closed by a switch
    }

    override fun loadModels() {
        if (connected.models.value == null && naming?.isActive != true) naming = viewModelScope.launch { readModels() }
    }

    override fun openModelSheet() {
        val asked = ChoiceSheet.Model(connected.models.value)
        local.update { it.copy(sheet = asked) }
        fetch?.cancel()
        fetch = viewModelScope.launch {
            // A closed connection is an old generation: its answer is dropped, as is one for a sheet closed or opened again.
            fun show(change: (ChoiceSheet.Model) -> ChoiceSheet.Model) {
                if (connected.isOpen) local.update { l -> (l.sheet as? ChoiceSheet.Model)?.takeIf { it.id === asked.id }?.let { l.copy(sheet = change(it)) } ?: l }
            }
            val used = connected.db.sessionDao().usedModels().map { ChatModel(it.model, it.provider) }
            show { it.copy(used = used) }
            val read = readModels()
            show { it.copy(options = read ?: it.options, failed = read == null && it.options == null) }
        }
    }

    override fun openReasoningSheet() {
        fetch?.cancel()
        local.update { it.copy(sheet = ChoiceSheet.Reasoning) }
    }

    override fun closeSheet() {
        fetch?.cancel()
        local.update { it.copy(sheet = null) }
    }

    override fun pickModel(provider: String?, model: String?) {
        choose { it.copy(model = model, provider = provider) }
    }

    override fun pickReasoning(level: String?, close: Boolean) {
        choose(close) { it.copy(reasoning = level) }
    }

    override fun toggleFast() {
        choose(close = false) { it.copy(fast = it.fast != true) }
    }

    /**
     * Changes this chat's stored choice on this phone, in this connection only; makes no request. Started undispatched,
     * the change takes its place in the repository's choice order before this returns (so a send tapped next, from any
     * view model, waits for it), and it is not cancelled with the view model. A cleared view model starts nothing; a
     * closed connection or a failed write drops it and the old choice stays. [onStored] gets the choice written, only
     * when one was (a missing chat is left alone). Returns the write's job, null when nothing was started.
     */
    private fun choose(close: Boolean = true, onStored: (ChatModel) -> Unit = {}, change: (ChatModel) -> ChatModel): Job? {
        if (!viewModelScope.isActive) return null
        if (close) closeSheet()
        return viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                try {
                    var next: ChatModel? = null
                    connected.repo.changeChoice(sessionKey) { change(it).also { c -> next = c } } // connected.repo throws once the connection is closed
                    next?.let(onStored)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Sends one answer at a time. Notes are kept by the answered request (the one drawn when tapped). CHANGED records
     * the request waiting once the answer was refused, so it shows with that block only, never with a later one.
     */
    private fun answer(runId: String, requestId: String, executionGeneration: Long, post: suspend () -> AnswerResult) {
        if (local.value.answering) return
        if (follower.live(sessionKey).value == null) return
        local.update { it.copy(answering = true) }
        request {
            try {
                val answered = RequestRef(requestId, executionGeneration)
                val note = when (post()) {
                    AnswerResult.SENT -> null
                    AnswerResult.GONE -> AnswerNote(AnswerResult.GONE)
                    // Recorded once, now: the request displayed right after the refusal, never a later one.
                    AnswerResult.CHANGED -> follower.live(sessionKey).value?.takeIf { it.runId == runId }?.pending
                        ?.let { RequestRef(it.requestId, it.executionGeneration) }
                        ?.takeIf { it != answered }
                        ?.let { AnswerNote(AnswerResult.CHANGED, it, run = runId) }
                }
                if (note != null) local.update { it.copy(notes = it.notes + (answered to note)) }
            } finally {
                local.update { it.copy(answering = false) }
            }
        }
    }

    /** The newest request this view model started owns the last failure: its end, a failure or none, replaces it (an open that fetches nothing included); an older request ending later leaves the local failure unchanged. */
    private fun request(block: suspend () -> Unit) {
        launchRequest { block() }
    }

    /**
     * Runs [block] as this view model's newest request, giving it its start stamp. Its end, a failure or none, replaces the
     * last failure only while no request started after it: stamp and failure are one state, compared in the update that
     * writes, so a start in between always makes this write lose (an equals-based compare-and-set retries the check).
     */
    private fun launchRequest(block: suspend (stamp: Long) -> Unit): Job {
        val stamp = local.updateAndGet { it.copy(started = it.started + 1) }.started // at the call: start order is call order
        return viewModelScope.launch {
            val failure = try {
                block(stamp)
                null
            } catch (e: ApiError) {
                when (e) {
                    is ApiError.Network -> Failure.NETWORK
                    ApiError.Unauthorized -> Failure.UNAUTHORIZED
                    ApiError.NotFound -> Failure.GONE
                    ApiError.Protocol, is ApiError.Http, is ApiError.Conflict, is ApiError.Unavailable -> Failure.SERVER
                }
            } catch (e: IllegalStateException) {
                null // the connection was closed by a server switch; this screen is about to go away
            }
            local.update { if (it.started == stamp) it.copy(failure = failure) else it }
        }
    }
}

/**
 * Puts the live reply into the transcript. The run's turn starts at the user message that started it (the one whose
 * [UserMessage.runId] is the run's). While streaming, stored replies and notices after that message are the stored
 * part of the same reply and are not shown; messages after it stay; one live item built only from [LiveReply] comes
 * last, keyed like the first stored part so nothing moves when the run ends. Without a known turn start every stored
 * item stays. While polling, the stored items are shown exactly as they are, with a "catching up" item after them.
 * The part up to the turn start is reused as the same list object while the transcript is unchanged.
 */
internal class LiveMerger(private val now: () -> Double = { System.currentTimeMillis() / 1000.0 }) {
    private var transcript: List<ChatItem>? = null
    private var runId: String? = null
    private var stored: List<ChatItem> = emptyList() // stage 1: the stored items shown while streaming
    private var liveKey = "live"
    private var since = 0.0

    fun merge(transcript: List<ChatItem>, live: LiveReply?): List<ChatItem> {
        if (live == null) return transcript
        // Stage 1, only when the transcript or the run changes; a streamed token reads no stored item.
        if (transcript !== this.transcript || live.runId != runId) {
            if (live.runId != runId) since = now()
            this.transcript = transcript
            runId = live.runId
            val start = transcript.indexOfLast { it is UserMessage && it.runId == live.runId }
            if (start < 0) {
                stored = transcript
                liveKey = "live"
            } else {
                val after = transcript.subList(start + 1, transcript.size)
                stored = transcript.subList(0, start + 1) + after.filterIsInstance<UserMessage>()
                liveKey = after.firstOrNull { it is AssistantReply }?.key ?: "live"
            }
        }
        // Stage 2: the stored part as it is, then one item.
        if (live.connection == Connection.POLLING) return Joined(transcript, listOf(AssistantReply("live", emptyList(), "", since, live = true)))
        return Joined(stored, listOf(AssistantReply(liveKey, live.steps, live.text, since, live = true)))
    }
}

/** For previews and screenshots: [LiveMerger] without its cache; [now] stamps the live item (goldens pass a fixed time). */
internal fun withLive(transcript: List<ChatItem>, live: LiveReply?, now: () -> Double = { System.currentTimeMillis() / 1000.0 }): List<ChatItem> =
    LiveMerger(now).merge(transcript, live)

/**
 * A read-only view of [head] followed by [tail]. Two views with the same [head] are equal when their tails hold the
 * same item instances: this equality gates UI updates (state flows, Compose state), and comparing a live reply's
 * content would visit every one of its steps on each update. A rebuilt live item is a new instance, so it is a change.
 */
internal class Joined<T>(val head: List<T>, val tail: List<T>) : AbstractList<T>() {
    override val size get() = head.size + tail.size

    override fun get(index: Int): T = if (index < head.size) head[index] else tail[index - head.size]

    override fun equals(other: Any?): Boolean =
        if (other is Joined<*> && other.head === head) {
            other.tail.size == tail.size && tail.indices.all { other.tail[it] === tail[it] }
        } else {
            super.equals(other)
        }

    override fun hashCode() = super.hashCode()
}

/** True while the device has a default network; follows changes. */
fun Context.onlineFlow(): Flow<Boolean> = callbackFlow {
    val cm = getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            trySend(true)
        }

        override fun onLost(network: Network) {
            trySend(false)
        }
    }
    trySend(cm.activeNetwork != null)
    cm.registerDefaultNetworkCallback(callback)
    awaitClose { cm.unregisterNetworkCallback(callback) }
}.distinctUntilChanged()
