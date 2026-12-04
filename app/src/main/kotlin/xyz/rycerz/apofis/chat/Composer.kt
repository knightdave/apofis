package xyz.rycerz.apofis.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import xyz.rycerz.apofis.images.ImageLimits
import xyz.rycerz.apofis.sync.SendTooLarge

/**
 * What the composer of one chat shows. [draft] is the text field: user edits, a send taking it, a put back and a
 * command's clear change it.
 * While [sending], the field keeps the text being sent and takes no edits; it empties in the step that records the
 * text as stored.
 * [revision] changes with every change to [draft] that is not a user edit; an edit made on an older revision is
 * dropped. [unsent] is text a send could not store, shown apart until the user puts it back or discards it.
 * [images] are the draft's photos in pick order; [note] is the one note of this chat, the newest set.
 * [answer] is the answer to the clarify question displayed now: while it is set the field shows it and the draft's text
 * and photos wait, untouched, until the question settles. [closed]: the question whose answer was sent or expired; it
 * gets no new buffer while the live run still reports it (until another question, or none, is observed).
 */
data class ComposerState(
    val draft: String = "",
    val sending: Boolean = false,
    val unsent: UnsentText? = null,
    val revision: Long = 0,
    val images: List<DraftImage> = emptyList(),
    val note: ComposerNote? = null,
    val answer: Answer? = null,
    val closed: Shown? = null,
)

/**
 * The answer buffer of exactly one clarify request ([runId], [requestId], [generation]). [sending]: claimed and being
 * posted; it takes no edits and only its own settle ends it. [expired]: the question went while the buffer held text
 * that the unsent notice could not take; it stays in the field until the user empties it.
 */
data class Answer(val runId: String, val requestId: String, val generation: Long, val text: String, val expired: Boolean = false, val sending: Boolean = false)

private fun Answer.owns(runId: String?, requestId: String?, generation: Long) =
    this.runId == runId && this.requestId == requestId && this.generation == generation

/** The clarify request a live run displays ([requestId] null: none). */
data class Shown(val runId: String?, val requestId: String?, val generation: Long)

/**
 * How an answer's claim ended: [EXPIRED] the question was gone or changed, [UNCLEAR] anything else. [STORED]: a /queue
 * or /steer typed in the field was stored; it did not answer the question, whose buffer is emptied and kept.
 */
enum class AnswerSettle { SENT, EXPIRED, UNCLEAR, STORED }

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
    FAST_OFF, TEMPORARY_NOT_DELETED,
}

private fun ComposerState.idle() = draft.isEmpty() && !sending && unsent == null && images.isEmpty() && note == null && answer == null && closed == null

/** Given to a send's store: [stored] says the text is durably accepted, so the field may empty now. */
fun interface Stored {
    fun stored()
}

/** A deleted chat whose send is still in flight: no edit applies to it. */
private val GONE = ComposerState(revision = -1)

/**
 * [rested]: the revision of an idle chat, kept so the empty field the UI drew stays valid. A chat in neither map gets
 * a fresh revision when it is first observed or changed, so no revision of an earlier life of its key applies again.
 * [gone]: deleted chats whose send is still in flight; each is forgotten when that send ends. [counter] issues
 * revisions and entry ids, only ever increasing. [generation] changes when everything is cleared: a send of an older
 * generation changes nothing when it ends.
 */
private data class Book(
    val entries: Map<String, ComposerState> = emptyMap(),
    val rested: Map<String, Long> = emptyMap(),
    val gone: Set<String> = emptySet(),
    val counter: Long = 0,
    val generation: Long = 0,
    // Shared by successive books until a protected key becomes idle or disappears.
    val lastProtectionLoss: Any = Any(),
) {
    fun protectedKeys(): Set<String> = java.util.Collections.unmodifiableSet(if (gone.isEmpty()) entries.keys else entries.keys + gone)

    fun of(sessionKey: String): ComposerState? = entries[sessionKey] ?: rested[sessionKey]?.let { ComposerState(revision = it) }
}

/**
 * The composer of every chat of the cached server, by session key: the draft, the send being stored and text that
 * could not be stored. One per app, like the cache: emptied only together with the cached tables ([clear]). Sends run
 * in [scope]. Only entries with something to show are kept, so an idle chat takes only its revision (dropped by
 * [retain] once the chat is gone) and text is never evicted. Not kept across process death in this milestone.
 */
class Composer(private val scope: CoroutineScope) {
    private val book = MutableStateFlow(Book())

    /** A chat without a record (new, removed, pruned or cleared) is given a fresh revision as soon as it is observed. */
    fun state(sessionKey: String): Flow<ComposerState> = book.map { it.of(sessionKey) ?: current(sessionKey) }.distinctUntilChanged()

    fun current(sessionKey: String): ComposerState {
        book.update { b ->
            if (b.of(sessionKey) != null || sessionKey in b.gone) b else b.copy(rested = b.rested + (sessionKey to b.counter + 1), counter = b.counter + 1)
        }
        return book.value.of(sessionKey) ?: GONE
    }

    /** Keys this composer remembers, deleted chats with a send in flight included; for tests. */
    internal val keys: Set<String> get() = book.value.let { it.entries.keys + it.gone }

    /** Chats held only for their revision; for tests. */
    internal val idleKeys: Set<String> get() = book.value.rested.keys

    /**
     * Chats whose composer holds something (an entry: a draft, also whitespace; a send; unsent text or photos; a photo in
     * any state; a note; an answer, blank, sending or closed) or whose deleted send is still in flight (B1). New chat
     * never reuses one; the drawer never leaves one out. Derived from the one [book]; a rested revision alone is idle.
     * Each value is a read-only wrapper: no consumer can remove a draft through it (review 3 I06).
     */
    val protectedKeys: Flow<Set<String>> =
        book.map { it.protectedKeys() }.distinctUntilChanged()

    internal data class ProtectionSnapshot(val keys: Set<String>, val lastLoss: Any)

    internal fun protectionSnapshot(): ProtectionSnapshot = book.value.let { ProtectionSnapshot(it.protectedKeys(), it.lastProtectionLoss) }

    /** [protectedKeys] for one chat, now, from the same [book]; writes nothing (no record, revision or entry is made). */
    fun isProtected(sessionKey: String): Boolean = book.value.let { sessionKey in it.entries || sessionKey in it.gone }

    /** Forgets the revision of every idle chat not in [sessionKeys]; chats with text or a send in flight stay. */
    fun retain(sessionKeys: Set<String>) = book.update { b -> b.copy(rested = b.rested.filterKeys { it in sessionKeys }) }

    /** The scope's job; for tests. */
    internal val job: Job get() = scope.coroutineContext.job

    /** A user edit on the field drawn from [basedOnRevision]; dropped when the draft was changed otherwise since. */
    fun edit(sessionKey: String, text: String, basedOnRevision: Long) =
        change(sessionKey) { s, _ -> if (s.revision == basedOnRevision && !s.sending) s.copy(draft = text) else s }

    /**
     * A user edit of the answer buffer of that request, drawn from [basedOnRevision]; dropped when the buffer is another
     * request's, is being sent, or changed otherwise since. An expired buffer emptied this way goes, so the draft returns.
     */
    fun editAnswer(sessionKey: String, runId: String, requestId: String, generation: Long, text: String, basedOnRevision: Long) =
        change(sessionKey) { s, tick ->
            val a = s.answer
            when {
                s.revision != basedOnRevision || a == null || !a.owns(runId, requestId, generation) || a.sending -> s
                a.expired && text.isEmpty() -> s.copy(answer = null, revision = tick)
                else -> s.copy(answer = a.copy(text = text))
            }
        }

    /**
     * A command typed in the field ran: empties the line it ran from (the answer buffer when one is shown, else the
     * draft) on a fresh revision, so a submit drawn from that line takes nothing afterwards. Only while the line still
     * holds [text] at [revision] and is not being sent; anything else changes nothing. The note and photos stay. An
     * expired answer emptied this way goes, as when the user empties it.
     */
    fun clearCommand(sessionKey: String, text: String, revision: Long) = book.update { b ->
        val s = b.entries[sessionKey]
        if (sessionKey in b.gone || s == null || s.revision != revision) return@update b
        val a = s.answer
        when {
            a != null -> if (a.sending || a.text != text) b else b.with(sessionKey) { st, tick -> st.copy(answer = if (a.expired) null else a.copy(text = ""), revision = tick) }
            s.sending || s.draft != text -> b
            else -> b.with(sessionKey) { st, tick -> st.copy(draft = "", revision = tick) }
        }
    }

    /**
     * Claims the answer buffer of exactly that request for one post: returns [choice] when given (the field is not
     * changed), else the buffer's text when not blank; null, with nothing changed, when the buffer is another request's,
     * is being sent or expired. Only [settleAnswer] ends the claim.
     */
    fun claimAnswer(sessionKey: String, runId: String, requestId: String, generation: Long, choice: String? = null): String? {
        var text: String? = null
        book.update { b ->
            text = null
            val a = b.entries[sessionKey]?.answer
            if (sessionKey in b.gone || a == null || !a.owns(runId, requestId, generation) || a.sending || a.expired) return@update b
            text = choice ?: a.text.takeIf { it.isNotBlank() } ?: return@update b
            b.with(sessionKey) { s, tick -> s.copy(answer = a.copy(sending = true), revision = tick) }
        }
        return text
    }

    /**
     * Ends the claim of that request's buffer, once, and in the same step takes up the question [shown] reads as
     * displayed now (null: not known, the connection is closed; then the settle alone applies). [AnswerSettle.SENT]
     * clears the buffer and [AnswerSettle.EXPIRED] expires it, both closing that question; [AnswerSettle.UNCLEAR] makes
     * it editable again; [AnswerSettle.STORED] empties and unlocks it. [note] is set with it. The ids are the token:
     * anything else (no such buffer being sent, a removed or cleared chat) changes nothing.
     */
    fun settleAnswer(
        sessionKey: String, runId: String, requestId: String, generation: Long, result: AnswerSettle,
        shown: () -> Shown?, note: ComposerNote? = null,
    ) = book.update { b ->
        val a = b.entries[sessionKey]?.answer
        if (sessionKey in b.gone || a == null || !a.owns(runId, requestId, generation) || !a.sending) return@update b
        val now = shown()
        b.with(sessionKey) { s, tick ->
            val closed = Shown(runId, requestId, generation)
            val settled = when (result) {
                AnswerSettle.SENT -> s.copy(answer = null, closed = closed, revision = tick)
                AnswerSettle.EXPIRED -> s.copy(answer = a.copy(sending = false), closed = closed).expire(tick)
                AnswerSettle.UNCLEAR -> s.copy(answer = a.copy(sending = false), revision = tick)
                AnswerSettle.STORED -> s.copy(answer = a.copy(text = "", sending = false), revision = tick)
            }.let { if (note != null) it.copy(note = note) else it }
            if (now == null) settled else settled.observed(now, tick)
        }
    }

    /**
     * The clarify request displayed now in the chat's live run (null [requestId]: none), applied only while [live] (read
     * inside the update, like [addImages]'s): an observation of a closed connection changes nothing. See [observed].
     */
    fun showQuestion(sessionKey: String, runId: String?, requestId: String?, generation: Long, live: () -> Boolean = { true }) = book.update { b ->
        if (sessionKey in b.gone || !live()) return@update b
        val s = b.of(sessionKey)
        val next = (s ?: ComposerState(revision = b.counter + 1)).observed(Shown(runId, requestId, generation), b.counter + 1)
        if (next == s || s == null && next.idle()) b else b.with(sessionKey) { _, _ -> next }
    }

    /**
     * The question [shown] is displayed now. Another question, or none, forgets [ComposerState.closed]. A buffer being
     * sent waits for its own settle; an expired one stays as it is. Any other buffer of another request is dropped when
     * blank and expired otherwise; then, with no buffer left, the displayed request gets an empty one, unless it is the
     * closed question.
     */
    private fun ComposerState.observed(shown: Shown, tick: Long): ComposerState {
        var s = if (closed != null && closed != shown) copy(closed = null) else this
        val a = s.answer
        if (a != null) {
            if (a.sending || a.expired || a.owns(shown.runId, shown.requestId, shown.generation)) return s
            s = s.expire(tick)
            if (s.answer != null) return s
        }
        val runId = shown.runId ?: return s
        val requestId = shown.requestId ?: return s
        if (s.closed == shown) return s
        return s.copy(answer = Answer(runId, requestId, shown.generation, ""), revision = tick)
    }

    /**
     * The answer buffer's question is gone: a blank buffer goes; text moves to an empty unsent notice, or stays in the
     * field marked expired when the notice holds something. Never joined to the draft or to other unsent text.
     */
    private fun ComposerState.expire(tick: Long): ComposerState {
        val a = answer ?: return this
        return when {
            a.text.isBlank() -> copy(answer = null, revision = tick)
            unsent == null -> copy(answer = null, unsent = UnsentText(tick, a.text, ComposeError.ANSWER_EXPIRED), revision = tick)
            else -> copy(answer = a.copy(expired = true), revision = tick)
        }
    }

    /**
     * Sends the draft and its ready images with [store] unless a send of this chat is in flight (then null): [store] gets
     * the text and their digests (failed photos are left out). Nothing starts while a photo is processing, or when the
     * text is blank and no photo is ready. The field keeps showing the text until it is stored: [store] calls
     * [Stored.stored] once the text is durably accepted (or simply returns), and only then the field empties. [store]
     * must throw only when nothing was stored: the text then leaves the field for [ComposerState.unsent], joined after any
     * earlier unsent text with a blank line. Cancellation ([clear]) lets it go. [SendTooLarge] keeps the draft as it is
     * and sets the note [NoteKind.IMAGES_TOO_LARGE]. The photos leave the draft with the text: into
     * [ComposerState.unsent] with it when the store fails. Starting a send clears the note.
     */
    fun sendWithImages(sessionKey: String, store: suspend Stored.(String, List<String>) -> Unit): Job? =
        start(sessionKey, { s -> s.images.none { it.processing } }, store)

    private fun start(sessionKey: String, allowed: (ComposerState) -> Boolean, store: suspend Stored.(String, List<String>) -> Unit): Job? {
        var text: String? = null
        var claimed: List<DraftImage> = emptyList() // every photo of the draft now, failed ones included: they leave with the send
        var generation = 0L
        book.update { b ->
            generation = b.generation
            text = null
            if (sessionKey in b.gone) return@update b
            b.with(sessionKey) { s, tick ->
                claimed = s.images
                // More photos than one message may carry (put back onto a draft): refused until some are removed.
                if (!s.sending && allowed(s) && s.images.count { it.digest != null } > ImageLimits.MAX_IMAGES) {
                    return@with s.copy(note = ComposerNote(NoteKind.IMAGES_LIMIT))
                }
                text = s.draft.takeIf { !s.sending && allowed(s) && (it.isNotBlank() || s.images.any { i -> i.digest != null }) }
                if (text == null) s else s.copy(sending = true, revision = tick, note = null) // the field drawn before takes no edit
            }
        }
        val claimedText = text ?: return null
        val digests = claimed.mapNotNull { it.digest }
        val ids = claimed.mapTo(HashSet()) { it.id }
        var settled = false // guarded by the book's atomic updates below; set once
        fun settle(failed: Boolean, tooLarge: Boolean = false) = book.update { b ->
            when {
                settled -> b
                b.generation != generation -> b // cleared meanwhile: nothing of it survives
                sessionKey in b.gone -> b.copy(gone = b.gone - sessionKey, lastProtectionLoss = Any()) // deleted meanwhile: dropped
                else -> b.with(sessionKey) { s, tick ->
                    if (tooLarge) return@with s.copy(sending = false, revision = tick, note = ComposerNote(NoteKind.IMAGES_TOO_LARGE))
                    val unsent = if (!failed) s.unsent else UnsentText(
                        tick, listOfNotNull(s.unsent?.text, claimedText).filter { it.isNotBlank() }.joinToString("\n\n"),
                        ComposeError.NOT_STORED, s.unsent?.images.orEmpty() + digests,
                    )
                    // Photos added while it was stored stay in the draft.
                    s.copy(draft = "", sending = false, unsent = unsent, revision = tick, images = s.images.filterNot { it.id in ids })
                }
            }
        }.also { settled = true }
        return scope.launch {
            var failed = false
            var tooLarge = false
            try {
                Stored { settle(failed = false) }.store(claimedText, digests)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SendTooLarge) {
                tooLarge = true
            } catch (_: Exception) {
                failed = true
            } finally {
                settle(failed, tooLarge)
            }
        }
    }

    /**
     * Adds [count] processing photos to the draft, as many as fit under [ImageLimits.MAX_IMAGES]; returns their ids in
     * order. When some did not fit, the note [NoteKind.IMAGES_LIMIT] is set. Nothing is added once [live] is false.
     */
    fun addImages(sessionKey: String, count: Int, live: () -> Boolean = { true }): List<Long> {
        var ids: List<Long> = emptyList()
        book.update { b ->
            ids = emptyList()
            // [live] is read inside the update: a clear that lands first makes it retry and see the closed connection.
            if (sessionKey in b.gone || count <= 0 || !live()) return@update b
            val fits = (ImageLimits.MAX_IMAGES - (b.of(sessionKey)?.images?.size ?: 0)).coerceIn(0, count)
            ids = List(fits) { b.counter + 1 + it }
            b.copy(counter = b.counter + fits).with(sessionKey) { s, _ ->
                s.copy(images = s.images + ids.map { DraftImage(it, null) }, note = if (fits < count) ComposerNote(NoteKind.IMAGES_LIMIT) else s.note)
            }
        }
        return ids
    }

    /**
     * Sets the processing photo [id], under whichever chat holds it: ready with [digest], or failed when null (with the
     * note [NoteKind.IMAGE_FAILED]). A photo no longer processing, removed or cleared is left alone.
     */
    fun setImage(id: Long, digest: String?) = book.update { b ->
        val key = b.entries.entries.firstOrNull { (_, s) -> s.images.any { it.id == id && it.processing } }?.key ?: return@update b
        b.with(key) { s, _ ->
            s.copy(
                images = s.images.map { if (it.id == id) it.copy(digest = digest, failed = digest == null) else it },
                note = if (digest == null) ComposerNote(NoteKind.IMAGE_FAILED) else s.note,
            )
        }
    }

    /** Ignored while a send is in flight: its photos stay referenced until it is stored or fails, like the field. */
    fun removeImage(sessionKey: String, id: Long) =
        change(sessionKey) { s, _ -> if (s.sending) s else s.copy(images = s.images.filterNot { it.id == id }) }

    fun setNote(sessionKey: String, note: ComposerNote?) = change(sessionKey) { s, _ -> s.copy(note = note) }

    /** Every digest the composer still needs: ready draft photos and unsent photos of every chat. */
    fun referencedImages(): Set<String> = book.value.entries.values.flatMapTo(HashSet()) { s ->
        s.images.mapNotNull { it.digest } + s.unsent?.images.orEmpty()
    }

    /**
     * Puts the unsent text back: the unsent text, then a newline and the draft when neither is blank; its photos go
     * before the draft's. Refused while the field shows an answer buffer, which hides the draft.
     */
    fun putBack(sessionKey: String) = book.update { b ->
        val s = b.entries[sessionKey]
        val unsent = s?.unsent?.takeIf { !s.sending && s.answer == null && sessionKey !in b.gone } ?: return@update b // the field holds a send in flight
        val images = unsent.images.mapIndexed { i, d -> DraftImage(b.counter + 1 + i, d) }
        b.copy(counter = b.counter + images.size).with(sessionKey) { _, tick ->
            val draft = when {
                unsent.text.isBlank() -> s.draft
                s.draft.isBlank() -> unsent.text
                else -> unsent.text + "\n" + s.draft
            }
            s.copy(draft = draft, unsent = null, revision = tick, images = images + s.images)
        }
    }

    /**
     * Discards the unsent entry [id], the one the user agreed to discard; any other entry stays. An expired answer
     * waiting in the field moves into the notice it frees.
     */
    fun discard(sessionKey: String, id: Long) = change(sessionKey) { s, tick ->
        if (s.unsent?.id != id) s else s.copy(unsent = null).let { if (it.answer?.expired == true) it.expire(tick) else it }
    }

    /**
     * Moves the composer of [from] to [to] (a chat made temporary or ordinary): draft, photos, note and unsent text, on a
     * fresh revision, so an edit drawn before is dropped. False, with nothing changed, while a send of [from] is being
     * stored or either key is a deleted chat with a send in flight.
     */
    fun move(from: String, to: String): Boolean {
        var moved = false
        book.update { b ->
            val entry = b.entries[from]
            moved = from !in b.gone && to !in b.gone && entry?.sending != true
            if (!moved) return@update b
            val rest = b.copy(entries = b.entries - from, rested = b.rested - from - to,
                lastProtectionLoss = if (entry != null && from != to) Any() else b.lastProtectionLoss)
            if (entry == null) rest else rest.copy(entries = rest.entries + (to to entry.copy(revision = b.counter + 1)), counter = b.counter + 1)
        }
        return moved
    }

    /** The chat was deleted with the user's confirmation: its entry goes, and a send failing later brings nothing back. */
    fun remove(sessionKey: String) = book.update { b ->
        val inFlight = b.entries[sessionKey]?.sending == true
        b.copy(entries = b.entries - sessionKey, rested = b.rested - sessionKey, gone = if (inFlight) b.gone + sessionKey else b.gone,
            lastProtectionLoss = if (!inFlight && sessionKey in b.entries) Any() else b.lastProtectionLoss)
    }

    /** Waits for the sends in flight now. */
    internal suspend fun settle() = job.children.toList().joinAll()

    /** The cached tables are being cleared: every entry goes and every send still in flight is cancelled. */
    internal fun clear() {
        book.update { Book(counter = it.counter, generation = it.generation + 1) }
        job.children.forEach { it.cancel() }
    }

    private fun change(sessionKey: String, f: (ComposerState, Long) -> ComposerState) = book.update { b ->
        if (sessionKey in b.gone) b else b.with(sessionKey, f)
    }

    /** [f] gets the entry and a fresh number for a revision or id. */
    private fun Book.with(sessionKey: String, f: (ComposerState, Long) -> ComposerState): Book {
        val tick = counter + 1
        val next = f(of(sessionKey) ?: ComposerState(revision = tick), tick) // no record: a revision no edit was based on
        if (!next.idle()) return copy(entries = entries + (sessionKey to next), rested = rested - sessionKey, counter = tick)
        // Idle: dropped, but on the revision it had, so an edit of the field drawn from it still applies.
        return copy(entries = entries - sessionKey, rested = rested + (sessionKey to next.revision), counter = tick,
            lastProtectionLoss = if (sessionKey in entries) Any() else lastProtectionLoss)
    }
}
