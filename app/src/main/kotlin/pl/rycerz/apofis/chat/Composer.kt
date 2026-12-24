package pl.rycerz.apofis.chat

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import pl.rycerz.apofis.images.ImageLimits
import pl.rycerz.apofis.run.AnswerResult
import pl.rycerz.apofis.speech.SpeechState
import pl.rycerz.apofis.speech.SpeechWay
import pl.rycerz.apofis.sync.SendTooLarge

/**
 * What the composer of one chat shows. The field shows [answer] while a clarify question waits for one, else [draft]
 * with [images], its photos in pick order. While [sending], what the field shows is being stored or posted and takes no
 * edit. [unsent] is text a send could not store, or an answer whose question went, shown apart until the user puts it
 * back or discards it. [note] is the newest note of this chat. [answered]: the question whose answer was taken or
 * refused; it gets no new answer while the live run still reports it. [speech]: what the user speaks for the draft; it
 * takes the field's place until its text is there.
 */
data class ComposerState(
    val draft: String = "",
    val images: List<DraftImage> = emptyList(),
    val sending: Boolean = false,
    val unsent: UnsentText? = null,
    val note: ComposerNote? = null,
    val answer: Answer? = null,
    val answered: Question? = null,
    val speech: SpeechState? = null,
)

/** A clarify question of a run, by its ids: a new execution generation is a different question. */
data class Question(val runId: String, val requestId: String, val generation: Long)

/** The answer typed to [question]. */
data class Answer(val question: Question, val text: String)

/** A draft photo: [digest] null while it is processing, then its file in the image store, or [failed]. */
data class DraftImage(val id: Long, val digest: String?, val failed: Boolean = false) {
    val processing: Boolean get() = digest == null && !failed
}

/**
 * [id] is new for every entry, a joined one included, so a confirmation for one entry never applies to another.
 * [images] are the digests the send could not store with the text.
 */
data class UnsentText(val id: Long, val text: String, val error: ComposeError, val images: List<String> = emptyList())

enum class ComposeError { NOT_STORED, ANSWER_EXPIRED }

data class ComposerNote(val kind: NoteKind, val arg: String? = null)

enum class NoteKind {
    REMOVED_MAY_HAVE_SENT, CANCEL_TOO_LATE, IMAGE_FAILED, IMAGES_LIMIT, IMAGES_TOO_LARGE, SHARE_TOO_MANY, SHARE_IMAGES_FAILED,
    SHARE_TEXT_CUT, CMD_UNKNOWN, CMD_NO_TEXT, CMD_NOTHING_RUNNING, CMD_NEEDS_TEXT, CMD_STEER_NO_IMAGES, CMD_TITLE_REFUSED, FAST_ON,
    FAST_OFF, TEMPORARY_NOT_DELETED, SPEECH_NOTHING, SPEECH_FAILED, SPEECH_NOT_SET_UP, MIC_BUSY, MIC_DENIED,
}

/** Given to a send's store: [stored] says the text is durably accepted, so the field may empty now. */
fun interface Stored {
    fun stored()
}

/**
 * The composer of every chat of the cached server, by session key: the draft, the answer, the send being stored and text
 * that could not be stored. One per app, like the cache: emptied only together with the cached tables ([clear]). Sends
 * run in [scope]. Only chats that hold something are kept, and their text is never evicted. Not kept across process death.
 */
class Composer(private val scope: CoroutineScope) {
    private val chats = MutableStateFlow(emptyMap<String, ComposerState>())
    private val ids = AtomicLong() // of photos and unsent entries
    private val job: Job get() = scope.coroutineContext.job

    fun state(sessionKey: String): Flow<ComposerState> = chats.map { it[sessionKey] ?: ComposerState() }.distinctUntilChanged()

    fun current(sessionKey: String): ComposerState = chats.value[sessionKey] ?: ComposerState()

    /** Chats that hold something, more than a note: New chat never reuses one, the drawer never leaves one out. */
    val protectedKeys: Flow<Set<String>> = chats.map { all -> all.filterValues { it.holds() }.keys }.distinctUntilChanged()

    fun isProtected(sessionKey: String): Boolean = current(sessionKey).holds()

    private fun ComposerState.holds() = copy(note = null) != ComposerState()

    /** A user edit of the field, made on the text [was]: dropped when the field holds another text by now. */
    fun edit(sessionKey: String, was: String, text: String) = change(sessionKey) { s ->
        val a = s.answer
        when {
            s.sending || was != (a?.text ?: s.draft) -> s
            a != null -> s.copy(answer = a.copy(text = text))
            else -> s.copy(draft = text)
        }
    }

    /** Claims the answer to [question] for one post: [choice], else the typed text; null when nothing is to be posted. */
    fun claimAnswer(sessionKey: String, question: Question, choice: String? = null): String? {
        var text: String? = null
        change(sessionKey) { s ->
            val a = s.answer
            text = if (s.sending || a?.question != question) null else choice ?: a.text.takeIf { it.isNotBlank() }
            if (text == null) s else s.copy(sending = true)
        }
        return text
    }

    /**
     * Ends that claim. A null [result] (unclear whether it arrived) leaves the text to be sent again. Otherwise the
     * question gets no new answer, and a text that was not taken moves to the unsent text.
     */
    fun settleAnswer(sessionKey: String, question: Question, result: AnswerResult?) = change(sessionKey) { s ->
        if (!s.sending || s.answer?.question != question) return@change s
        val open = s.copy(sending = false)
        when (result) {
            null -> open
            AnswerResult.SENT -> open.copy(answer = null, answered = question)
            AnswerResult.GONE, AnswerResult.CHANGED -> open.answerToUnsent().copy(answered = question)
        }
    }

    /**
     * The live run displays [question] now (null: none); nothing happens once [live] is false. An answer to another
     * question moves to the unsent text and [question] gets an empty one. Nothing happens while the chat is sending
     * either: the caller tells again when that ends.
     */
    fun showQuestion(sessionKey: String, question: Question?, live: () -> Boolean = { true }) = chats.update { all ->
        if (!live()) return@update all // read inside the update: a clear that lands first makes it retry and see it
        all.with(sessionKey) { s ->
            if (s.sending || question != null && s.answer?.question == question) return@with s
            val answered = s.answered?.takeIf { it == question }
            s.answerToUnsent().copy(answer = question?.takeIf { it != answered }?.let { Answer(it, "") }, answered = answered)
        }
    }

    private fun ComposerState.answerToUnsent(): ComposerState {
        val text = answer?.text.orEmpty()
        return copy(answer = null, unsent = if (text.isBlank()) unsent else joined(text, emptyList(), ComposeError.ANSWER_EXPIRED))
    }

    /** A new unsent entry: the one there, then [text] after a blank line, and both entries' photos. */
    private fun ComposerState.joined(text: String, images: List<String>, error: ComposeError) = UnsentText(
        ids.incrementAndGet(), listOfNotNull(unsent?.text, text).filter { it.isNotBlank() }.joinToString("\n\n"), error,
        unsent?.images.orEmpty() + images,
    )

    /**
     * Stores what the field shows with [store], unless this chat is sending already: an answer's text (a /queue or /steer
     * typed there), else the draft and its ready photos. Null when there is nothing to store or a photo is processing.
     * What was sent leaves once [store] calls [Stored.stored], or returns. [store] must throw only when nothing was
     * stored: an answer's text then stays, the draft and its photos move to [ComposerState.unsent]. [SendTooLarge] keeps
     * the draft and sets [NoteKind.IMAGES_TOO_LARGE].
     */
    fun send(sessionKey: String, store: suspend Stored.(String, List<String>) -> Unit): Job? {
        var taken: ComposerState? = null
        change(sessionKey) { s ->
            taken = null
            val photos = if (s.answer == null) s.images else emptyList()
            val ready = photos.count { it.digest != null }
            when {
                s.sending || s.speech != null || photos.any { it.processing } -> s
                // More photos than one message may carry (put back onto a draft): refused until some are removed.
                ready > ImageLimits.MAX_IMAGES -> s.copy(note = ComposerNote(NoteKind.IMAGES_LIMIT))
                (s.answer?.text ?: s.draft).isBlank() && ready == 0 -> s
                else -> s.copy(sending = true, note = null).also { taken = s }
            }
        }
        val sent = taken ?: return null
        val answer = sent.answer
        val text = answer?.text ?: sent.draft
        val photos = if (answer == null) sent.images else emptyList() // failed ones included: they leave with the send
        val digests = photos.mapNotNull { it.digest }
        var open = true // the outcome applies once: a later send of this chat is not this one's to end
        fun end(failure: Throwable?) {
            change(sessionKey) { s ->
                if (!open || !s.sending) return@change s // removed or cleared meanwhile: nothing comes back
                val done = s.copy(sending = false)
                when {
                    failure is SendTooLarge -> done.copy(note = ComposerNote(NoteKind.IMAGES_TOO_LARGE))
                    answer != null -> if (failure == null) done.copy(answer = answer.copy(text = "")) else done
                    else -> done.copy(
                        draft = "",
                        images = s.images.filterNot { i -> photos.any { it.id == i.id } }, // photos added meanwhile stay
                        unsent = if (failure == null) s.unsent else s.joined(text, digests, ComposeError.NOT_STORED),
                    )
                }
            }
            open = false
        }
        return scope.launch {
            val failure = try {
                Stored { end(null) }.store(text, digests)
                null
            } catch (e: Throwable) { // an OutOfMemoryError too must not leave the chat locked
                e
            }
            ensureActive() // cleared meanwhile: nothing of this send is touched
            end(failure)
        }
    }

    /**
     * Adds [count] processing photos to the draft, as many as fit under [ImageLimits.MAX_IMAGES]; returns their ids in
     * order. When some did not fit, the note [NoteKind.IMAGES_LIMIT] is set. Nothing is added once [live] is false.
     */
    fun addImages(sessionKey: String, count: Int, live: () -> Boolean = { true }): List<Long> {
        var added: List<Long> = emptyList()
        chats.update { all ->
            added = emptyList()
            if (count <= 0 || !live()) return@update all // read inside the update, as in [showQuestion]
            all.with(sessionKey) { s ->
                val fits = (ImageLimits.MAX_IMAGES - s.images.size).coerceIn(0, count)
                added = List(fits) { ids.incrementAndGet() }
                s.copy(images = s.images + added.map { DraftImage(it, null) }, note = if (fits < count) ComposerNote(NoteKind.IMAGES_LIMIT) else s.note)
            }
        }
        return added
    }

    /**
     * Sets the processing photo [id], under whichever chat holds it: ready with [digest], or failed when null (with the
     * note [NoteKind.IMAGE_FAILED]). A photo no longer processing, removed or cleared is left alone.
     */
    fun setImage(id: Long, digest: String?) = chats.update { all ->
        val key = all.entries.firstOrNull { (_, s) -> s.images.any { it.id == id && it.processing } }?.key ?: return@update all
        all.with(key) { s ->
            s.copy(
                images = s.images.map { if (it.id == id) it.copy(digest = digest, failed = digest == null) else it },
                note = if (digest == null) ComposerNote(NoteKind.IMAGE_FAILED) else s.note,
            )
        }
    }

    /** Ignored while a send is in flight: its photos stay referenced until it is stored or fails, like the field. */
    fun removeImage(sessionKey: String, id: Long) =
        change(sessionKey) { s -> if (s.sending) s else s.copy(images = s.images.filterNot { it.id == id }) }

    /** Speech begins in the chat; its id, or null while the chat is sending or has speech already. */
    fun startSpeech(sessionKey: String, way: SpeechWay): Long? {
        var id: Long? = null
        change(sessionKey) { s ->
            id = if (s.sending || s.speech != null) null else ids.incrementAndGet()
            id?.let { s.copy(speech = SpeechState(it, way), note = null) } ?: s
        }
        return id
    }

    /** Changes the speech [id], under whichever chat holds it; speech that is over is left alone. */
    fun setSpeech(id: Long, f: (SpeechState) -> SpeechState) {
        changeSpeech(id) { s, speech -> s.copy(speech = f(speech)) }
    }

    /** The speech [id] is over: [text] goes behind the draft, [note] says what went wrong. The chat that held it, or null. */
    fun endSpeech(id: Long, text: String = "", note: NoteKind? = null): String? =
        changeSpeech(id) { s, _ -> s.copy(speech = null, draft = joinWords(s.draft, text), note = note?.let(::ComposerNote) ?: s.note) }

    /** Whether the speech [id] is still on its way: not once its text is in the draft, it was thrown away or its chat is gone. */
    fun hasSpeech(id: Long): Flow<Boolean> = chats.map { all -> all.values.any { it.speech?.id == id } }.distinctUntilChanged()

    /**
     * Waits until no photo beside the speech [id] is still being prepared: a message waits for its photos. False when one
     * of them failed meanwhile, which the user has not seen yet.
     */
    suspend fun awaitPhotos(id: Long): Boolean {
        fun photos(all: Map<String, ComposerState>) = all.values.firstOrNull { it.speech?.id == id }?.images.orEmpty()
        val waited = photos(chats.value).filter { it.processing }.map { it.id }
        return photos(chats.first { all -> photos(all).none { it.processing } }).none { it.failed && it.id in waited }
    }

    private fun changeSpeech(id: Long, f: (ComposerState, SpeechState) -> ComposerState): String? {
        var key: String? = null
        chats.update { all ->
            val (k, held) = all.entries.firstOrNull { it.value.speech?.id == id }.also { key = it?.key } ?: return@update all
            all.with(k) { s -> f(s, checkNotNull(held.speech)) }
        }
        return key
    }

    fun setNote(sessionKey: String, note: ComposerNote?) = change(sessionKey) { it.copy(note = note) }

    /** Every digest the composer still needs: ready draft photos and unsent photos of every chat. */
    fun referencedImages(): Set<String> = chats.value.values.flatMapTo(HashSet()) { s ->
        s.images.mapNotNull { it.digest } + s.unsent?.images.orEmpty()
    }

    /**
     * Puts the unsent text back: the unsent text, then a newline and the draft when neither is blank; its photos go
     * before the draft's. Refused while the field shows an answer, which hides the draft.
     */
    fun putBack(sessionKey: String) = change(sessionKey) { s ->
        val unsent = s.unsent
        if (unsent == null || s.sending || s.answer != null) return@change s
        s.copy(
            draft = listOf(unsent.text, s.draft).filter { it.isNotBlank() }.joinToString("\n"),
            images = unsent.images.map { DraftImage(ids.incrementAndGet(), it) } + s.images,
            unsent = null,
        )
    }

    /** Discards the unsent entry [id], the one the user agreed to discard; any other entry stays. */
    fun discard(sessionKey: String, id: Long) = change(sessionKey) { s -> if (s.unsent?.id != id) s else s.copy(unsent = null) }

    /**
     * Moves the composer of [from] to [to], a new key (a chat made temporary or ordinary). False, with nothing changed,
     * while [from] is sending.
     */
    fun move(from: String, to: String): Boolean {
        var moved = false
        chats.update { all ->
            val s = all[from]
            moved = s?.sending != true
            if (!moved || s == null) all else all - from + (to to s)
        }
        return moved
    }

    /** The chat was deleted with the user's confirmation: what it holds goes, and a send ending later brings nothing back. */
    fun remove(sessionKey: String) = chats.update { it - sessionKey }

    /** Waits for the sends in flight now. */
    internal suspend fun settle() = job.children.toList().joinAll()

    /** The cached tables are being cleared: everything goes and every send still in flight is cancelled. */
    internal fun clear() {
        chats.value = emptyMap()
        job.children.forEach { it.cancel() }
    }

    private fun change(sessionKey: String, f: (ComposerState) -> ComposerState) = chats.update { it.with(sessionKey, f) }

    private fun Map<String, ComposerState>.with(sessionKey: String, f: (ComposerState) -> ComposerState): Map<String, ComposerState> {
        val next = f(this[sessionKey] ?: ComposerState())
        return if (next == ComposerState()) this - sessionKey else this + (sessionKey to next)
    }
}

/** [more] behind [words], a space between them unless one is empty or white space is there already. */
internal fun joinWords(words: String, more: String): String =
    if (words.isEmpty() || more.isEmpty() || words.last().isWhitespace()) words + more else "$words $more"
