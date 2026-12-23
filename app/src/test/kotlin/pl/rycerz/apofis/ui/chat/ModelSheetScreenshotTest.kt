package pl.rycerz.apofis.ui.chat

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.ModelOptions
import pl.rycerz.apofis.api.ProviderModels
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.windowShot

/** The model sheet's menu and its list (the current choice checked), and the thinking levels. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ModelSheetScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    private val options = ModelOptions(
        "alpha-large", "alpha",
        listOf(ProviderModels("alpha", listOf("alpha-large", "alpha-small", "alpha-tiny"), "Alpha Subscription"), ProviderModels("beta", listOf("beta-1", "beta-1-mini"), "Beta API")),
    )

    private fun modelShot(name: String, shown: String, mode: ThemeMode, act: () -> Unit = {}) = rule.windowShot(name, hasText(shown), mode, act) {
        ModelSheet(ChoiceSheet.Model(options, used = listOf(ChatModel("beta-1", "beta"))), ChatModel("alpha-small", "alpha", "high"), { _, _ -> }, {}, {}, {})
    }

    @Test
    fun model_sheet() = modelShot("model_sheet", "More models", ThemeMode.DARK)

    @Test
    fun model_list() = modelShot("model_list", "Beta 1 Mini", ThemeMode.LIGHT) { rule.onNodeWithText("More models").performClick() }

    @Test
    fun reasoning_sheet() = rule.windowShot("reasoning_sheet", hasText("High")) {
        ReasoningSheet(ChatModel(reasoning = "medium"), options, onPick = {}, onDismiss = {})
    }
}
