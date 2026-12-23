package pl.rycerz.apofis.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.graphics.asAndroidBitmap
import com.github.takahirom.roborazzi.captureScreenRoboImage
import java.time.LocalDate
import java.time.ZoneOffset
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.SeedSchemes

// Goldens are recorded on one fixed SDK and device (the test class's @Config) so they are byte-stable; change both
// only together with a re-record. The small threshold absorbs antialiasing noise between machines, not layout changes.
private val options = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f))

/** The date every golden shows as today; fixtures use timestamps on it, in UTC. */
val FIXED_TODAY: LocalDate = LocalDate.of(2026, 3, 10)

/** 2026-03-10T11:00Z in epoch seconds. */
val FIXED_NOW: Double = FIXED_TODAY.atTime(11, 0).toEpochSecond(ZoneOffset.UTC).toDouble()

/** No motion, no blur; a [seed] turns dynamic color on with that scheme. */
@Composable
private fun GoldenTheme(mode: ThemeMode, seed: SeedSchemes?, pureBlack: Boolean, content: @Composable () -> Unit) =
    ApofisTheme(mode, dynamicColor = seed != null, pureBlack = pureBlack, reduceMotion = true, blur = false, seed = seed, content = content)

/**
 * Captures [content] alone, after [act] (a tap, for a state only the screen itself can be in). The rule owns the activity, the composition and the clock: frames run until idle and a frame
 * is drawn before the capture, so a golden never shows content that has not been composed or drawn yet.
 */
fun ComposeContentTestRule.shot(name: String, mode: ThemeMode = ThemeMode.LIGHT, seed: SeedSchemes? = null, pureBlack: Boolean = false, act: () -> Unit = {}, content: @Composable () -> Unit) {
    setContent { GoldenTheme(mode, seed, pureBlack) { Box(Modifier.testTag(GOLDEN)) { content() } } }
    waitForIdle()
    act()
    waitForIdle()
    // Roborazzi's own view capture sometimes read nothing Compose had drawn (a page-colored golden, in long runs);
    // Compose's capture waits for a drawn frame, so the golden is that bitmap.
    onNodeWithTag(GOLDEN).captureToImage().asAndroidBitmap().captureRoboImage("src/test/screenshots/$name.png", options)
}

private const val GOLDEN = "golden"

/** A test picture: four colored quarters and a white diagonal, so crop, fit and orientation show. */
fun picture(w: Int, h: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
    val canvas = Canvas(b)
    val paint = Paint()
    listOf(0xFF1E88E5, 0xFFE53935, 0xFF43A047, 0xFFFDD835).forEachIndexed { i, color ->
        paint.color = color.toInt()
        canvas.drawRect((i % 2) * w / 2f, (i / 2) * h / 2f, (i % 2 + 1) * w / 2f, (i / 2 + 1) * h / 2f, paint)
    }
    paint.color = android.graphics.Color.WHITE
    paint.strokeWidth = h / 20f
    canvas.drawLine(0f, 0f, w.toFloat(), h.toFloat(), paint)
}

/**
 * Captures every window after [act], so dialogs and bottom sheets are in the image. The rule owns the activity, the composition and
 * the clock: frames run until idle (enter animations end), then [shown], a node only the modal has, must be displayed
 * before the capture, so a modal that is missing or still hidden fails the test instead of becoming a baseline.
 */
fun ComposeContentTestRule.windowShot(name: String, shown: SemanticsMatcher, mode: ThemeMode = ThemeMode.LIGHT, act: () -> Unit = {}, content: @Composable () -> Unit) {
    setContent { GoldenTheme(mode, seed = null, pureBlack = false, content = content) }
    waitForIdle()
    act()
    waitForIdle()
    onNode(shown).assertIsDisplayed()
    val roots = onAllNodes(isRoot())
    roots.fetchSemanticsNodes().forEachIndexed { i, root ->
        if (root.size.width > 0 && root.size.height > 0) roots[i].captureToImage() // every window drawn before the capture
    }
    captureScreenRoboImage("src/test/screenshots/$name.png", options)
}
