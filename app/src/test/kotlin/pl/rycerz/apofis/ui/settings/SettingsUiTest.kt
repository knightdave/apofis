package pl.rycerz.apofis.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import pl.rycerz.apofis.settings.Preferences
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.clippedTexts
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The screen over stored preferences (all at their defaults unless a test wrote one). */
@Composable
internal fun StoredSettings(notifications: @Composable () -> Unit = {}, onConnection: () -> Unit = {}, onLicenses: () -> Unit = {}) =
    SettingsScreen(
        remember { Preferences(ApplicationProvider.getApplicationContext()) }, "https://hermes.example:8642/", "0.1.0",
        notifications, onConnection = onConnection, onLicenses = onLicenses, onBack = {},
    )

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class SettingsUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun stored() = Preferences(ApplicationProvider.getApplicationContext())
    private val events = mutableListOf<String>()

    /** The screen bound to stored preferences, as the app shows it. */
    private fun show() = rule.setContent {
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            StoredSettings(onConnection = { events += "connection" }, onLicenses = { events += "licenses" })
        }
    }

    private fun row(text: String) = rule.onNode(hasText(text) and hasClickAction()).performScrollTo()

    @Test
    fun everyChoiceIsStoredAndShown() {
        fun Preferences.switches() = listOf(dynamicColor.value, pureBlack.value, blur.value, enterToSend.value, haptics.value)
        val before = stored().switches()
        val texts = listOf("Dynamic color", "Pure background", "Frosted glass", "Enter sends", "Vibration feedback")
        show()
        for ((text, was) in texts.zip(before)) {
            row(text).performClick()
            row(text).assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState(!was)))
        }
        row("Theme").performClick()
        rule.onNode(hasText("Dark") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        rule.onNodeWithText("Dark", substring = true).assertExists()
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(1.12f) }
        rule.waitForIdle()
        row("Server").performClick()
        row("Open-source licenses").performClick()

        val kept = stored()
        assertEquals(before.map { !it }, kept.switches())
        assertEquals(ThemeMode.DARK, kept.themeMode.value)
        assertEquals(1.1f, kept.chatFontScale.value)
        assertEquals(listOf("connection", "licenses"), events)
    }

    /** The longest Polish strings at double font size in a 320 dp window: no text is cut, every row stays 48 dp. */
    @Test
    @Config(qualifiers = "pl-w320dp-h760dp-xhdpi", fontScale = 2f)
    fun polishAtDoubleSizeInANarrowWindowIsNotClipped() {
        show()
        rule.waitForIdle()
        assertEquals(emptyList<String>(), rule.clippedTexts())
        for (text in listOf("Serwer", "Motyw", "Kolory dynamiczne", "Czyste tło", "Matowe szkło", "Enter wysyła", "Wibracje", "Licencje open source")) {
            row(text).assertHeightIsAtLeast(48.dp)
        }
        row("Motyw").performClick()
        rule.waitForIdle()
        assertEquals("theme sheet", emptyList<String>(), rule.clippedTexts())
    }
}
