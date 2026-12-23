package pl.rycerz.apofis.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.settings.ThemeMode

/** What [ApofisTheme] provides with the frosted glass switch on: raised glass with blur, or the blur-off tokens without. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class BlurThemeTest {
    @get:Rule
    val rule = createComposeRule()

    private data class Case(val mode: ThemeMode, val seed: SeedSchemes?, val pure: Boolean)
    private data class Seen(val colors: ApofisColors, val scheme: ColorScheme, val blur: Boolean)

    private var case by mutableStateOf(Case(ThemeMode.LIGHT, null, false))
    private var seen: Seen? = null

    private fun show() = rule.setContent {
        val c = case
        ApofisTheme(c.mode, dynamicColor = c.seed != null, pureBlack = c.pure, reduceMotion = true, blur = true, seed = c.seed) {
            seen = Seen(ApofisTheme.colors, MaterialTheme.colorScheme, ApofisTheme.blur)
        }
    }

    private fun at(c: Case): Seen {
        case = c
        rule.waitForIdle()
        return seen!!
    }

    @Test
    fun aPaletteThatCannotKeepContrastOnGlassGetsNoBlur() {
        show()
        assertTrue("control: the app's own palette is blurred", at(Case(ThemeMode.LIGHT, null, false)).blur)
        // The static light page with a softer ink: no translucent fill keeps the placeholder at 4.5:1.
        val s = at(Case(ThemeMode.LIGHT, SeedSchemes(light = staticScheme(false).copy(onSurface = Color(0xFF363636)), dark = staticScheme(true)), false))
        assertEquals(apofisColors(s.scheme, dark = false), s.colors)
        assertEquals(false, s.blur)
    }
}
