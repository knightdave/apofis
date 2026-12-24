package pl.rycerz.apofis.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val SERVICE = "voice_recognition_service" // Android's setting

/**
 * A spoken message, turned into text by the phone's speech service ([FakeSpeech], chosen in Android's settings) and by the
 * server (the real add-on and Hermes's own speech to text, with run.sh's stand-in for a model).
 */
@RunWith(AndroidJUnit4::class)
class SpeechE2eTest {
    private val app = AppDriver()

    @get:Rule val evidence = Evidence(app)

    /** Both ways are there, so the first tap on the microphone asks which. */
    @Before
    fun start() {
        app.shell("settings put secure $SERVICE pl.rycerz.apofis.e2e/.FakeSpeech")
        app.freshStart(beforeLaunch = { for (pkg in listOf(APP, "pl.rycerz.apofis.e2e")) app.shell("pm grant $pkg android.permission.RECORD_AUDIO") })
        app.connect(app.directUrl)
        app.click(app.str("chat_speak"))
        // The service is named as Android names it; the test's app has no name of its own.
        app.waitFor("the question who turns speech into text", 15_000) { app.has(app.str("speech_phone_note_named", "pl.rycerz.apofis.e2e")) }
        app.screenshot("speech-choice")
    }

    @After
    fun end() {
        app.shell("settings delete secure $SERVICE")
    }

    @Test
    fun thePhoneShowsTheWordsAndTheUserSendsThem() {
        app.click(app.str("speech_phone"))
        app.waitFor("the words while the user speaks", 15_000) { app.has(FakeSpeech.PARTLY) }
        app.screenshot("speech-phone")
        app.click(app.str("speech_check"))
        app.waitFor("the words in the field", 15_000) { app.composerField()?.text?.toString() == FakeSpeech.SAID }
        app.screenshot("speech-field")
        app.clickTag("composer.send", app.str("chat_send"))
        app.waitFor("the reply", 60_000) { app.has("apofis-e2e-9") }
    }

    @Test
    fun theServerTurnsTheRecordingIntoText() {
        app.click(app.str("speech_hermes"))
        val twoSeconds = Regex("${app.str("speech_listening")}, 0:(0[2-9]|[1-5][0-9])")
        app.waitFor("two seconds of the recording", 15_000) { app.nodes { n -> n.contentDescription?.let(twoSeconds::matches) == true }.isNotEmpty() }
        app.screenshot("speech-hermes")
        app.clickTag("composer.send", app.str("chat_send"))
        app.waitFor("the message and the reply", 60_000) { app.has(FakeSpeech.SAID) && app.has("apofis-e2e-9") }
        if (app.shell("run-as $APP ls cache/speech").isNotBlank()) fail("The recording is still on the phone")
    }
}
