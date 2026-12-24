package pl.rycerz.apofis.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.media.ServerSpeech
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.speech.SpeechWay
import pl.rycerz.apofis.speech.SpeechWays
import pl.rycerz.apofis.ui.theme.ApofisTheme

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "en-w360dp-h760dp-xhdpi")
class SpeechRowTest {
    @get:Rule val rule = createComposeRule()

    private var ways by mutableStateOf(SpeechWays("Parakeetype", ServerSpeech.READY))
    private val inSheet = hasAnyAncestor(isDialog())
    private val row = hasText("Speech to text") and hasClickAction() and !inSheet

    private fun option(name: String) = rule.onNode(hasText(name) and hasClickAction() and inSheet)

    @Test
    fun theRowSaysWhoTurnsSpeechIntoTextAndTheSheetChangesIt() {
        val picked = mutableListOf<SpeechWay>()
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                SpeechSetting(ways, onPick = {
                    picked += it
                    ways = ways.copy(chosen = it)
                }, onOpen = {})
            }
        }
        rule.onNode(row).assert(hasText("Not chosen yet")).performClick()
        option("This phone").assert(hasText("Parakeetype shows the words while you speak")).performClick()
        rule.waitForIdle()
        rule.onNode(row).assert(hasText("This phone, Parakeetype")).performClick()
        option("This phone").assertIsSelected()
        option("Hermes").performClick()
        rule.waitForIdle()
        rule.onNode(row).assert(hasText("Hermes"))
        assertEquals(listOf(SpeechWay.PHONE, SpeechWay.HERMES), picked)
        rule.runOnIdle { ways = ways.copy(server = ServerSpeech.OFF) }
        rule.onNode(row).assert(hasText("Speech to text is off on your server")) // chosen, but not there now
        rule.runOnIdle { ways = SpeechWays() }
        rule.onNode(row).assert(hasText("Not available"))
    }

    @Test
    fun aWayThatIsNotThereSaysWhyAndHowToGetIt() {
        val commit = "0123456789abcdef0123456789abcdef01234567"
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) { SpeechSheet(ways, {}, {}, commit) }
        }
        val install = "hermes plugins install knightdave/apofis/server/apofis-media --ref $commit --enable"
        for ((server, why, command) in listOf(
            Triple(ServerSpeech.ADDON_NEEDED, "Needs the add-on on your server", install),
            Triple(ServerSpeech.ADDON_OLD, "Needs a newer add-on on your server", "hermes plugins remove apofis-media && $install"),
            Triple(ServerSpeech.OFF, "Speech to text is off on your server", null),
        )) {
            rule.runOnIdle { ways = SpeechWays("", server) }
            option("Hermes").assert(hasText(why)).assertIsNotEnabled()
            if (command != null) {
                rule.onNode(hasText(command) and inSheet).performScrollTo()
                rule.onNode(hasText("hermes gateway restart", substring = true) and inSheet).assertExists() // without it nothing changes
            } else rule.onNode(hasText("hermes plugins", substring = true) and inSheet).assertDoesNotExist()
        }
        rule.runOnIdle { ways = SpeechWays(null, ServerSpeech.READY) }
        option("This phone").assert(hasText("No speech service on this phone")).assertIsNotEnabled()
    }
}
