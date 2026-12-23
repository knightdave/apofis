package pl.rycerz.apofis.ui.image

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.test.espresso.Espresso
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.images.Decoded
import pl.rycerz.apofis.images.ImageInput
import pl.rycerz.apofis.ui.markdown.Themed
import pl.rycerz.apofis.ui.markdown.onebitPng
import androidx.test.core.app.ApplicationProvider

/** The full-screen viewer: bounded zoom and pan, close by Back or the button. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ImageViewerTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val image = hasContentDescription("Image")

    /** A square bitmap handed over at once, so the viewer shows it in its first frames. */
    private fun square(): ViewerDecode {
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        return { _, _, _ -> Decoded.Ok(bitmap) }
    }

    private fun open() {
        rule.setContent { Themed { ImageViewer(ViewerImage.Data(ByteArray(1), "image/png"), onClose = {}, square()) } }
    }

    private fun bounds() = rule.onNode(image).fetchSemanticsNode().boundsInRoot

    @Test
    fun aPictureCannotBeZoomedOrPannedOutOfReach() {
        val viewport = Size(400f, 800f)
        val image = Size(400f, 300f)
        fun check(scale: Float, offset: Offset, to: Float, at: Offset) = assertEquals(to to at, clampTransform(scale, offset, image, viewport))
        check(0.2f, Offset(50f, 50f), 1f, Offset.Zero) // no zoom out, no pan
        check(2f, Offset(999f, 999f), 2f, Offset(200f, 0f)) // 800 x 600: sideways only
        check(9f, Offset(5000f, -5000f), 5f, Offset(800f, -350f))
    }

    @Test
    fun pinchAndDoubleTapZoom() {
        open()
        rule.waitForIdle()
        val whole = bounds()
        rule.onNode(image).performTouchInput { doubleClick(center) }
        rule.waitForIdle()
        assertTrue("$whole -> ${bounds()}", bounds().height > whole.height)
        rule.onNode(image).performTouchInput { doubleClick(center) }
        rule.waitForIdle()
        assertEquals(whole, bounds())
        rule.onNode(image).performTouchInput {
            pinch(center - Offset(20f, 0f), center - Offset(150f, 0f), center + Offset(20f, 0f), center + Offset(150f, 0f))
        }
        rule.waitForIdle()
        assertTrue("$whole -> ${bounds()}", bounds().height > whole.height)
    }

    @Test
    fun backAndTheCloseButtonClose() {
        var shown by mutableStateOf(true)
        rule.setContent { Themed { if (shown) ImageViewer(ViewerImage.Data(ByteArray(1), "image/png"), onClose = { shown = false }, square()) } }
        rule.waitForIdle()
        Espresso.pressBack()
        rule.waitForIdle()
        assertFalse(shown)
        shown = true
        rule.waitForIdle()
        val button = rule.onNodeWithContentDescription("Close image").fetchSemanticsNode()
        assertTrue("${button.size}", button.size.width >= 96 && button.size.height >= 96) // 48 dp at xhdpi
        rule.onNodeWithContentDescription("Close image").performClick()
        rule.waitForIdle()
        assertFalse(shown)
    }

    @Test
    fun aPictureOverTheReplyLimitsShowsAMessage() {
        rule.setContent {
            Themed {
                ImageViewer(ViewerImage.Data(onebitPng(2001, 2000), "image/png")) {}
                ImageViewer(ViewerImage.Data(onebitPng(2000, 2000), "image/png")) {}
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Image could not be shown")).fetchSemanticsNodes().size == 1 }
        rule.waitUntil(10_000) { rule.onAllNodes(image).fetchSemanticsNodes().size == 1 }
    }

    /** Large means more than a reply tile's 1024 px. */
    @Test
    fun theViewerDecodesLargerThanATile() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val decoded = runBlocking { decodeForViewer(ctx, ImageInput.Bytes(onebitPng(2000, 10), "image/png"), ReplyLimits) } as Decoded.Ok
        assertEquals(2000, decoded.bitmap.width)
    }
}
