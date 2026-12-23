package pl.rycerz.apofis.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.R
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.clippedTexts
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class DialogTest {
    @get:Rule
    val rule = createComposeRule()

    private var enabled by mutableStateOf(true)
    private val events = mutableListOf<String>()
    private var error = Color.Unspecified

    private fun show(text: String = "Body text") = rule.setContent {
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            error = MaterialTheme.colorScheme.error
            ApofisDialog("Delete chat?", "Delete", { events += "confirm" }, "Cancel", { events += "dismiss" }, true, enabled) { Text(text) }
        }
    }

    private fun labelColor(label: String): Color {
        val node = rule.onNode(hasText(label) and hasAnyAncestor(isDialog()) and androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNode()
        val results = ArrayList<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(results)
        return results.single().layoutInput.style.color
    }

    @Test
    fun theButtonsAnswerAndADestructiveOneIsInErrorColor() {
        enabled = false
        show()
        val delete = rule.onNode(hasText("Delete") and hasClickAction()).assertHeightIsAtLeast(48.dp)
        delete.assertIsNotEnabled().performClick()
        assertEquals(emptyList<String>(), events)
        enabled = true
        delete.assertIsEnabled().performClick()
        rule.onNode(hasText("Cancel") and hasClickAction()).performClick()
        assertEquals(listOf("confirm", "dismiss"), events)
        assertEquals(error, labelColor("Delete"))
        assertNotEquals(error, labelColor("Cancel"))
    }

    /** At double size in a narrow window a long text scrolls inside the dialog; it is never cut and the buttons stay. */
    @Test
    @Config(qualifiers = "pl-w320dp-h480dp-xhdpi", fontScale = 2f)
    fun longPolishTextScrollsAndIsNotClipped() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        show(listOf(R.string.chat_cancel_text_attempted, R.string.drawer_delete_text, R.string.drawer_delete_running, R.string.server_change_text).joinToString("\n\n") { context.getString(it) })
        rule.waitForIdle()
        assertEquals(emptyList<String>(), rule.clippedTexts())
        rule.onNode(hasText("Delete") and hasClickAction()).assertIsDisplayed()
        rule.onNode(hasText("Cancel") and hasClickAction()).assertIsDisplayed()
        rule.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and androidx.compose.ui.test.hasAnyDescendant(hasText("Ta wiadomość", substring = true)))
            .assertExists()
    }
}
