package pl.rycerz.apofis.speech

import android.app.Application
import android.content.ComponentName
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSpeechRecognizer
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.media.ServerSpeech
import pl.rycerz.apofis.settings.Preferences

private const val K = "apofis-a"

/** From the tap on the microphone to the words in the draft, by the phone's service and by the server. */
@RunWith(RobolectricTestRunner::class)
class SpeechTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val composer = Composer(CoroutineScope(SupervisorJob() + Dispatchers.Default))
    private val sent = mutableListOf<String>()
    private val asked = mutableListOf<File>()
    private var server: suspend () -> String = { "From the server." }
    private val speech = Speech(
        app, composer, Preferences(app), scope,
        transcribe = { recording ->
            asked += recording.also { it.writeText("sound") } // the test recorder writes none
            server()
        },
        send = { key, run -> sent += "left $key $run ${composer.current(key).draft}" },
    )
    private val onScreen: (String?) -> Unit = { run -> sent += "shown $run ${composer.current(K).draft}" }

    @After
    fun end() = scope.cancel()

    private val state get() = composer.current(K).speech
    private val service get() = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, seen: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!seen()) {
            assertTrue("not seen: $what, but ${composer.current(K)}", System.nanoTime() < end)
            idle()
            Thread.sleep(2)
        }
    }

    private fun words(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    private fun tell(event: ShadowSpeechRecognizer.() -> Unit) {
        service.event()
        idle()
    }

    private fun start(way: SpeechWay = SpeechWay.PHONE) {
        speech.shown(K, onScreen)
        speech.start(K, way)
        idle()
    }

    @Test
    fun theWordsComeWhileTheUserSpeaksAndEndUpBehindTheDraft() {
        composer.edit(K, "", "Note:")
        start()
        assertTrue(service.lastRecognizerIntent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        tell { triggerOnPartialResults(words("delete the")) }
        assertEquals("delete the", state?.heard)
        tell { triggerOnSegmentResults(words("Delete the images.")) }
        tell { triggerOnPartialResults(words("but keep")) }
        assertEquals("Delete the images. but keep", state?.heard)
        speech.done(K, send = false, run = null)
        assertEquals(SpeechPhase.WORKING, state?.phase)
        tell { triggerOnSegmentResults(words("But keep one.")) }
        assertEquals("Note:", composer.current(K).draft)
        tell { triggerOnEndOfSegmentedSession() }
        assertEquals("Note: Delete the images. But keep one.", composer.current(K).draft)
        assertNull(state)
        assertTrue(service.isDestroyed)
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun aServiceThatEndsAtAPauseIsStartedAgain() {
        start()
        val first = service.lastRecognizerIntent
        tell { triggerOnResults(words("One.")) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertNotSame(first, service.lastRecognizerIntent)
        tell { triggerOnError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) } // the user thinks
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        tell { triggerOnPartialResults(words("two")) }
        speech.done(K, send = true, run = "run-1")
        tell { triggerOnResults(words("Two.")) }
        assertEquals(listOf("shown run-1 One. Two."), sent)
    }

    @Test
    fun aChatThatIsLeftKeepsWhatWasSaid() {
        start()
        tell { triggerOnPartialResults(words("clean the disk")) }
        speech.left(K, onScreen)
        idle()
        tell { triggerOnSegmentResults(words("Clean the disk.")) }
        tell { triggerOnEndOfSegmentedSession() }
        assertEquals("it waits for the user", SpeechPhase.STOPPED to "Clean the disk.", state?.phase to state?.heard)
        speech.done(K, send = false, run = null)
        assertEquals("Clean the disk." to null, composer.current(K).let { it.draft to it.speech })
    }

    @Test
    fun theArrowSendsAlsoWhenTheChatIsLeftBeforeTheWordsAreThere() {
        start()
        speech.done(K, send = true, run = "run-1")
        speech.left(K, onScreen)
        idle()
        tell { triggerOnSegmentResults(words("Clean the disk.")) }
        tell { triggerOnEndOfSegmentedSession() }
        assertEquals(listOf("left $K run-1 Clean the disk."), sent)
    }

    @Test
    fun thePhonesServiceIsNamedAsTheUserKnowsIt() = runBlocking {
        val packages = shadowOf(app.packageManager)
        assertNull(speech.ways(flowOf(ServerSpeech.UNKNOWN)).first().phone)
        val service = ComponentName("org.example.dictation", "org.example.dictation.Service")
        packages.installPackage(PackageInfo().apply {
            packageName = service.packageName
            applicationInfo = ApplicationInfo().apply {
                packageName = service.packageName
                nonLocalizedLabel = "Dictation"
            }
        })
        packages.addServiceIfNotPresent(service)
        packages.addIntentFilterForService(service, IntentFilter(RecognitionService.SERVICE_INTERFACE))
        speech.look()
        assertEquals("a service, but none chosen", "", speech.ways(flowOf(ServerSpeech.UNKNOWN)).first().phone)
        Settings.Secure.putString(app.contentResolver, "voice_recognition_service", service.flattenToShortString())
        speech.look()
        assertEquals("Dictation", speech.ways(flowOf(ServerSpeech.UNKNOWN)).first().phone)
    }

    @Test
    fun threeMinutesAreTheMost() {
        start()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(179))
        assertEquals(SpeechPhase.LISTENING to 179, state?.phase to state?.seconds)
        tell { triggerOnPartialResults(words("and so on")) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        tell { triggerOnEndOfSegmentedSession() }
        assertEquals(SpeechPhase.STOPPED to 180, state?.phase to state?.seconds)
    }

    @Test
    fun silenceAndAFailingServiceSaySo() {
        start()
        speech.done(K, send = true, run = null)
        tell { triggerOnError(SpeechRecognizer.ERROR_NO_MATCH) }
        assertEquals(NoteKind.SPEECH_NOTHING, composer.current(K).note?.kind)
        start()
        assertNull("another try clears the note", composer.current(K).note)
        speech.left(K, onScreen) // back in the chat the user reads why nothing waits there
        idle()
        tell { triggerOnEndOfSegmentedSession() }
        assertEquals(null to NoteKind.SPEECH_NOTHING, state to composer.current(K).note?.kind)
        assertFalse("an empty chat with this note is still an empty chat", composer.isProtected(K))
        start()
        tell { triggerOnPartialResults(words("so far")) }
        tell { triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) }
        assertEquals(NoteKind.SPEECH_NOT_SET_UP to "so far", composer.current(K).let { it.note?.kind to it.draft }) // what was heard is not lost
        assertNull(state)
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun wordsTheUserHasSeenAreNotTakenBack() {
        for (end in listOf<ShadowSpeechRecognizer.() -> Unit>({ triggerOnEndOfSegmentedSession() }, { triggerOnError(SpeechRecognizer.ERROR_NO_MATCH) }, { triggerOnResults(words("")) })) {
            start()
            tell { triggerOnPartialResults(words("Clean the disk")) }
            speech.done(K, send = false, run = null)
            tell(end)
            assertEquals("Clean the disk", composer.current(K).draft)
            composer.edit(K, "Clean the disk", "")
        }
    }

    @Test
    fun aMessageWaitsForThePhotosBesideIt() {
        val photo = composer.addImages(K, 1).single()
        start()
        speech.done(K, send = true, run = null)
        tell { triggerOnResults(words("What is this?")) }
        assertEquals(emptyList<String>() to SpeechPhase.WORKING, sent to state?.phase)
        composer.setImage(photo, "digest")
        idle()
        assertEquals(listOf("shown null What is this?"), sent)
        // One that fails meanwhile, before the words are there or after: nothing goes out without it unseen.
        for (first in listOf(true, false)) {
            composer.edit(K, composer.current(K).draft, "")
            val broken = composer.addImages(K, 1).single()
            start()
            speech.done(K, send = true, run = null)
            if (first) composer.setImage(broken, null)
            tell { triggerOnResults(words("And this?")) }
            composer.setImage(broken, null)
            idle()
            assertEquals(1, sent.size)
            assertEquals("And this?" to NoteKind.IMAGE_FAILED, composer.current(K).let { it.draft to it.note?.kind })
        }
    }

    @Test
    fun aRecordingIsKeptUntilTheServerHasTurnedItIntoText() {
        server = { throw ApiError.Network(IOException()) }
        start(SpeechWay.HERMES)
        speech.done(K, send = true, run = "run-1")
        until("the failure") { state?.phase == SpeechPhase.FAILED }
        assertEquals(SpeechProblem.NO_CONNECTION, state?.problem)
        assertTrue(asked.single().exists())
        server = { "From the server." }
        speech.retry(K)
        until("the message") { sent.isNotEmpty() }
        assertEquals(listOf("shown run-1 From the server."), sent)
        assertEquals("the same recording", asked[0], asked[1])
        until("the recording gone") { !asked[0].exists() }
        assertNull(state)
    }

    @Test
    fun whatIsThrownAwayOrWhoseChatIsDeletedComesBackNowhere() {
        server = { awaitCancellation() }
        for (end in listOf({ speech.drop(K) }, { composer.remove(K) })) {
            asked.clear()
            composer.edit(K, composer.current(K).draft, "Kept")
            start(SpeechWay.HERMES)
            speech.done(K, send = true, run = null)
            until("the server asked") { asked.isNotEmpty() }
            end()
            until("the recording gone") { !asked.single().exists() }
            assertNull(state)
        }
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun aChosenWayIsNeverReplaced() {
        val both = SpeechWays("Dictation", ServerSpeech.READY)
        assertNull("both: the user chooses", both.next)
        assertEquals(SpeechWay.PHONE, both.copy(chosen = SpeechWay.PHONE).next)
        assertEquals(SpeechWay.PHONE, both.copy(server = ServerSpeech.OFF).next)
        assertEquals(SpeechWay.HERMES, both.copy(phone = null).next)
        val gone = both.copy(phone = null, chosen = SpeechWay.PHONE)
        assertNull(gone.next)
        assertTrue("the user can choose the other one", gone.any)
        // A server not reached yet: a recording may wait for it, if that is what the user chose.
        assertEquals(SpeechWay.HERMES, SpeechWays(null, ServerSpeech.UNKNOWN, SpeechWay.HERMES).next)
        assertFalse(SpeechWays(null, ServerSpeech.UNKNOWN).any)
    }
}
