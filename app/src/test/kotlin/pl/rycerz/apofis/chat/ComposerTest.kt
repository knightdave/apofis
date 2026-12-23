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

    /** A user edit made on the current state. */
    private fun type(key: String, text: String) = composer.edit(key, text, composer.current(key).revision)

    /** Photos added and set ready with [digests], in order. */
    private fun ready(key: String, vararg digests: String) =
        composer.addImages(key, digests.size).also { ids -> ids.zip(digests).forEach { (id, d) -> composer.setImage(id, d) } }

    private fun sendOk(key: String) = wait { composer.sendWithImages(key) { _, _ -> }!!.join() }

    private fun sendFails(key: String) = wait { composer.sendWithImages(key) { _, _ -> throw IllegalStateException("not stored") }!!.join() }

    private fun fail(key: String, text: String) {
        type(key, text)
        sendFails(key)
    }

    @Test
    fun theFieldEmptiesWhenStoredNotWhenTheSendEnds() = runBlocking {
        type(K, "hello")
        val stored = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<Unit>()
        val send = composer.sendWithImages(K) { _, _ -> stored(); stored.complete(Unit); delivered.await() }!!
        withTimeout(10_000) { stored.await() }
        assertEquals("", composer.current(K).draft)
        type(K, "next") // typing goes on while the stored send is delivered
        delivered.complete(Unit)
        withTimeout(10_000) { send.join() }
        assertEquals("next", composer.current(K).draft)
    }

    @Test
    fun aLateKeystrokeNeverBringsTheSentTextBack() {
        type(K, "first")
        val beforeSend = composer.current(K).revision
        val release = CompletableDeferred<Unit>()
        val send = composer.sendWithImages(K) { _, _ -> release.await() }!!
        composer.edit(K, "first!", beforeSend)
        composer.edit(K, "first?", composer.current(K).revision) // the field takes no edit while it is stored
        assertEquals("first", composer.current(K).draft)
        release.complete(Unit)
        wait { send.join() }
        composer.edit(K, "first!", beforeSend)
        assertEquals("", composer.current(K).draft)

        val shown = composer.current(K).revision // the empty field: every keystroke of it applies
        composer.edit(K, "s", shown)
        composer.edit(K, "se", shown)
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

        val shown = composer.current(K).revision
        composer.putBack(K)
        composer.edit(K, "typing!", shown) // a keystroke from before Put back
        assertEquals("first\n\nmore\ntyping", composer.current(K).draft)
        assertEquals(listOf(D1, D2), composer.current(K).images.map { it.digest })
        assertNull(composer.current(K).unsent)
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
        assertNull(composer.sendWithImages(K) { _, _ -> error("still processing") })
        composer.setImage(id, D1)
        type(K, "")
        val (failed, removed) = composer.addImages(K, 2)
        composer.setImage(failed, null)
        assertEquals(ComposerNote(NoteKind.IMAGE_FAILED), composer.current(K).note)
        composer.removeImage(K, removed)
        composer.setImage(removed, D2) // finishing later adds nothing
        val stores = mutableListOf<Pair<String, List<String>>>()
        wait { composer.sendWithImages(K) { t, i -> stores += t to i }!!.join() }
        assertEquals(listOf("" to listOf(D1)), stores)
        assertEquals(emptyList<DraftImage>(), composer.current(K).images)
        assertNull("nothing left to send", composer.sendWithImages(K) { _, _ -> error("blank") })
    }

    @Test
    fun moreThanTenPicturesPutBackAreNotSent() {
        ready(K, *(1..10).map { sha(byteArrayOf(it.toByte(), 9)) }.toTypedArray())
        sendFails(K)
        val extra = ready(K, D1).single()
        composer.putBack(K)
        assertNull(composer.sendWithImages(K) { _, _ -> error("over the cap") })
        assertEquals(ComposerNote(NoteKind.IMAGES_LIMIT), composer.current(K).note)
        assertEquals(11, composer.current(K).images.size)
        composer.removeImage(K, extra)
        sendOk(K)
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
        composer.showQuestion("answer", "run-1", "req-1", 1)
        composer.current("idle")
        val held = setOf("draft", "unsent", "photo", "answer")
        assertEquals(held, composer.protectedKeys.first())
        for (key in held) assertTrue(key, composer.isProtected(key))
        assertFalse(composer.isProtected("idle"))
    }

    @Test
    fun aDeletedChatStaysDeletedWhenItsSendFails() = runBlocking {
        type(K, "hello")
        val release = CompletableDeferred<Unit>()
        val send = composer.sendWithImages(K) { _, _ -> release.await(); throw IllegalStateException("chat gone") }!!
        composer.remove(K)
        type(K, "late edit")
        assertTrue("still protected while the send is in flight", composer.isProtected(K))
        release.complete(Unit)
        withTimeout(10_000) { send.join() }
        assertFalse(composer.isProtected(K))
        assertEquals("", composer.current(K).draft)
        assertNull(composer.current(K).unsent)
    }

    @Test
    fun clearEmptiesEverythingAndEndsSendsInFlight() = runBlocking {
        fail("a", "unsent")
        type("b", "draft")
        type("c", "sending")
        val send = composer.sendWithImages("c") { _, _ -> CompletableDeferred<Unit>().await() }!!
        composer.clear()
        withTimeout(10_000) { send.join() }
        assertEquals(emptySet<String>(), composer.protectedKeys.first())
        assertEquals("", composer.current("b").draft)
        assertNull(composer.current("a").unsent)
    }
}
