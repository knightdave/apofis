package pl.rycerz.apofis.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val VOICE = "tts_default_synth" // Android's setting

/**
 * A reply read aloud, by the phone's voice ([FakeVoice], chosen in Android's settings) and by the server (the real add-on
 * and Hermes's own text to speech, with run.sh's stand-in for a voice): five seconds of a tone each.
 */
@RunWith(AndroidJUnit4::class)
class ReadAloudE2eTest {
    private val app = AppDriver()
    private val read = app.str("read_aloud")
    private val stop = app.str("read_stop")

    @get:Rule val evidence = Evidence(app)

    /** Both ways are there, so the first tap on the speaker asks which. */
    @Before
    fun start() {
        app.shell("settings put secure $VOICE pl.rycerz.apofis.e2e")
        app.freshStart()
        app.send(app.connect(app.directUrl), "Test 9. Reply with one short sentence that includes apofis-e2e-9")
        app.waitFor("the reply and its speaker", 60_000) { app.hasDesc(read) }
        app.click(read)
        // The voice is named as Android names it; the test's app has no name of its own.
        app.waitFor("the question who reads", 15_000) { app.has(app.str("read_phone_note_named", "pl.rycerz.apofis.e2e")) }
        app.screenshot("read-choice")
    }

    @After
    fun end() {
        app.shell("settings delete secure $VOICE")
    }

    /** Whether the app plays speech now, as Android sees it. */
    private fun sounds() = app.shell("dumpsys audio").lineSequence().any { "type:android.media.MediaPlayer" in it && "state:started" in it && "CONTENT_TYPE_SPEECH" in it }

    private fun waitForSound() {
        app.waitFor("a sound and the crossed speaker under the reply and at the top", 20_000) { app.nodes { it.contentDescription?.toString() == stop }.size == 2 && sounds() }
        app.screenshot("read-on")
    }

    private fun waitForSilence() {
        app.waitFor("silence and the speaker again", 20_000) { app.hasDesc(read) && !app.hasDesc(stop) && !sounds() }
        if (app.shell("run-as $APP ls cache/voice").isNotBlank()) fail("The sound is still on the phone")
    }

    @Test
    fun thePhoneReadsTheReplyToItsEnd() {
        app.click(app.str("speech_phone"))
        waitForSound()
        waitForSilence()
    }

    @Test
    fun theServerReadsTheReplyUntilTheUserStopsIt() {
        app.click(app.str("speech_hermes"))
        waitForSound()
        app.click(stop)
        waitForSilence()
    }
}
