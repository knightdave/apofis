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
import kotlinx.coroutines.channels.Channel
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.ApprovalChoice
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.ModelOptions
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.Answer
import pl.rycerz.apofis.chat.Command
import pl.rycerz.apofis.chat.ComposerState
import pl.rycerz.apofis.chat.Parsed
import pl.rycerz.apofis.chat.paletteMatches
import pl.rycerz.apofis.chat.Question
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
import pl.rycerz.apofis.media.ServerSpeech
import pl.rycerz.apofis.speech.Reading
import pl.rycerz.apofis.speech.Speech
import pl.rycerz.apofis.speech.SpeechState
import pl.rycerz.apofis.speech.SpeechWay
import pl.rycerz.apofis.speech.SpeechWays
import pl.rycerz.apofis.sync.cutTo

data class ChatUiState(
    val sessionKey: String,
    val title: String, // empty: untitled, shown as "New chat"
    val status: StatusLine,
    val items: List<ChatItem>, // the stored items shown; the live reply comes after them as [liveItem]
    val composer: ComposerMode,
    val draft: String,
    val host: String = "",
    val live: LiveReply? = null, // the run in progress: its pending approval or clarify, connection and status
    val liveItem: AssistantReply? = null, // that run's reply as shown, while there is one
    val notes: Map<RequestRef, AnswerNote> = emptyMap(), // by the answered request, kept until the next message is sent
    val answering: Boolean = false,
    val confirmRetry: UserMessage? = null, // the failed send whose retry waits for the user's consent
    val composerNote: ComposerNote? = null, // the composer's one note (the holder's): about the last send, cancel or photo
    val sending: Boolean = false, // a send is being stored; the send button is disabled meanwhile
    val confirmCancel: String? = null, // the idempotency key of the unsent message the user asked to remove
    val unsent: UnsentText? = null, // text a send could not store, in its own notice above the composer
    val confirmDiscard: UnsentText? = null, // the unsent entry the user asked to discard, while it is still the one shown
    val choice: ChatModel = ChatModel(), // the chat's model choice, stored on this phone only
    val models: ModelOptions? = null, // the server's models as last read on this connection
    val sheet: ChoiceSheet? = null, // the model or reasoning sheet while it is open
    // From the moment an open decides to fetch the history of a chat with no stored rows until that fetch ends, the wait
    // for the repository's lock included (another request may hold it meanwhile).
    val firstLoad: Boolean = false,
    val images: List<DraftImage> = emptyList(), // the draft's photos, in pick order
    val answer: Answer? = null, // the clarify answer the field shows instead of the draft (see [ComposerMode.ANSWER])
    val readOnly: Boolean = false, // the server takes no message here: there is no message field
    val speech: SpeechState? = null, // what the user speaks for the draft, in the field's place
    val ways: SpeechWays = SpeechWays(), // who can turn speech into text; no microphone without any
    val voices: SpeechWays = SpeechWays(), // who can read a reply aloud; no speaker without any
    val reading: Reading? = null, // the reply of this chat that is read aloud, or could not be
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
    data object Speech : ChoiceSheet

    /** [reply] is read once a voice is picked. */
    data class Voice(val reply: AssistantReply) : ChoiceSheet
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
    /** A user edit of the field; [was]: the text it was made on. */
    fun onDraftChange(was: String, text: String) {}

    /**
     * Sends what the field holds, or runs it when it is a command line; true when it took it (nothing to send, a send
     * in flight or a refused command: false). [steerRun]: the run the button was drawn for (a send steers only that run).
     * [asked]: the question whose answer the field showed; nothing is taken once the field holds something else.
     */
    fun onSendClick(steerRun: String?, asked: Question?): Boolean = false

    /** A no-text command tapped in the palette, for the run ([drawnRun]) it was drawn with; otherwise as [onSendClick]. */
    fun onCommand(command: Command, drawnRun: String?): Boolean = false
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
    fun closeSheet() {}

    /** Stores the chat's model on this phone (null and null: the server's default) and closes the sheet; no request. */
    fun pickModel(provider: String?, model: String?) {}

    /** Stores the chat's thinking level on this phone; [close]: and closes the sheet. */
    fun pickReasoning(level: String?, close: Boolean = true) {}

    /** The photo picker's result: adds the photos to the draft (on the connection current when it arrives). */
    fun onImagesPicked(uris: List<Uri>) {}
    fun onRemoveImage(id: Long) {}

    /** Plus with ten photos attached: the limit note instead of a picker. */
    fun onImagesLimit() {}

    /** The microphone, once the app may use it: records for the draft, or asks who is to turn speech into text. */
    fun onSpeak() {}
    fun onSpeakDenied() {}
    fun pickSpeechWay(way: SpeechWay) {}

    /** The user has spoken: the words go into the draft and, with [send], out as a tap on Send would ([steerRun] as there). */
    fun onSpeechDone(send: Boolean, steerRun: String?) {}
    fun onSpeechRetry() {}
    fun onSpeechDrop() {}

    /** The speaker under [reply]: has it read aloud, or asks who is to read. */
    fun onRead(reply: AssistantReply) {}
    fun onReadStop() {}
    fun pickVoiceWay(way: SpeechWay, reply: AssistantReply) {}

    /** The voice heard now, see [Speech.wave]. */
    val speechWave: StateFlow<List<Float>>? get() = null

    /** The chat's picture coordinator, provided to the attachment rows. */
    val attachments: Attachments? get() = null
}

private data class Local(
    val failure: StatusLine? = null, // what the request that ended last ran into
    val notes: Map<RequestRef, AnswerNote> = emptyMap(),
    val answering: Boolean = false,
    val confirmRetry: UserMessage? = null,
    val confirmCancel: String? = null,
    val confirmDiscard: Long? = null,
    val sheet: ChoiceSheet? = null,
    val firstLoad: Boolean = false,
)

private data class Env(
    val title: String, val online: Boolean, val rejected: Boolean, val choice: ChatModel, val models: ModelOptions?, val readOnly: Boolean, val sound: Sound,
)

private data class Sound(val ways: SpeechWays = SpeechWays(), val voices: SpeechWays = SpeechWays(), val reading: Reading? = null)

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
    private val speech = connected.speech
    private val readAloud = connected.readAloud
    private val spoken: (String?) -> Unit = { run -> onSendClick(run, asked = null) } // the words are in the draft: a question that came meanwhile gets no answer of them

    private val content = combine(repo.transcript(sessionKey), follower.live(sessionKey)) { t, l -> merger.merge(t, l) to l }

    private val ways = speech?.ways(connected.agentFiles?.speech ?: flowOf(ServerSpeech.UNKNOWN)) ?: flowOf(SpeechWays())
    private val voices = readAloud?.ways(connected.agentFiles?.voice ?: flowOf(ServerSpeech.UNKNOWN)) ?: flowOf(SpeechWays())
    private val sound = combine(ways, voices, readAloud?.now ?: flowOf(null)) { w, v, r -> Sound(w, v, r?.takeIf { it.chat == sessionKey }) }.distinctUntilChanged()

    private val env = combine(repo.session(sessionKey), online.distinctUntilChanged(), follower.credentialsRejected, connected.models, sound) { s, o, r, m, a ->
        Env(s?.title.orEmpty(), o, r, s?.choice() ?: ChatModel(), m, s?.readOnly ?: readOnly, a)
    }

    val state: StateFlow<ChatUiState> = combine(content, composer.state(sessionKey), env, local, ::chatState).stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        chatState(
            null, composer.current(sessionKey),
            Env(
                "", online = true, rejected = false, ChatModel(), models = null, readOnly,
                Sound(
                    speech?.waysNow(connected.agentFiles?.speech?.value ?: ServerSpeech.UNKNOWN) ?: SpeechWays(),
                    readAloud?.waysNow(connected.agentFiles?.voice?.value ?: ServerSpeech.UNKNOWN) ?: SpeechWays(),
                ),
            ),
            Local(),
        ),
    )

    /** [content]: the transcript with the live reply, and that run; null before the first read. */
    private fun chatState(content: Pair<Pair<List<ChatItem>, AssistantReply?>, LiveReply?>?, c: ComposerState, e: Env, l: Local): ChatUiState {
        val (items, liveItem) = content?.first ?: Pair(emptyList(), null)
        val live = content?.second
        val d = c.draft
        // What a send would take: nothing while a photo is processing; text or a ready photo otherwise.
        val sendable = c.images.none { it.processing } && (d.isNotBlank() || c.images.any { it.digest != null })
        val photos = c.images.any { !it.failed }
        val a = c.answer
        // A displayed clarify takes a choice only while the field holds its answer, not being sent.
        val asked = live.question()
        val choosable = a != null && !c.sending && a.question == asked
        return ChatUiState(
            sessionKey = sessionKey,
            title = e.title,
            status = when {
                e.rejected || l.failure == StatusLine.KEY_REJECTED -> StatusLine.KEY_REJECTED
                !e.online -> StatusLine.OFFLINE
                l.failure != null -> l.failure
                live?.status == "queued" -> StatusLine.QUEUED
                live != null -> StatusLine.WORKING
                else -> StatusLine.IDLE
            },
            items = items,
            composer = when {
                a != null -> ComposerMode.ANSWER
                content == null -> ComposerMode.SEND_DISABLED
                live == null -> if (sendable) ComposerMode.SEND else ComposerMode.SEND_DISABLED
                photos -> if (sendable) ComposerMode.SEND_AFTER else ComposerMode.STOP
                d.isBlank() -> ComposerMode.STOP
                else -> ComposerMode.STEER // a draft of text and only failed photos: the failed ones leave with it
            },
            draft = if (c.speech != null) d else a?.text ?: d, // what is spoken goes to the draft, also while a question waits
            host = host,
            live = live,
            liveItem = liveItem,
            notes = l.notes,
            answering = l.answering || a != null && c.sending || asked != null && !choosable,
            confirmRetry = l.confirmRetry,
            composerNote = c.note,
            sending = c.sending,
            confirmCancel = l.confirmCancel,
            unsent = c.unsent,
            confirmDiscard = c.unsent?.takeIf { it.id == l.confirmDiscard },
            choice = e.choice,
            models = e.models,
            sheet = l.sheet,
            firstLoad = l.firstLoad,
            images = if (a != null) emptyList() else c.images,
            answer = a,
            readOnly = e.readOnly,
            speech = c.speech,
            ways = e.sound.ways,
            voices = e.sound.voices,
            reading = e.sound.reading,
        )
    }

    private var fetch: Job? = null // the model sheet's request
    private var naming: Job? = null // the quiet read of the models
    private val opens = Channel<Unit>(Channel.CONFLATED) // one load at a time, and one more when asked meanwhile

    init {
        speech?.shown(sessionKey, spoken)
        viewModelScope.launch { for (open in opens) report(::load) }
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
        // The answer follows the clarify question the live run displays; the holder waits with it while the chat is sending.
        viewModelScope.launch {
            val asked = follower.live(sessionKey).map { it.question() }.distinctUntilChanged()
            val sending = composer.state(sessionKey).map { it.sending }.distinctUntilChanged()
            combine(asked, sending, ::Pair).collect { composer.showQuestion(sessionKey, follower.live(sessionKey).value.question()) { connected.isOpen } }
        }
    }

    override fun onCleared() {
        speech?.left(sessionKey, spoken)
        readAloud?.left(sessionKey)
    }

    override val speechWave get() = speech?.wave

    override fun onSpeak() {
        val way = state.value.ways.next
        if (way != null) {
            listen(way)
        } else {
            connected.agentFiles?.check() // the add-on may have been installed since
            local.update { it.copy(sheet = ChoiceSheet.Speech) }
        }
    }

    override fun onSpeakDenied() = composer.setNote(sessionKey, ComposerNote(NoteKind.MIC_DENIED))

    override fun pickSpeechWay(way: SpeechWay) {
        closeSheet()
        speech?.choose(way)
        listen(way)
    }

    private fun listen(way: SpeechWay) {
        readAloud?.stop() // the microphone would hear it
        speech?.start(sessionKey, way)
    }

    override fun onRead(reply: AssistantReply) {
        val way = state.value.voices.next
        if (way != null) {
            read(reply, way)
        } else {
            connected.agentFiles?.check() // the add-on may have been installed since
            local.update { it.copy(sheet = ChoiceSheet.Voice(reply)) }
        }
    }

    override fun pickVoiceWay(way: SpeechWay, reply: AssistantReply) {
        closeSheet()
        readAloud?.choose(way)
        read(reply, way)
    }

    private fun read(reply: AssistantReply, way: SpeechWay) {
        speech?.stopListening()
        readAloud?.start(sessionKey, reply.key, reply.text, way)
    }

    override fun onReadStop() {
        readAloud?.stop()
    }

    override fun onSpeechDone(send: Boolean, steerRun: String?) {
        speech?.done(sessionKey, send, steerRun)
    }

    override fun onSpeechRetry() {
        speech?.retry(sessionKey)
    }

    override fun onSpeechDrop() {
        speech?.drop(sessionKey)
    }

    private fun LiveReply?.question(): Question? =
        this?.pending?.takeIf { it.kind == "clarify" }?.let { Question(runId, it.requestId, it.executionGeneration) }

    /** The chat was opened, now or again (a tap on its row while it is shown). */
    fun onOpened() {
        opens.trySend(Unit)
    }

    /**
     * Fetches the chat's history when it needs it, decided by the session row alone; a local-only chat makes no request.
     * [ChatUiState.firstLoad] (the skeleton) is set while a chat with no stored rows is fetched.
     */
    private suspend fun load() {
        val session = repo.session(sessionKey).first()
        if (session == null || !session.existsOnServer) return
        val first = !repo.hasCachedMessages(sessionKey)
        val unwatched = session.readOnly && session.archived // no refresh asks about it, so each opening does
        if (!first && !session.stale && !unwatched) return
        if (first) local.update { it.copy(firstLoad = true, failure = null) }
        try {
            repo.syncMessages(sessionKey)
        } finally {
            local.update { it.copy(firstLoad = false) }
        }
    }

    override fun onDraftChange(was: String, text: String) {
        composer.edit(sessionKey, was, text)
        if (composer.current(sessionKey).note != null) composer.setNote(sessionKey, null) // any keystroke clears the note
    }

    // The line of the command still running that stores nothing (/queue and /steer are claimed by the holder like a
    // send): Enter again on the same line does nothing meanwhile.
    private var commandInFlight: String? = null

    override fun onSendClick(steerRun: String?, asked: Question?): Boolean =
        composer.current(sessionKey).answer?.question == asked && dispatch(steerRun)

    override fun onCommand(command: Command, drawnRun: String?): Boolean = dispatch(drawnRun, command)

    /**
     * The one submit path (button, IME action, hardware Enter, palette): reads the holder now and decides from what the
     * field holds whether it is a message or a command line. A command line is never sent as text; a refusal sets its
     * note and keeps the text and photos; a command that ran clears the line only if it still holds it. [runId]: the run
     * a steer or /stop is for. A cleared view model takes nothing. While a question waits, the field holds its answer:
     * that is what is parsed, and a message answers the question.
     */
    private fun dispatch(runId: String?, tapped: Command? = null): Boolean {
        if (!viewModelScope.isActive) return false
        val claim = composer.current(sessionKey)
        if (claim.sending) return false
        val a = claim.answer
        val line = a?.text ?: claim.draft
        // A tapped command clears the line, so the line must still be one the palette offers it for.
        if (tapped != null && tapped !in paletteMatches(line)) return false
        val (command, text) = when (val parsed = tapped?.let { Parsed.Run(it, "") } ?: parseCommand(line)) {
            Parsed.Message -> return if (a == null) send(runId) else answerClarify(a.question, choice = null)
            is Parsed.Unknown -> return refuse(NoteKind.CMD_UNKNOWN, "/${parsed.word}".cutTo(32))
            is Parsed.Run -> parsed
        }
        if (commandInFlight == line) return false
        when {
            !command.takesText && text.isNotBlank() -> return refuse(NoteKind.CMD_NO_TEXT, "/${command.word}")
            command.takesText && text.isBlank() -> return refuse(NoteKind.CMD_NEEDS_TEXT)
            command == Command.STEER && a == null && claim.images.isNotEmpty() -> return refuse(NoteKind.CMD_STEER_NO_IMAGES) // a draft's photos; an answer's are set aside
            (command == Command.STEER || command == Command.STOP) && runId == null -> return refuse(NoteKind.CMD_NOTHING_RUNNING)
            command == Command.STEER && state.value.live?.status != "running" -> return refuse(NoteKind.CMD_NOTHING_RUNNING)
            command == Command.STEER || command == Command.QUEUE -> return send(runId, command) // stored like a message
        }
        val title = if (command == Command.TITLE) cleanTitle(text) ?: return refuse(NoteKind.CMD_NEEDS_TEXT) else null
        commandInFlight = line
        val running: Job? = when (command) {
            Command.NEW -> {
                clearLine(line) // first: the chat left behind is empty, so New chat can reuse it
                onNew()
                null
            }
            Command.MODEL -> {
                openModelSheet()
                clearLine(line)
                null
            }
            Command.REASONING -> {
                openReasoningSheet()
                clearLine(line)
                null
            }
            Command.STOP -> request {
                follower.stop(sessionKey, checkNotNull(runId))
                clearLine(line)
            }
            Command.FAST -> choose(close = false, onStored = {
                composer.setNote(sessionKey, ComposerNote(if (it.fast == true) NoteKind.FAST_ON else NoteKind.FAST_OFF))
                clearLine(line)
            }) { it.copy(fast = it.fast != true) }
            Command.TITLE -> request {
                withContext(NonCancellable) { // it may wait behind another request: leaving the chat meanwhile does not undo it
                    try {
                        repo.rename(sessionKey, checkNotNull(title))
                        clearLine(line)
                    } catch (e: ApiError.Http) {
                        if (e.code != "invalid_title") throw e
                        composer.setNote(sessionKey, ComposerNote(NoteKind.CMD_TITLE_REFUSED))
                    }
                }
            }
            Command.STEER, Command.QUEUE -> error("stored through send")
        }
        if (running == null) commandInFlight = null else running.invokeOnCompletion { if (commandInFlight == line) commandInFlight = null }
        return true
    }

    private fun refuse(kind: NoteKind, arg: String? = null): Boolean {
        composer.setNote(sessionKey, ComposerNote(kind, arg))
        return false
    }

    /** Clears the line a command ran from, if the field still holds it. A note set just before stays. */
    private fun clearLine(line: String) = composer.edit(sessionKey, line, "")

    /**
     * A message, or with [command] a /queue (always queued) or /steer (only the drawn run [runId], never a run send),
     * claimed and stored by the holder, which keeps the text when the store fails. A command stores only its argument,
     * parsed again from the claimed line. A steer whose run ended before the insert stores nothing, so it fails like any
     * store.
     */
    private fun send(runId: String?, command: Command? = null): Boolean {
        val answering = composer.current(sessionKey).answer != null
        // Runs in the composer's scope: leaving the chat right after the tap must not cancel storing the message.
        val started = composer.send(sessionKey) { line, images ->
            // The field empties only once the text is stored; delivery problems after that show on the bubble.
            var kept = false
            val onStored = { _: String ->
                kept = true
                stored()
            }
            val text = if (command == null) line else (parseCommand(line) as? Parsed.Run)?.takeIf { it.command == command }?.text ?: error("not $command")
            when (command) {
                null -> repo.send(sessionKey, text, images, steerRun = runId, onStored = onStored)
                Command.QUEUE -> repo.queue(sessionKey, text, images, onStored)
                else -> repo.send(sessionKey, text, steerRun = runId, steerOnly = true, onStored = onStored)
            }
            if (!kept) { // a steer with no run at the insert: nothing was stored
                // A draft's text shows in the unsent notice; an answer's stays in the field, so say why.
                if (answering) composer.setNote(sessionKey, ComposerNote(NoteKind.CMD_NOTHING_RUNNING))
                error("nothing running")
            }
            local.update { it.copy(notes = emptyMap()) }
        }
        if (started != null) accepted.tryEmit(Unit)
        return started != null
    }

    /**
     * Posts the answer to that question: [choice] when a choice button gave it, else the typed text; false when the live
     * run displays another question or the holder refused. The claim ends only in the job's finally, so leaving the chat
     * does not cancel a post that may already have been taken. A question gone or changed moves the text to the unsent
     * notice; any other failure keeps it and shows on the status line.
     */
    private fun answerClarify(question: Question, choice: String?): Boolean {
        // A cleared view model's claim would never settle.
        if (!viewModelScope.isActive || follower.live(sessionKey).value.question() != question) return false
        val text = composer.claimAnswer(sessionKey, question, choice) ?: return false
        request {
            var result: AnswerResult? = null
            try {
                withContext(NonCancellable) {
                    result = try {
                        follower.answerClarify(sessionKey, question.runId, question.requestId, question.generation, text)
                    } catch (_: ApiError.NotFound) {
                        AnswerResult.GONE // the run is gone
                    }
                }
            } finally {
                composer.settleAnswer(sessionKey, question, result)
            }
        }
        return true
    }

    override fun onStopClick(runId: String) {
        request { follower.stop(sessionKey, runId) }
    }

    override fun onRetry(idempotencyKey: String) {
        request {
            // NOT_FOUND needs nothing: the transcript already follows the stored rows.
            if (repo.retrySend(idempotencyKey) == RetryResult.NEEDS_CONFIRMATION) {
                val message = state.value.items.asReversed().firstOrNull { it is UserMessage && it.idempotencyKey == idempotencyKey } as UserMessage?
                if (message != null) local.update { it.copy(confirmRetry = message) }
            }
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
        onDismissDiscard()
    }

    override fun onDismissDiscard() = local.update { it.copy(confirmDiscard = null) }

    override fun onCancel(idempotencyKey: String) = local.update { it.copy(confirmCancel = idempotencyKey) }

    override fun onDismissCancel(idempotencyKey: String) =
        local.update { if (it.confirmCancel == idempotencyKey) it.copy(confirmCancel = null) else it }

    override fun onConfirmCancel(idempotencyKey: String, mayHaveSentShown: Boolean) {
        request { confirmCancel(idempotencyKey, mayHaveSentShown) }
    }

    private suspend fun confirmCancel(idempotencyKey: String, mayHaveSentShown: Boolean) {
        val note = when (repo.cancelSend(idempotencyKey, mayHaveSentShown)) {
            // Tried since the dialog said it was not: the dialog stays open and rewords as the row redraws.
            CancelResult.NOW_ATTEMPTED -> return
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
        answerClarify(Question(runId, requestId, executionGeneration), choice = answer)
    }

    override fun onResolveUnknown() {
        request { follower.resolveUnknown(sessionKey) }
    }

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

    private fun openReasoningSheet() {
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

    private fun request(block: suspend () -> Unit): Job = viewModelScope.launch { report(block) }

    /** Runs [block]; its end, a failure or none, becomes the status line's last failure. */
    private suspend fun report(block: suspend () -> Unit) {
        val failure = try {
            block()
            null
        } catch (e: ApiError) {
            when (e) {
                is ApiError.Network -> StatusLine.UNREACHABLE
                ApiError.Unauthorized -> StatusLine.KEY_REJECTED
                ApiError.NotFound -> StatusLine.CHAT_GONE
                ApiError.Protocol, is ApiError.Http, is ApiError.Conflict, is ApiError.Unavailable -> StatusLine.SERVER_ERROR
            }
        } catch (e: IllegalStateException) {
            null // the connection was closed by a server switch; this screen is about to go away
        }
        local.update { it.copy(failure = failure) }
    }
}

/**
 * Puts the live reply into the transcript. The run's turn starts at the user message that started it (the one whose
 * [UserMessage.runId] is the run's). While streaming, stored replies and notices after that message are the stored
 * part of the same reply and are not shown; messages after it stay; one live item built only from [LiveReply] comes
 * after them, keyed like the part stored when the run was first seen, if any. Without a known turn start every
 * stored item stays. While polling, the stored items are shown exactly as they are, with a "catching up" item after
 * them. The stored items shown are the same list object while the transcript is unchanged.
 */
internal class LiveMerger(private val now: () -> Double = { System.currentTimeMillis() / 1000.0 }) {
    private var transcript: List<ChatItem>? = null
    private var runId: String? = null
    private var stored: List<ChatItem> = emptyList() // the stored items shown while streaming
    private var liveKey = ""
    private var since = 0.0

    /** The stored items to show, and the live reply that follows them (null without a run). */
    fun merge(transcript: List<ChatItem>, live: LiveReply?): Pair<List<ChatItem>, AssistantReply?> {
        if (live == null) return transcript to null
        val own = "live-${live.runId}" // a new run, a new key: an opened card or a scrolled table never carries over
        // Only when the transcript or the run changes; a streamed token reads no stored item.
        if (transcript !== this.transcript || live.runId != runId) {
            val began = live.runId != runId
            if (began) since = now()
            this.transcript = transcript
            runId = live.runId
            val start = transcript.indexOfLast { it is UserMessage && it.runId == live.runId }
            val after = if (start < 0) emptyList() else transcript.subList(start + 1, transcript.size)
            stored = if (start < 0) transcript else transcript.subList(0, start + 1) + after.filterIsInstance<UserMessage>()
            // Kept, so a part stored later closes no opened card, unless an item shown beside it now has it.
            if (began || stored.any { it.key == liveKey }) liveKey = after.firstOrNull { it is AssistantReply }?.key ?: own
        }
        if (live.connection == Connection.POLLING) return transcript to AssistantReply(own, emptyList(), "", since, live = true)
        return stored to AssistantReply(liveKey, live.steps, live.text, since, live = true)
    }
}

/** For previews and screenshots: this state with [live] merged in as the view model does; [now] stamps the live item. */
internal fun ChatUiState.withLive(now: () -> Double = { System.currentTimeMillis() / 1000.0 }): ChatUiState {
    val (shown, reply) = LiveMerger(now).merge(items, live)
    return copy(items = shown, liveItem = reply)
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
