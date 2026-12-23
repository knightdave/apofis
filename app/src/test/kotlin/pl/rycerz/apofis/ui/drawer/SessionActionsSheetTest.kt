package pl.rycerz.apofis.ui.drawer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.theme.ApofisTheme

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class SessionActionsSheetTest {
    @get:Rule
    val rule = createComposeRule()

    private var prompt by mutableStateOf<Prompt?>(Prompt(PromptKind.ACTIONS, "apofis-1", "Garden", pinned = false, archived = false, running = false, token = 1))
    private val called = ArrayList<String>()

    /** The prompt rules of [DrawerViewModel]: dismiss is ignored while an action runs, a failure shows in the prompt. */
    private val actions = object : PromptActions {
        override fun pin(token: Long, pinned: Boolean) {
            called += "pin $pinned"
            prompt = prompt?.copy(busy = true, error = null)
        }
        override fun dismiss(token: Long) {
            if (prompt?.token == token && prompt?.busy == false) prompt = null
        }
        override fun openRename(token: Long) {
            called += "rename"
        }
        override fun openDelete(token: Long) {
            called += "delete"
        }
        override fun archive(token: Long, archived: Boolean) {
            called += "archive $archived"
        }
        override fun confirmDelete(token: Long) {
            called += "confirmed delete"
        }
    }

    private fun host() = rule.setContent {
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
            prompt?.let { PromptHost(it, actions) }
        }
    }

    @Test
    fun aBusySheetStaysOpenSoItsErrorIsSeen() {
        host()
        rule.onNodeWithText("Pin").performClick()
        val roots = rule.onAllNodes(isRoot())
        roots[roots.fetchSemanticsNodes().size - 1].performTouchInput { click(Offset(centerX, 10f)) } // the scrim
        rule.waitForIdle()
        rule.onNodeWithText("Rename").assertIsDisplayed()
        prompt = prompt?.copy(busy = false, error = ActionError.NETWORK) // the pin fails
        rule.waitForIdle()
        rule.onNodeWithText("Can't reach server").assertIsDisplayed()
    }

    @Test
    fun aReadOnlyChatOffersArchiveAlone() {
        prompt = prompt!!.copy(readOnly = true)
        host()
        for ((archived, label) in listOf(false to "Archive", true to "Unarchive")) {
            prompt = prompt!!.copy(archived = archived)
            rule.waitForIdle()
            rule.onNodeWithText(label).assertIsDisplayed()
            for (own in listOf("Rename", "Pin", "Delete")) rule.onNodeWithText(own).assertDoesNotExist()
        }
    }

    @Test
    fun aReadOnlyRowOffersNoMoreToTalkBack() {
        val row = listOf(DrawerRow.Chat("tg", "Backup notes", selected = false, running = false, needsInput = false, readOnly = true))
        val none = object : DrawerActions {}
        var archived by mutableStateOf(false)
        rule.setContent { if (archived) ArchivedScreen(row, none, onBack = {}) else DrawerContent(row, "", false, false, none, {}, {}, {}, {}) }
        fun offered() = rule.onNodeWithText("Backup notes").fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label }
        assertEquals(listOf("Archive"), offered())
        archived = true
        rule.waitForIdle()
        assertEquals(listOf("Unarchive"), offered())
    }

    @Test
    @Config(qualifiers = "w640dp-h220dp-xhdpi")
    fun everyActionCanBeReachedInAShortWindowAndCallsItsOwn() {
        host()
        fun tap(label: String) = rule.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
        for (label in listOf("Rename", "Pin", "Delete")) {
            prompt = prompt!!.copy(busy = false)
            tap(label)
        }
        prompt = prompt!!.copy(busy = false)
        tap("Archive")
        prompt = prompt!!.copy(archived = true)
        tap("Unarchive")
        prompt = Prompt(PromptKind.DELETE, "apofis-1", "Garden", pinned = false, archived = false, running = false, token = 2)
        rule.waitForIdle()
        rule.onNodeWithText("Delete").performClick()
        assertEquals(listOf("rename", "pin true", "delete", "archive true", "archive false", "confirmed delete"), called)
    }
}
