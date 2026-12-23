package pl.rycerz.apofis.chat

import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val K = "apofis-a"

private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

private val D1 = sha(byteArrayOf(1))
private val D2 = sha(byteArrayOf(2))

class ComposerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val composer = Composer(scope)

    @After
    fun tearDown() = scope.cancel()

    private fun <T> wait(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    /** A user edit of the field as it is now. */
    private fun type(key: String, text: String) = composer.current(key).let { composer.edit(key, it.answer?.text ?: it.draft, text) }

    /** Photos added and set ready with [digests], in order. */
    private fun ready(key: String, vararg digests: String) =
        composer.addImages(key, digests.size).also { ids -> ids.zip(digests).forEach { (id, d) -> composer.setImage(id, d) } }

    private fun sendOk(key: String) = wait { composer.send(key) { _, _ -> }!!.join() }

    private fun sendFails(key: String) = wait { composer.send(key) { _, _ -> throw IllegalStateException("not stored") }!!.join() }

    private fun fail(key: String, text: String) {
        type(key, text)
        sendFails(key)
    }

    @Test
    fun theFieldEmptiesWhenStoredNotWhenTheSendEnds() = runBlocking {
        type(K, "hello")
        val stored = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<Unit>()
        val send = composer.send(K) { _, _ -> stored(); stored.complete(Unit); delivered.await() }!!
        withTimeout(10_000) { stored.await() }
        assertEquals("", composer.current(K).draft)
        type(K, "next") // typing goes on while the stored send is delivered
        delivered.complete(Unit)
        withTimeout(10_000) { send.join() }
        assertEquals("next", composer.current(K).draft)
    }

    @Test
    fun aSecondSendStoresNothingAndALateKeystrokeBringsNothingBack() {
        type(K, "first")
        val release = CompletableDeferred<Unit>()
        val send = composer.send(K) { _, _ -> release.await() }!!
        assertNull(composer.send(K) { _, _ -> error("twice") })
        composer.edit(K, "first", "first!") // the field takes no edit while it is stored
        assertEquals("first", composer.current(K).draft)
        release.complete(Unit)
        wait { send.join() }
        composer.edit(K, "first", "first!") // typed on the field not yet redrawn
        assertEquals("", composer.current(K).draft)
        composer.edit(K, "", "s") // two edits before a redraw
        composer.edit(K, "s", "se")
        assertEquals("se", composer.current(K).draft)
    }

    @Test
    fun whatCouldNotBeStoredIsKeptApartAndPutBackBeforeTheDraft() {
        fail(K, "first")
        ready(K, D1)
        fail(K, "more")
        type(K, "typing")
        ready(K, D2)
        val unsent = composer.current(K).unsent!!
        assertEquals("first\n\nmore", unsent.text)
        assertEquals(listOf(D1), unsent.images)
        assertEquals(ComposeError.NOT_STORED, unsent.error)
        assertEquals("typing", composer.current(K).draft)

        composer.putBack(K)
        composer.edit(K, "typing", "typing!") // a keystroke from before Put back
        assertEquals("first\n\nmore\ntyping", composer.current(K).draft)
        assertEquals(listOf(D1, D2), composer.current(K).images.map { it.digest })
        assertNull(composer.current(K).unsent)
    }

    @Test
    fun aPhotoAddedWhileAFailingSendIsStoredStays() = runBlocking {
        type(K, "look")
        ready(K, D1)
        val release = CompletableDeferred<Unit>()
        val send = composer.send(K) { _, _ -> release.await(); throw OutOfMemoryError() }!!
        ready(K, D2)
        release.complete(Unit)
        withTimeout(10_000) { send.join() }
        val s = composer.current(K)
        assertFalse(s.sending)
        assertEquals(listOf(D2), s.images.map { it.digest })
        assertEquals("look" to listOf(D1), s.unsent!!.text to s.unsent.images)
    }

    @Test
    fun theLateEndOfOneSendDoesNotEndTheNext() = runBlocking {
        type(K, "one")
        val stored = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        val first = composer.send(K) { _, _ -> stored(); stored.complete(Unit); late.await(); throw IllegalStateException("not delivered") }!!
        withTimeout(10_000) { stored.await() }
        type(K, "two")
        val release = CompletableDeferred<Unit>()
        val second = composer.send(K) { _, _ -> release.await() }!!
        val during = composer.current(K)
        late.complete(Unit)
        withTimeout(10_000) { first.join() }
        assertEquals(during, composer.current(K))
        release.complete(Unit)
        withTimeout(10_000) { second.join() }
        assertEquals(ComposerState(), composer.current(K))
    }

    @Test
    fun whatIsBeingSentIsNotTakenApart() = runBlocking {
        fail(K, "earlier")
        type(K, "look")
        val photo = ready(K, D1).single()
        val release = CompletableDeferred<Unit>()
        val send = composer.send(K) { _, _ -> release.await() }!!
        val during = composer.current(K)
        composer.removeImage(K, photo)
        composer.putBack(K)
        assertFalse(composer.move(K, "apofis-b"))
        assertEquals(during, composer.current(K))
        release.complete(Unit)
        withTimeout(10_000) { send.join() }
        composer.showQuestion(K, Question("run-1", "req-1", 1))
        composer.putBack(K) // the answer hides the draft
        assertEquals("earlier", composer.current(K).unsent?.text)
    }

    @Test
    fun discardNeedsTheEntryTheUserSaw() {
        fail(K, "one")
        val seen = composer.current(K).unsent!!.id
        fail(K, "two") // joined into a new entry
        composer.discard(K, seen)
        assertEquals("one\n\ntwo", composer.current(K).unsent?.text)
        composer.discard(K, composer.current(K).unsent!!.id)
        assertNull(composer.current(K).unsent)
    }

    @Test
    fun aPictureIsWaitedForAndSendsWithoutText() {
        type(K, "look")
        val (id) = composer.addImages(K, 1)
        assertNull(composer.send(K) { _, _ -> error("still processing") })
        composer.setImage(id, D1)
        type(K, "")
        val (failed, removed) = composer.addImages(K, 2)
        composer.setImage(failed, null)
        assertEquals(ComposerNote(NoteKind.IMAGE_FAILED), composer.current(K).note)
        composer.removeImage(K, removed)
        composer.setImage(removed, D2) // finishing later adds nothing
        val stores = mutableListOf<Pair<String, List<String>>>()
        wait { composer.send(K) { t, i -> stores += t to i }!!.join() }
        assertEquals(listOf("" to listOf(D1)), stores)
        assertEquals(emptyList<DraftImage>(), composer.current(K).images)
        assertNull("nothing left to send", composer.send(K) { _, _ -> error("blank") })
    }

    @Test
    fun moreThanTenPicturesPutBackAreNotSent() {
        ready(K, *(1..10).map { sha(byteArrayOf(it.toByte(), 9)) }.toTypedArray())
        sendFails(K)
        val extra = ready(K, D1).single()
        composer.putBack(K)
        assertNull(composer.send(K) { _, _ -> error("over the cap") })
        assertEquals(ComposerNote(NoteKind.IMAGES_LIMIT), composer.current(K).note)
        assertEquals(11, composer.current(K).images.size)
        composer.removeImage(K, extra)
        sendOk(K)
    }

    @Test
    fun anAnswerWhoseQuestionIsReplacedMovesToTheUnsentText() {
        val next = Question("run-1", "req-2", 1)
        type(K, "my draft")
        composer.showQuestion(K, Question("run-1", "req-1", 1))
        type(K, "Downloads")
        composer.showQuestion(K, next)
        assertEquals(Answer(next, ""), composer.current(K).answer)
        assertEquals("Downloads", composer.current(K).unsent?.text)
        assertEquals(ComposeError.ANSWER_EXPIRED, composer.current(K).unsent?.error)
        assertEquals("my draft", composer.current(K).draft)
    }

    @Test
    fun aCommandTypedAsTheAnswerStaysWhenItCannotBeStored() {
        composer.showQuestion(K, Question("run-1", "req-1", 1))
        type(K, "/queue later")
        sendFails(K)
        assertEquals("/queue later", composer.current(K).answer?.text)
        assertFalse(composer.current(K).sending)
        assertNull(composer.current(K).unsent)
    }

    @Test
    fun everyPictureADraftStillNeedsIsReferenced() {
        ready(K, D1)
        composer.addImages(K, 1) // processing: no file yet
        ready("apofis-b", D2)
        sendFails("apofis-b")
        assertEquals(setOf(D1, D2), composer.referencedImages())
    }

    @Test
    fun aChatHoldingSomethingIsProtected() = runBlocking {
        type("draft", " ")
        fail("unsent", "x")
        composer.addImages("photo", 1)
        composer.showQuestion("answer", Question("run-1", "req-1", 1))
        type("emptied", "x")
        type("emptied", "")
        val held = setOf("draft", "unsent", "photo", "answer")
        assertEquals(held, composer.protectedKeys.first())
        for (key in held) assertTrue(key, composer.isProtected(key))
        assertFalse(composer.isProtected("emptied"))
    }

    @Test
    fun aDeletedChatStaysDeletedWhenItsSendFails() = runBlocking {
        type(K, "hello")
        val release = CompletableDeferred<Unit>()
        val send = composer.send(K) { _, _ -> release.await(); throw IllegalStateException("chat gone") }!!
        composer.remove(K)
        release.complete(Unit)
        withTimeout(10_000) { send.join() }
        assertEquals(ComposerState(), composer.current(K))
        assertFalse(composer.isProtected(K))
    }

    @Test
    fun clearEmptiesEverythingAndEndsSendsInFlight() = runBlocking {
        fail("a", "unsent")
        type("b", "draft")
        type("c", "sending")
        val send = composer.send("c") { _, _ -> CompletableDeferred<Unit>().await() }!!
        composer.clear()
        withTimeout(10_000) { send.join() }
        assertEquals(emptySet<String>(), composer.protectedKeys.first())
    }
}
