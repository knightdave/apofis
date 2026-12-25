package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.media.ServerSpeech
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.speech.SpeechPhase
import pl.rycerz.apofis.speech.SpeechProblem
import pl.rycerz.apofis.speech.SpeechState
import pl.rycerz.apofis.speech.SpeechWay
import pl.rycerz.apofis.speech.SpeechWays
import pl.rycerz.apofis.ui.settings.SpeechSheet
import pl.rycerz.apofis.ui.settings.SpeechUse
import pl.rycerz.apofis.ui.shot
import pl.rycerz.apofis.ui.windowShot

/** The composer with the microphone and in every state of a spoken message, one under the other; and the choice. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "en-w360dp-h760dp-xhdpi")
class SpeechScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    private val wave = MutableStateFlow(List(40) { (it * 7 % 11) / 11f })

    @Composable
    private fun Card(speech: SpeechState?, draft: String = "", mode: ComposerMode = ComposerMode.SEND_DISABLED) = Composer(
        draft, mode, { _, _ -> }, { false }, {}, onSpeak = {},
        bar = speech?.let { { SpeechBar(it, draft, wave, onDrop = {}, onDone = {}, onRetry = {}) } },
    )

    @Test
    fun speech_states() = rule.shot("speech_states", ThemeMode.DARK) {
        Column(Modifier.background(MaterialTheme.colorScheme.surface), Arrangement.Top) {
            Card(null)
            Card(null, mode = ComposerMode.STOP)
            Card(SpeechState(1, SpeechWay.HERMES, seconds = 7))
            Card(SpeechState(1, SpeechWay.PHONE))
            Card(SpeechState(1, SpeechWay.PHONE, seconds = 63, heard = "delete the disk images older than half a year, but keep the Debian one"), "To the disk:")
            Card(SpeechState(1, SpeechWay.HERMES, SpeechPhase.STOPPED, seconds = 180))
            Card(SpeechState(1, SpeechWay.HERMES, SpeechPhase.WORKING))
            Card(SpeechState(1, SpeechWay.HERMES, SpeechPhase.FAILED, problem = SpeechProblem.NO_CONNECTION))
        }
    }

    @Test
    fun speech_sheet() = rule.windowShot("speech_sheet", hasText("Speech to text")) {
        SpeechSheet(SpeechUse.WRITE, SpeechWays("Dictation", ServerSpeech.READY, SpeechWay.PHONE), {}, {})
    }
}
