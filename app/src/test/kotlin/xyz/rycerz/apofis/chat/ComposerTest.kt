package xyz.rycerz.apofis.chat

import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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

    /** A user edit made on the current state. */
    private fun type(key: String, text: String) = composer.edit(key, text, composer.current(key).revision)

    private fun fail(key: String, text: String) = runBlocking {
        type(key, text)
        withTimeout(60_000) { composer.sendWithImages(key) { _, _ -> throw IllegalStateException("not stored") }!!.join() }
    }

    @Test
    fun aFailureNeverTouchesTheDraftAndFailuresAreJoined() {
        fail("a", "first")
        type("a", "typing")
        fail("a", "typing") // the draft "typing" is sent and fails too
        assertEquals("", composer.current("a").draft)
        assertEquals("first\n\ntyping", composer.current("a").unsent?.text)
        assertEquals(ComposeError.NOT_STORED, composer.current("a").unsent?.error)
    }

    @Test
    fun putBackGoesBeforeTheDraftAndReplacesABlankOne() {
        fail("a", "first")
        type("a", "second")
        composer.putBack("a")
        assertEquals("first\nsecond", composer.current("a").draft)
        assertNull(composer.current("a").unsent)

        fail("b", "only")
        type("b", "  ")
        composer.putBack("b")
        assertEquals("only", composer.current("b").draft)
    }

    @Test
    fun theFieldEmptiesWhenStoredNotWhenTheSendEnds() = runBlocking {
        type("a", "hello")
        val stored = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<Unit>()
        val send = composer.sendWithImages("a") { _, _ -> stored(); stored.complete(Unit); delivered.await() }!!
        withTimeout(60_000) { stored.await() }
        assertEquals("", composer.current("a").draft) // stored: emptied in that step
        assertFalse(composer.current("a").sending)
        type("a", "next") // typing goes on while the stored send is delivered
        delivered.complete(Unit)
        withTimeout(60_000) { send.join() }
        assertEquals("next", composer.current("a").draft)
    }

    @Test
    fun anEditFromBeforePutBackIsDropped() {
        fail("a", "first")
        type("a", "second")
        val shown = composer.current("a").revision // the frame the text field drew
        composer.putBack("a")
        composer.edit("a", "second!", shown) // a keystroke from that frame, delivered after Put back
        assertEquals("first\nsecond", composer.current("a").draft)

        composer.edit("a", "first\nsecond!", composer.current("a").revision) // typed on the redrawn field
        assertEquals("first\nsecond!", composer.current("a").draft)
    }

    @Test
    fun anEditFromBeforeASendIsDropped() = runBlocking {
        type("a", "hello")
        val shown = composer.current("a").revision
        val release = CompletableDeferred<Unit>()
        val send = composer.sendWithImages("a") { _, _ -> release.await() }!!
        composer.edit("a", "hello!", shown) // the field still showed the sent text
        assertEquals("hello", composer.current("a").draft) // kept, unchanged, until it is stored
        composer.edit("a", "hello!", composer.current("a").revision) // nor any edit while it is sent
        assertEquals("hello", composer.current("a").draft)
        release.complete(Unit)
        withTimeout(60_000) { send.join() }
        assertEquals("", composer.current("a").draft)
    }

    private fun sendOk(key: String) = runBlocking { withTimeout(60_000) { composer.sendWithImages(key) { _, _ -> }!!.join() } }

    @Test
    fun typingRightAfterASuccessfulSendKeepsEveryCharacter() {
        type("a", "first")
        val beforeSend = composer.current("a").revision
        val release = CompletableDeferred<Unit>()
        val send = composer.sendWithImages("a") { _, _ -> release.await() }!!
        val whileSending = composer.current("a").revision // the read-only field showing "first" while it is stored
        release.complete(Unit)
        runBlocking { withTimeout(60_000) { send.join() } }
        composer.edit("a", "first!", whileSending) // a keystroke from that frame must not bring the sent text back
        assertEquals("", composer.current("a").draft)
        val shown = composer.current("a").revision // the empty field drawn once it was stored

        // Keystrokes from that frame arrive one by one: each one applies.
        var typed = ""
        for (ch in "second") {
            typed += ch
            composer.edit("a", typed, shown)
        }
        assertEquals("second", composer.current("a").draft)

        sendOk("a")
        composer.edit("a", "first!", beforeSend) // a keystroke from before the first send
        assertEquals("", composer.current("a").draft)
    }

    @Test
    fun anEditFromBeforeASendIsDroppedAfterTheSendEnded() {
        type("a", "hello")
        val shown = composer.current("a").revision
        sendOk("a")
        composer.edit("a", "hello!", shown)
        assertEquals("", composer.current("a").draft)
        assertTrue(composer.keys.isEmpty()) // idle again, so not kept
    }

    @Test
    fun aRecreatedEntryNeverMatchesARevisionFromBeforeItsEviction() {
        type("a", "hello")
        val beforeSend = composer.current("a").revision
        sendOk("a")
        type("a", "x")
        type("a", "") // the user empties the field: the entry is evicted
        assertTrue(composer.keys.isEmpty())

        composer.edit("a", "hello!", beforeSend)
        assertEquals("", composer.current("a").draft)
        composer.edit("a", "y", composer.current("a").revision)
        assertEquals("y", composer.current("a").draft)

        val beforeClear = composer.current("a").revision
        composer.clear()
        composer.edit("a", "y!", beforeClear)
        assertEquals("", composer.current("a").draft)
        type("a", "z")
        assertEquals("z", composer.current("a").draft)
    }

    @Test
    fun aRemovedKeyUsedAgainGetsANewRevision() {
        val first = composer.current("a").revision // the empty field of the chat's first life
        type("a", "old")
        composer.remove("a")

        val shown = composer.current("a").revision // the same key appears again
        assertTrue(shown > first)
        composer.edit("a", "old!", first) // an edit from the earlier life
        assertEquals("", composer.current("a").draft)
        composer.edit("a", "n", shown) // the first keystroke on the field drawn now
        assertEquals("n", composer.current("a").draft)
    }

    @Test
    fun theObservedRevisionIsTheOneTheFirstEditIsCheckedAgainst() = runBlocking {
        val shown = withTimeout(60_000) { composer.state("a").first() }.revision
        composer.edit("a", "h", shown)
        assertEquals("h", composer.current("a").draft)
    }

    @Test
    fun retainDropsIdleRecordsOfChatsThatNoLongerExist() {
        repeat(1000) { i ->
            type("k$i", "x")
            sendOk("k$i") // idle again, with a revision of its own
        }
        fail("kept", "not stored")
        type("typing", "half")
        assertEquals(1002, composer.idleKeys.size + composer.keys.size)

        composer.retain(setOf("k0"))

        assertEquals(setOf("k0"), composer.idleKeys)
        assertEquals(setOf("kept", "typing"), composer.keys) // text is never dropped
        assertEquals("not stored", composer.current("kept").unsent?.text)
        assertEquals("half", composer.current("typing").draft)
    }

    @Test
    fun discardNeedsTheEntryTheUserSaw() {
        fail("a", "same")
        val first = composer.current("a").unsent!!.id
        composer.discard("a", first)
        assertNull(composer.current("a").unsent)

        fail("a", "same") // a new entry with the same text
        assertNotEquals(first, composer.current("a").unsent!!.id)
        composer.discard("a", first) // the old confirmation counts for nothing
        assertEquals("same", composer.current("a").unsent?.text)

        val joined = composer.current("a").unsent!!.id
        fail("a", "more") // joining makes a new entry too
        composer.discard("a", joined)
        assertEquals("same\n\nmore", composer.current("a").unsent?.text)
    }

    @Test
    fun deletingManyChatsLeavesNoEntries() {
        repeat(200) { i ->
            type("k$i", "draft $i")
            composer.remove("k$i")
        }
        assertTrue(composer.keys.isEmpty())
    }

    @Test
    fun aDeletedChatIsRememberedOnlyWhileItsSendIsInFlight() = runBlocking {
        type("a", "hello")
        val release = CompletableDeferred<Unit>()
        val send = composer.sendWithImages("a") { _, _ -> release.await(); throw IllegalStateException("chat gone") }!!
        composer.remove("a")
        type("a", "late edit") // nothing may recreate a deleted chat
        assertEquals(setOf("a"), composer.keys)
        release.complete(Unit)
        withTimeout(60_000) { send.join() }
        assertTrue(composer.keys.isEmpty())
        assertEquals("", composer.current("a").draft)
    }

    @Test
    fun clearEmptiesEverythingAndEndsSendsInFlight() = runBlocking {
        fail("a", "unsent")
        type("b", "draft")
        type("c", "sending")
        val never = CompletableDeferred<Unit>()
        val send = composer.sendWithImages("c") { _, _ -> never.await(); throw IllegalStateException("not stored") }!!

        composer.clear()

        withTimeout(60_000) { send.join() }
        assertTrue(composer.keys.isEmpty())
        assertFalse(composer.job.children.any { it.isActive })
        assertEquals("", composer.current("c").draft)
        assertNull(composer.current("c").unsent)
    }

    /** The two protection reads of [k] under [name]: the synchronous peek and the current value of the stream (B1). */
    private suspend fun protects(name: String, k: String) {
        assertTrue("$name: the peek protects", composer.isProtected(k))
        assertTrue("$name: the stream lists it", k in composer.protectedKeys.first())
    }

    /** Joins a send of the composer's real dispatcher: a real wait of at most 10 s, whose timeout fails the test. */
    private suspend fun joined(send: Job) = withContext(Dispatchers.Default) { withTimeout(10_000) { send.join() } }

    /** At most 10 s of real time, on [Dispatchers.Default], for [look]: its result, or null when the deadline ended the wait. */
    private suspend fun <T> withinDeadline(look: suspend () -> T): T? = withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { look() } }

    /**
     * A send of the composer held by its store until [release]. The store waits at most 10 s of real time; a wait that
     * ended at the deadline, not at the release, is kept for [assertReleasedInTime], because the send then settles the
     * text as stored and [Job.join] reports nothing.
     */
    private inner class Held {
        val release = CompletableDeferred<Unit>()
        private val expired = AtomicBoolean()

        /** What the store waits on: at most 10 s of real time for [release]; a wait ended by the deadline is recorded. */
        suspend fun awaitRelease() {
            if (withinDeadline { release.await() } == null) expired.set(true)
        }

        fun assertReleasedInTime(what: String) = assertFalse("$what: the held send reached its 10 s deadline before the release", expired.get())
    }

    /** One key per non-idle state, each alone, protects in both reads; a rested revision alone does not. */
    @Test
    fun everyNonIdleStateProtectsAndARestedRevisionDoesNot() = runBlocking {
        val space = "space"
        type(space, " ")
        assertTrue("$space: setup, the named state", composer.current(space).draft == " ")
        protects(space, space)

        val nbsp = "nbsp"
        type(nbsp, "\u00A0") // the six ASCII characters of the Kotlin escape, never the raw character
        assertTrue("$nbsp: setup, the named state", composer.current(nbsp).draft == "\u00A0")
        protects(nbsp, nbsp)

        val sending = "sending" // a reachable composite, not an isolation: a held text send also holds its text
        type(sending, "x")
        val held = Held()
        val send = composer.sendWithImages(sending) { _, _ -> held.awaitRelease() }!!
        try {
            assertNotNull(
                "$sending: the held state was not observed within 10 s",
                withinDeadline {
                    val state = composer.current(sending)
                    assertTrue("$sending: setup, the named state", state.sending && state.draft == "x")
                    protects(sending, sending)
                },
            )
        } finally {
            held.release.complete(Unit)
            joined(send)
        }
        held.assertReleasedInTime(sending)

        val unsent = "unsent"
        type(unsent, "x")
        joined(composer.sendWithImages(unsent) { _, _ -> throw IllegalStateException("not stored") }!!)
        assertTrue("$unsent: setup, the named state", composer.current(unsent).unsent?.text == "x" && composer.current(unsent).draft == "")
        protects(unsent, unsent)

        val unsentPhoto = "unsentPhoto" // unsent with photo digests: an empty draft with a ready photo, whose store fails
        composer.addImages(unsentPhoto, 1).forEach { composer.setImage(it, "d") }
        joined(composer.sendWithImages(unsentPhoto) { _, _ -> throw IllegalStateException("not stored") }!!)
        val photo = composer.current(unsentPhoto)
        assertTrue(
            "$unsentPhoto: setup, the named state",
            photo.unsent != null && photo.unsent.images == listOf("d") && photo.unsent.text == "" && photo.images.isEmpty(),
        )
        protects(unsentPhoto, unsentPhoto)

        val processing = "processing" // a never-observed key
        composer.addImages(processing, 1)
        assertTrue("$processing: setup, the named state", composer.current(processing).images.single().processing)
        protects(processing, processing)

        val ready = "ready"
        val readyId = composer.addImages(ready, 1).single()
        composer.setImage(readyId, "d")
        assertTrue("$ready: setup, the named state", composer.current(ready).images.single().digest == "d")
        protects(ready, ready)

        val failed = "failed" // a composite: setImage(id, null) sets IMAGE_FAILED as well as the failed image
        val failedId = composer.addImages(failed, 1).single()
        composer.setImage(failedId, null)
        assertTrue(
            "$failed: setup, the named state",
            composer.current(failed).images.single().failed && composer.current(failed).note == ComposerNote(NoteKind.IMAGE_FAILED),
        )
        protects(failed, failed)
        val failedAlone = "failed image alone"
        composer.setNote(failed, null)
        assertTrue("$failedAlone: setup, the named state", composer.current(failed).images.single().failed && composer.current(failed).note == null)
        protects(failedAlone, failed)

        val note = "note"
        composer.setNote(note, ComposerNote(NoteKind.FAST_ON))
        assertTrue(
            "$note: setup, the named state",
            composer.current(note).note == ComposerNote(NoteKind.FAST_ON) && composer.current(note).draft == "" && composer.current(note).images.isEmpty(),
        )
        protects(note, note)

        val answer = "answer" // a blank pending answer
        composer.showQuestion(answer, "run-1", "req-1", 1)
        assertTrue("$answer: setup, the named state", composer.current(answer).answer == Answer("run-1", "req-1", 1, ""))
        protects(answer, answer)

        val answering = "answering" // a sending answer
        composer.showQuestion(answering, "run-1", "req-1", 1)
        composer.claimAnswer(answering, "run-1", "req-1", 1, choice = "yes")
        assertTrue("$answering: setup, the named state", composer.current(answering).answer?.sending == true)
        protects(answering, answering)

        val closed = "closed" // a closed-only answer: claimed, then sent
        composer.showQuestion(closed, "run-1", "req-1", 1)
        composer.claimAnswer(closed, "run-1", "req-1", 1, choice = "yes")
        composer.settleAnswer(closed, "run-1", "req-1", 1, AnswerSettle.SENT, { Shown("run-1", "req-1", 1) })
        assertTrue("$closed: setup, the named state", composer.current(closed).answer == null && composer.current(closed).closed == Shown("run-1", "req-1", 1))
        protects(closed, closed)

        composer.current("rested") // the control: a rested revision alone
        assertFalse("rested: the peek does not protect", composer.isProtected("rested"))
        assertFalse("rested: the stream does not list it", "rested" in composer.protectedKeys.first())
    }

    /** A deleted chat is protected by its send in flight alone, in both reads, and released once that send ends. */
    @Test
    fun aDeletedChatStaysProtectedWhileItsSendIsInFlight() = runBlocking {
        type("k", "x")
        val held = Held()
        val send = composer.sendWithImages("k") { _, _ -> held.awaitRelease() }!!
        try {
            assertNotNull(
                "gone key: the held state was not observed within 10 s",
                withinDeadline {
                    composer.remove("k")
                    assertEquals("setup: only the deleted chat's in-flight send remains", -1L, composer.current("k").revision) // GONE: current records nothing for a gone key
                    assertTrue("the peek protects the gone key", composer.isProtected("k"))
                    assertTrue("the stream lists the gone key", "k" in composer.protectedKeys.first())
                },
            )
        } finally {
            held.release.complete(Unit)
            joined(send)
        }
        held.assertReleasedInTime("gone key")
        assertFalse("released once its send ends: the peek", composer.isProtected("k"))
        assertFalse("released once its send ends: the stream", "k" in composer.protectedKeys.first())
    }

    /** The emitted key set is read-only: a consumer cannot remove a draft through it. */
    @Test
    fun anEmittedKeySetCannotRemoveADraft() = runBlocking {
        type("a", "one")
        type("b", "two") // two distinct drafts, so the book's entries are a LinkedHashMap
        val revA = composer.current("a").revision
        val revB = composer.current("b").revision
        val emitted = composer.protectedKeys.first()
        assertEquals("setup: both drafts are listed", setOf("a", "b"), emitted)
        runCatching { (emitted as MutableSet<String>).remove("a") } // the JVM's mutable interface; only its effect is asserted
        assertEquals("a's draft survives", "one", composer.current("a").draft)
        assertEquals("a's revision survives", revA, composer.current("a").revision)
        assertEquals("b's draft survives", "two", composer.current("b").draft)
        assertEquals("b's revision survives", revB, composer.current("b").revision)
        assertTrue("the peek still protects a", composer.isProtected("a"))
        assertEquals("the stream still lists both", setOf("a", "b"), composer.protectedKeys.first())
    }

    /** Inspecting a never-observed chat allocates nothing: no revision record, no entry, no emission. */
    @Test
    fun untouchedKeysAllocateNothing() = runBlocking {
        repeat(1000) { i -> assertFalse("k$i: the peek does not protect", composer.isProtected("k$i")) }
        assertTrue("the stream lists none", composer.protectedKeys.first().isEmpty())
        assertTrue("idleKeys empty", composer.idleKeys.isEmpty())
        assertTrue("keys empty", composer.keys.isEmpty())
    }

    /** The stream emits on a real change of protection only: a rested revision, a dropped edit and the same keys emit nothing. */
    @Test
    fun protectionChangesOnlyOnARealChange() = runBlocking {
        val emissions = ArrayList<Set<String>>()
        val collector = scope.launch(Dispatchers.Unconfined) { composer.protectedKeys.collect { emissions += it } }
        try {
            assertEquals(listOf(emptySet<String>()), emissions)
            assertFalse(composer.isProtected("k"))

            val rev = composer.current("k").revision
            assertEquals(listOf(emptySet<String>()), emissions)
            assertFalse(composer.isProtected("k"))

            composer.edit("k", " ", rev)
            assertEquals(listOf(emptySet<String>(), setOf("k")), emissions)
            assertTrue(composer.isProtected("k"))

            composer.edit("k", "late", rev - 1) // a dropped stale edit
            assertEquals(listOf(emptySet<String>(), setOf("k")), emissions)
            assertTrue(composer.isProtected("k"))

            composer.edit("k", "", rev)
            assertEquals(listOf(emptySet<String>(), setOf("k"), emptySet<String>()), emissions)
            assertFalse(composer.isProtected("k"))

            composer.edit("k", "late", rev - 1) // dropped again
            assertEquals(listOf(emptySet<String>(), setOf("k"), emptySet<String>()), emissions)
            assertFalse(composer.isProtected("k"))
        } finally {
            collector.cancel()
        }
    }

    private fun <T> wait(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    /** Photos added and set ready with [digests], in order. */
    private fun ready(key: String, vararg digests: String) =
        composer.addImages(key, digests.size).also { ids -> ids.zip(digests).forEach { (id, d) -> composer.setImage(id, d) } }

    @Test
    fun sendWaitsForProcessing() {
        type(K, "look")
        val (id) = composer.addImages(K, 1)
        val stores = mutableListOf<Pair<String, List<String>>>()
        assertNull(composer.sendWithImages(K) { t, i -> stores += t to i })
        assertFalse(composer.current(K).sending)
        composer.setImage(id, D1)
        wait { composer.sendWithImages(K) { t, i -> stores += t to i }!!.join() }
        assertEquals(listOf("look" to listOf(D1)), stores)
        assertEquals(emptyList<DraftImage>(), composer.current(K).images)
        assertEquals("", composer.current(K).draft)
    }

    @Test
    fun blankTextWithImageSends() {
        ready(K, D1)
        val stores = mutableListOf<Pair<String, List<String>>>()
        wait { composer.sendWithImages(K) { t, i -> stores += t to i }!!.join() }
        assertEquals(listOf("" to listOf(D1)), stores)
        assertEquals(emptyList<DraftImage>(), composer.current(K).images)
        // Nothing at all: still refused.
        assertNull(composer.sendWithImages(K) { _, _ -> error("blank") })
    }

    @Test
    fun failedImageDropped() {
        type(K, "two")
        ready(K, D1)
        val (failed) = composer.addImages(K, 1)
        composer.setImage(failed, null)
        assertEquals(ComposerNote(NoteKind.IMAGE_FAILED), composer.current(K).note)
        val stores = mutableListOf<List<String>>()
        wait { composer.sendWithImages(K) { _, i -> stores += i }!!.join() }
        assertEquals(listOf(listOf(D1)), stores)
        assertEquals(emptyList<DraftImage>(), composer.current(K).images) // the failed thumb left with the send

        // Only a failed photo and no text: nothing to send.
        composer.setImage(composer.addImages(K, 1).single(), null)
        assertNull(composer.sendWithImages(K) { _, _ -> error("nothing ready") })
    }

    @Test
    fun unsentKeepsImages() {
        type(K, "first")
        ready(K, D1)
        wait { composer.sendWithImages(K) { _, _ -> throw IllegalStateException("not stored") }!!.join() }
        val unsent = composer.current(K).unsent!!
        assertEquals("first", unsent.text)
        assertEquals(listOf(D1), unsent.images)
        assertEquals(emptyList<DraftImage>(), composer.current(K).images)

        type(K, "second")
        ready(K, D2)
        composer.putBack(K)
        val s = composer.current(K)
        assertEquals("first\nsecond", s.draft)
        assertEquals(listOf(D1, D2), s.images.map { it.digest })
        assertEquals(2, s.images.map { it.id }.toSet().size)
        assertNull(s.unsent)
    }

    @Test
    fun removeWhileProcessing() {
        type(K, "text")
        val (id) = composer.addImages(K, 1)
        composer.removeImage(K, id)
        composer.setImage(id, D1) // the job finishing later sets nothing
        assertEquals(emptyList<DraftImage>(), composer.current(K).images)
        val stores = mutableListOf<List<String>>()
        wait { composer.sendWithImages(K) { _, i -> stores += i }!!.join() }
        assertEquals(listOf(emptyList<String>()), stores)
    }

    @Test
    fun referencedImagesCoversDrafts() {
        ready(K, D1)
        composer.addImages(K, 1) // processing: no file yet
        composer.setImage(composer.addImages("apofis-b", 1).single(), null) // failed
        type("apofis-c", "x")
        ready("apofis-c", D2)
        assertEquals(setOf(D1, D2), composer.referencedImages())

        val d3 = sha(byteArrayOf(3))
        ready("apofis-d", d3)
        wait { composer.sendWithImages("apofis-d") { _, _ -> throw IllegalStateException("not stored") }!!.join() }
        assertEquals(setOf(D1, D2, d3), composer.referencedImages()) // unsent photos too
        composer.remove("apofis-c")
        assertEquals(setOf(D1, d3), composer.referencedImages())
    }

    @Test
    fun moreThanTenPutBackRefused() {
        val ten = (1..10).map { sha(byteArrayOf(it.toByte(), 9)) }
        ready(K, *ten.toTypedArray())
        wait { composer.sendWithImages(K) { _, _ -> throw IllegalStateException("not stored") }!!.join() }
        val one = ready(K, D1).single()
        composer.putBack(K)
        assertNull(composer.current(K).unsent)
        assertEquals(11, composer.current(K).images.size)
        assertNull(composer.sendWithImages(K) { _, _ -> error("over the cap") })
        val s = composer.current(K)
        assertEquals(ComposerNote(NoteKind.IMAGES_LIMIT), s.note)
        assertEquals(11, s.images.size)
        assertFalse(s.sending)
        composer.removeImage(K, one)
        val stores = mutableListOf<List<String>>()
        wait { composer.sendWithImages(K) { _, i -> stores += i }!!.join() }
        assertEquals(listOf(ten), stores)
    }

    @Test
    fun twentyJoinedInUnsentRefusedAndReferenced() {
        val all = (1..20).map { sha(byteArrayOf(it.toByte(), 9)) }
        for (part in all.chunked(10)) {
            ready(K, *part.toTypedArray())
            wait { composer.sendWithImages(K) { _, _ -> throw IllegalStateException("not stored") }!!.join() }
        }
        assertEquals(all, composer.current(K).unsent!!.images)
        composer.putBack(K)
        assertEquals(all, composer.current(K).images.map { it.digest })
        assertNull(composer.sendWithImages(K) { _, _ -> error("over the cap") })
        assertEquals(ComposerNote(NoteKind.IMAGES_LIMIT), composer.current(K).note)
        assertEquals(all.toSet(), composer.referencedImages())
    }

    @Test
    fun blankPartsNotJoined() {
        fun failWith(text: String, vararg digests: String) {
            type(K, text)
            ready(K, *digests)
            wait { composer.sendWithImages(K) { _, _ -> throw IllegalStateException("not stored") }!!.join() }
        }
        // Put back: a blank unsent text leaves the draft as it is; a blank draft takes the unsent text.
        failWith("", D1)
        type(K, "hello")
        composer.putBack(K)
        assertEquals("hello", composer.current(K).draft)
        wait { composer.sendWithImages(K) { _, _ -> }!!.join() }
        failWith("caption", D1)
        composer.putBack(K)
        assertEquals("caption", composer.current(K).draft)
        wait { composer.sendWithImages(K) { _, _ -> }!!.join() }

        // Whitespace only counts as blank too, on either side.
        failWith("  ", D1)
        type(K, "hello")
        composer.putBack(K)
        assertEquals("hello", composer.current(K).draft)
        wait { composer.sendWithImages(K) { _, _ -> }!!.join() }
        failWith("caption", D1)
        type(K, "  ")
        composer.putBack(K)
        assertEquals("caption", composer.current(K).draft)
        wait { composer.sendWithImages(K) { _, _ -> }!!.join() }

        // The unsent join: blank on either side is left out; two captions join as before.
        failWith("", D1)
        failWith("second", D2)
        assertEquals("second", composer.current(K).unsent!!.text)
        failWith("", D1)
        assertEquals("second", composer.current(K).unsent!!.text)
        failWith("third", D2)
        assertEquals("second\n\nthird", composer.current(K).unsent!!.text)
        composer.discard(K, composer.current(K).unsent!!.id)
        failWith("  ", D1)
        failWith("fourth", D2)
        assertEquals("fourth", composer.current(K).unsent!!.text)
        failWith("  ", D1)
        assertEquals("fourth", composer.current(K).unsent!!.text)
    }
}
