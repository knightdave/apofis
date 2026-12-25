package pl.rycerz.apofis.speech

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.icu.util.ULocale
import android.media.AudioManager
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import android.view.textclassifier.TextLanguage
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.util.ReflectionHelpers
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.media.ServerSpeech
import pl.rycerz.apofis.settings.Preferences

private const val A = "The first paragraph is long enough to be a piece of its own, because it has more than one hundred characters."
private const val B = "The second paragraph is long enough as well, so that the server is asked for it while the first one is heard."
private const val C = "The third paragraph is made as well, so that a voice that is slow for once does not leave a gap between them."
private const val D = "The fourth ends the reply."

/** From the tap on the speaker to silence, by the server and by the phone's voice. */
@RunWith(RobolectricTestRunner::class)
class ReadAloudTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val asked = mutableListOf<String>()
    private val heard = mutableListOf<String>()
    private var server: (String) -> String = { it }
    private var end = CompletableDeferred<Unit>() // of the piece that is heard
    private var silenced = 0
    private val reader = ReadAloud(
        app, Preferences(app), scope,
        speak = { text, sound ->
            asked += text
            val said = server(text)
            sound.writeText(if (said.isEmpty()) " ".repeat(44) else said.padEnd(60)) // as long as an empty WAV file, or longer
        },
        play = { sound ->
            heard += sound.readText().trim()
            try {
                end.await()
            } finally {
                if (!end.isCompleted) silenced++
            }
        },
    )

    @After
    fun end() = scope.cancel()

    private val phase get() = reader.now.value?.phase
    private val files get() = File(app.cacheDir, "voice").list().orEmpty().toList()
    private val audio get() = shadowOf(app.getSystemService(AudioManager::class.java))
    private val focus: AudioManager.OnAudioFocusChangeListener
        get() = ReflectionHelpers.callInstanceMethod(audio.lastAudioFocusRequest.audioFocusRequest, "getOnAudioFocusChangeListener")

    private fun until(what: String, seen: () -> Boolean) {
        val limit = System.nanoTime() + 10_000_000_000
        while (!seen()) {
            assertTrue("not seen: $what, but ${reader.now.value} $asked $heard", System.nanoTime() < limit)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
    }

    private fun next() = end.also { end = CompletableDeferred() }.complete(Unit)

    @Test
    fun theNextTwoPiecesAreMadeWhileOneIsHeard() {
        server = { if (it == B) "" else it } // nothing to say in it
        reader.start("chat", "r1", "$A\n\n$B\n\n$C\n\n$D", SpeechWay.HERMES)
        assertEquals(Reading("chat", "r1", SpeechWay.HERMES), reader.now.value)
        until("the first piece") { heard == listOf(A) && asked == listOf(A, B, C) }
        assertEquals(ReadingPhase.SOUNDING, phase)
        next()
        until("the third") { heard == listOf(A, C) && asked.last() == D }
        next()
        until("the last") { heard.last() == D }
        next()
        until("the end") { reader.now.value == null }
        assertEquals(listOf(A, B, C, D), asked)
        assertEquals(emptyList<String>(), files)
    }

    @Test
    fun aFailureIsToldOnceWhatWasMadeIsHeard() {
        server = { if (it == B) throw ApiError.Network(IOException()) else it }
        reader.start("chat", "r1", "$A\n\n$B\n\n$C", SpeechWay.HERMES)
        until("the first piece") { heard == listOf(A) && asked == listOf(A, B) }
        assertEquals(ReadingPhase.SOUNDING, phase)
        next()
        until("the failure") { phase == ReadingPhase.FAILED }
        assertEquals(SpeechProblem.NO_CONNECTION, reader.now.value?.problem)
        assertEquals(listOf(A, B), asked)
        reader.start("chat", "r1", C, SpeechWay.HERMES)
        until("another try") { heard == listOf(A, C) }
        server = { "" }
        reader.start("chat", "r1", "$A\n\n$B", SpeechWay.HERMES)
        until("not a word") { phase == ReadingPhase.FAILED }
        assertEquals(SpeechProblem.NOT_READ to listOf(A, C), reader.now.value?.problem to heard)
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED) // during a call
        reader.start("chat", "r1", A, SpeechWay.HERMES)
        until("the refusal") { phase == ReadingPhase.FAILED }
        assertEquals(SpeechProblem.NO_SOUND to listOf(A, C), reader.now.value?.problem to heard)
    }

    @Test
    fun itEndsAtOnceWhenTheUserOrThePhoneWantsSilence() {
        val ends = listOf<() -> Unit>(
            { reader.stop() },
            { reader.left("chat") },
            { focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) }, // a call
            { app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) }, // the headset was pulled out
        )
        ends.forEachIndexed { i, end ->
            reader.start("chat", "r$i", "$A\n\n$B", SpeechWay.HERMES)
            until("reading $i") { heard.size == i + 1 && files.size == 2 }
            reader.left("other")
            assertEquals(ReadingPhase.SOUNDING, phase)
            end()
            until("silence $i") { reader.now.value == null && silenced == i + 1 && files.isEmpty() }
        }
        reader.start("chat", "r", A, SpeechWay.HERMES)
        until("one") { heard.size == ends.size + 1 }
        val before = focus
        reader.start("chat", "r9", C, SpeechWay.HERMES)
        before.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) // the new one has the sound now
        until("the other in its place") { heard.last() == C && silenced == ends.size + 1 }
        assertEquals("r9", reader.now.value?.reply)
    }

    @Test
    fun thePhonesVoiceSpeaksTheLanguageOfTheText() {
        app.getSystemService(TextClassificationManager::class.java).setTextClassifier(object : TextClassifier {
            override fun detectLanguage(request: TextLanguage.Request): TextLanguage {
                val polish = request.text.contains("Dysk")
                return TextLanguage.Builder().putLocale(ULocale(if (polish) "pl" else "en"), if (request.text.length > 9) 0.9f else 0.2f).build()
            }
        })
        ShadowTextToSpeech.addLanguageAvailability(Locale.forLanguageTag("pl"))
        val text = "Dysk jest prawie pełny, ale można usunąć stare obrazy."
        reader.start("chat", "r1", text, SpeechWay.PHONE)
        until("the voice") { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        val voice = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
        voice.simulateSynthesizeToFileResult(TextToSpeech.SUCCESS) // from now on: it writes the text into the file and says so
        voice.onInitListener.onInit(TextToSpeech.SUCCESS)
        until("the sound") { heard == listOf(text) }
        assertEquals("pl", voice.currentLanguage.language)
        next()
        until("the end") { reader.now.value == null && voice.isShutdown }

        reader.start("chat", "r1", "Why?", SpeechWay.PHONE)
        until("another voice") { shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()) !== voice }
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.ERROR)
        until("the failure") { phase == ReadingPhase.FAILED }
    }

    @Test
    fun theVoiceChosenInAndroidIsNamed() {
        fun named() = runBlocking {
            reader.look()
            reader.waysNow(ServerSpeech.UNKNOWN).phone
        }
        assertNull(named())
        for (name in listOf("Supertonic", "Other")) {
            val service = ComponentName("org.example.${name.lowercase()}", "Voice")
            shadowOf(app.packageManager).installPackage(PackageInfo().apply {
                packageName = service.packageName
                applicationInfo = ApplicationInfo().apply {
                    packageName = service.packageName
                    nonLocalizedLabel = name
                }
            })
            shadowOf(app.packageManager).addServiceIfNotPresent(service)
            shadowOf(app.packageManager).addIntentFilterForService(service, IntentFilter(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE))
            if (name == "Supertonic") assertEquals("Supertonic", named()) // the only one
        }
        assertEquals("", named()) // Android takes one of them and does not say which
        Settings.Secure.putString(app.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH, "org.example.other")
        assertEquals("Other", named())
    }
}
