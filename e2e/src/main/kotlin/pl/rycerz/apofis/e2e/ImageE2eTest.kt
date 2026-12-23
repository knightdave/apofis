package pl.rycerz.apofis.e2e

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith

/**
 * A shared photo sent in a temporary chat reaches the server as the app sent it. The JPEG is hashed before the send; the
 * stored row is read after the run ended, and the app's binding, pending rows and bubble are checked after that.
 */
@RunWith(AndroidJUnit4::class)
class ImageE2eTest {
    private val app = AppDriver()

    @get:Rule val name = TestName()

    @get:Rule val evidence = Evidence(app)

    private lateinit var session: String

    @Before
    fun start() {
        app.freshStart()
        session = app.connect(app.directUrl)
    }

    private fun draft() = app.composerField()?.text?.toString()

    @Test
    fun imageSendConfirms() {
        val caption = "apofis image check"
        val image = app.str("chat_image", 1, 1)
        app.share(SMALL, caption)
        app.awaitShareSheet(caption, images = 1, failed = false, accept = true)
        app.click(app.str("share_accept"))
        app.waitFor("a new chat holding the caption and one decoded image", 15_000) {
            app.snapshot().chatKey().let { it != null && it != session } && draft() == caption && app.composerImages() == listOf(image to true)
        }
        app.click(app.str("chat_temporary_on"))
        var key = ""
        app.waitFor("the unsent new chat temporary, the caption and the image moved with it", 10_000) {
            key = app.snapshot().chatKey().orEmpty()
            key.startsWith("apofis-tmp-") && draft() == caption && app.composerImages() == listOf(image to true)
        }
        val staged = app.stagedImage() // the one JPEG the send will carry, hashed before it
        app.send(key, caption)

        if (app.awaitRun(key).optString("status") != "completed") fail("The run did not complete")
        // The stored row: the caption, a blank line, one hint naming the sent JPEG (its digest's first 32) and one [screenshot] line.
        val stored = app.serverMessages(key).filter { it.str("role") == "user" }.singleOrNull()?.str("content").orEmpty()
        val expected = Regex.escape("$caption\n\n") + "\\[Image attached at: [^\\n\\]]*api_${staged.take(32)}\\.jpg]\n\\[screenshot]"
        if (!Regex(expected).matches(stored)) fail("The stored row is not the caption with the sent JPEG's hint: $stored")

        // The app's side, each a separate requirement, each waited for (bounded) while a correct app is still working.
        app.waitFor("no pending send left for the chat", 60_000) {
            app.query("SELECT count(*) FROM PendingSendEntity WHERE sessionKey = '$key';")?.singleOrNull() == "0"
        }
        var bound: String? = null
        app.waitFor("the confirmed send's image in the app's database", 30_000) {
            bound = app.query("SELECT digests FROM ImageBindingEntity WHERE sessionKey = '$key';")?.singleOrNull()
            bound != null
        }
        if (bound != staged) fail("The confirmed send is not bound to the staged JPEG")
        // The bubble, reacquired each time: one decoded, actionable image and no Retry. A loading placeholder (same label,
        // not clickable) or a Retry is "not yet"; only the timeout fails.
        app.waitFor("the bubble with its caption, one decoded image and no failed state", 60_000) {
            val b = revealBubble(caption) ?: return@waitFor false
            app.nodesIn(b) { it.contentDescription?.toString() == image && it.isClickable }.size == 1 &&
                app.nodesIn(b) { it.text?.toString() == app.str("chat_retry") }.isEmpty()
        }
    }

    /**
     * The one user item showing [caption], visible, brought into view through the transcript list (the largest scrollable
     * node of the chat screen, outside the composer area): no tagged item is needed to find that list. Null when the list
     * holds it nowhere or holds it more than once.
     */
    private fun revealBubble(caption: String): AccessibilityNodeInfo? {
        fun bubbles() = app.nodes { it.viewIdResourceName?.startsWith("user:") == true }.filter { n -> app.nodesIn(n) { it.text?.toString() == caption }.isNotEmpty() }
        val screen = app.nodes { it.viewIdResourceName?.startsWith("chat.key:") == true }.singleOrNull() ?: return null
        val bottom = app.nodes { it.viewIdResourceName == "chat.bottom" }.singleOrNull()?.let { Rect().also(it::getBoundsInScreen) }
        fun area(n: AccessibilityNodeInfo) = Rect().also(n::getBoundsInScreen).let { it.width() * it.height() }
        val list = app.nodesIn(screen) { n -> n.isScrollable && !n.isEditable && Rect().also(n::getBoundsInScreen).let { r -> bottom == null || !bottom.contains(r) } }
            .maxByOrNull(::area)
        val shown = { app.nodes { it.isVisibleToUser && it.text != null && !it.isEditable }.map { "${it.text}@" + Rect().also(it::getBoundsInScreen) } }
        return app.seek(list, 40, "transcript too long", "the transcript list is gone", shown) { bubbles().singleOrNull() }
    }
}
