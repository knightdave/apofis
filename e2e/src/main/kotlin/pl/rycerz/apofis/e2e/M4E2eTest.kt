package pl.rycerz.apofis.e2e

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith

/**
 * Temporary chats and the per-chat model choice. temporaryToggleMarks runs with no live transport and
 * modelPickIsReachable sends nothing either.
 */
@RunWith(AndroidJUnit4::class)
class M4E2eTest {
    private val app = AppDriver()

    @get:Rule val name = TestName()

    @get:Rule val evidence = Evidence(app)

    private val offline get() = name.methodName == "temporaryToggleMarks"
    private lateinit var session: String

    @Before
    fun start() {
        if (offline) {
            session = app.connectThenOffline()
        } else {
            app.freshStart()
            session = app.connect(app.directUrl)
        }
    }

    @After
    fun cleanUp() {
        if (offline) app.clearThenOnline()
    }

    /** The chat title (by its tag) reads [title]. */
    private fun titled(title: String) = app.snapshot().let { t -> t.tagged("chat.title").any { title in t.texts(it) } }

    private fun openDrawer() {
        app.click(app.str("drawer_open"))
        app.waitFor("the open drawer", 10_000) { app.snapshot().tagged("chat.title").isEmpty() && app.has(app.str("settings_title")) }
    }

    /** Back until the chat shows again (a first Back may only close the keyboard). */
    private fun closeDrawer() {
        repeat(3) {
            app.device.pressBack()
            val end = SystemClock.uptimeMillis() + 3_000
            while (SystemClock.uptimeMillis() < end) {
                if (runCatching { app.snapshot().tagged("chat.title").size == 1 }.getOrDefault(false)) return
                SystemClock.sleep(300)
            }
        }
        fail("The chat did not come back after closing the drawer")
    }

    /**
     * Every text of the drawer's chat list, top to bottom, the whole list inspected: scrolled to its start, then page by
     * page to its end, each page merged on its overlap with the one before. Reaching neither end within the bound, or
     * losing the list node, fails "inconclusive: drawer too long to inspect": it never returns a partial walk. Never taps.
     */
    private fun drawerLabels(): List<String> {
        val tooLong = "drawer too long to inspect"
        openDrawer()
        val panel = app.nodes { it.viewIdResourceName == "drawer.panel" }.singleOrNull() ?: fail("No drawer panel")
        val list = app.nodesIn(panel) { it.isScrollable && !it.isEditable }.firstOrNull() // not the search field
        fun page() = app.nodesIn(list ?: panel) { it.text != null && it.isVisibleToUser && !it.isEditable }
            .sortedBy { Rect().also(it::getBoundsInScreen).top }.map { it.text.toString() }
        fun toEnd(action: Int, each: (List<String>) -> Unit) {
            if (list == null) return // a list that fits: one page
            repeat(40) { if (!app.scrollStep(list, action, tooLong, ::page)) return else each(page()) }
            fail("inconclusive: $tooLong")
        }
        toEnd(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {}
        var all = page()
        toEnd(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) { all = mergePages(all, it) }
        closeDrawer()
        return all
    }

    /** Makes the open, never-created empty chat temporary; returns its new key. */
    private fun toggleOn(): String {
        app.click(app.str("chat_temporary_on"))
        var key: String? = null
        app.waitFor("a temporary chat titled as one", 10_000) {
            titled(app.str("chat_temporary_title")) && app.snapshot().chatKey()?.takeIf { it.startsWith("apofis-tmp-") }.also { key = it } != null
        }
        return key!!
    }

    @Test
    fun temporaryToggleMarks() {
        val temporary = app.str("chat_temporary_title")
        val before = drawerLabels().count { it == temporary }
        val key = toggleOn()
        if (app.chatRow(key) == null || app.chatRow(session) != null) fail("The toggle did not move the chat to its temporary key")
        val after = drawerLabels().count { it == temporary }
        if (after != before) fail("The whole drawer lists $after temporary chats, $before before the toggle: it lists the open one")
        app.log("toggled on: titled as temporary, its row moved, the whole drawer lists no row for it ($before other temporary rows)")
        app.click(app.str("chat_temporary_off"))
        app.waitFor("an ordinary new chat again", 10_000) {
            titled(app.str("chat_new_title")) && app.snapshot().chatKey().let { it != null && !it.startsWith("apofis-tmp-") }
        }
        app.log("toggled back")
    }

    @Test
    fun temporaryChatGoneAfterLeaving() {
        val key = toggleOn()
        app.send(key, "Test 7. Reply with exactly: apofis-e2e-7")
        // The server refuses a delete while a run holds the session: the turn must have ended before the leave, on the
        // server and on the phone (no run it follows, no pending send).
        app.awaitRun(key)
        app.awaitLocalSettlement(key)
        val row = app.chatRow(key)?.takeIf { it.onServer } ?: fail("The chat is not on the server")
        val targets = deleteTargets(key, row.currentId, row.lineage) // read before the leave: a left chat has no row
        app.click(app.str("drawer_new_chat"))
        app.waitFor("another chat open", 10_000) { app.snapshot().chatKey().let { it != null && it != key } }
        app.waitFor("every id of the left chat gone from the server", 60_000) { targets.all(app::sessionGone) }
        app.waitFor("the left chat gone from the app's database", 30_000) { app.chatRow(key) == null }
        // The note the app puts into the next chat when the delete failed, read from that chat's notes.
        val note = app.nodes { it.viewIdResourceName == "chat.notes" }.any { n -> app.nodesIn(n) { it.text?.toString() == app.str("chat_temporary_not_deleted") }.isNotEmpty() }
        if (note) fail("The app says the temporary chat was not deleted")
        // The drawer is not observed here: which rows it draws is covered by the app's unit tests.
    }

    /**
     * Zero starts: the model sheet is reachable through the palette, the alternative is picked and stored, and Server
     * default is restored the same way; nothing is sent.
     */
    @Test
    fun modelPickIsReachable() {
        chooseModel(session, alternative())
        chooseModel(session, null)
    }

    /** The picked model answers: the stand-in model names the model it was sent to. */
    @Test
    fun modelChoiceReachesRun() {
        val pick = alternative()
        chooseModel(session, pick) // proved stored before anything is sent
        val prompt = "Automated app test 8. Without using any tool, reply with one short line that includes apofis-e2e-8 and your model."
        app.send(session, prompt) // replaces the draft: Send is never pressed on a draft starting with "/"
        app.waitFor("a reply from ${pick.second}", 120_000) { app.snapshot().replyWith(prompt, "Model: ${pick.second}") != null }
    }

    /** (provider slug, model) of a model of run.sh's server that is not its default. */
    private fun alternative() = app.modelOptions().getString("provider") to "stand-in-b"

    /**
     * Opens the model menu through the palette (its row tapped in the app's window by its own action) and chooses [pick]
     * (slug to model) under More models, where the search for its id leaves one row, or, null, the server's default in the
     * menu. The rows of models are the checkable ones; nothing here depends on the names the app gives them. Before
     * returning, i.e. before any send: the sheet is gone (its handle) and the chat's stored provider and model equal the
     * pick field by field (both empty for the server's default).
     */
    private fun chooseModel(key: String, pick: Pair<String, String>?) {
        val handle = app.str("sheet_handle")
        fun sheet(): AccessibilityNodeInfo? = app.appRoots().firstOrNull { r -> app.nodesIn(r) { it.contentDescription?.toString() == handle }.isNotEmpty() }
        fun inSheet(match: (AccessibilityNodeInfo) -> Boolean) = sheet()?.let { app.nodesIn(it, match) }.orEmpty()
        fun buttons(label: String) = inSheet { it.text?.toString() == label }.mapNotNull(app::clickableOf).filter { it.isEnabled }

        app.setField(app.composerField() ?: fail("No composer"), "/m")
        app.paletteRow("model")
        app.waitFor("the model menu", 10_000) { inSheet { it.isHeading && it.text?.toString() == app.str("model_title") }.isNotEmpty() }
        if (pick != null) {
            app.waitFor("the models loaded", 20_000) { // More models is enabled then
                if (inSheet { it.text?.toString() == app.str("model_load_failed") }.isNotEmpty()) fail("The model list failed to load")
                buttons(app.str("model_more")).isNotEmpty()
            }
            app.clickNode("More models", buttons(app.str("model_more")).firstOrNull() ?: fail("More models is gone"))
            app.waitFor("the model search", 10_000) { inSheet { it.isEditable }.isNotEmpty() }
            app.setField(inSheet { it.isEditable }.singleOrNull() ?: fail("Expected one model search"), pick.second)
        }
        fun row() = if (pick == null) buttons(app.str("model_default")).firstOrNull { it.isCheckable } else inSheet { it.isCheckable && it.isClickable }.singleOrNull()
        app.waitFor("the row to choose", 10_000) { row() != null }
        app.clickNode("the chosen row", row() ?: fail("The chosen row is gone"))
        app.waitFor("the model sheet gone", 10_000) { sheet() == null }
        val want = "${pick?.first.orEmpty()}|${pick?.second.orEmpty()}"
        app.waitFor("the chat's stored model choice $want", 10_000) {
            app.query("SELECT ifnull(provider, '') || '|' || ifnull(model, '') FROM SessionEntity WHERE key = '$key';")?.singleOrNull() == want
        }
    }
}

/** Two pages of one list joined: [next] without its longest start that repeats the end of [all]. */
fun mergePages(all: List<String>, next: List<String>): List<String> {
    val k = (minOf(all.size, next.size) downTo 0).first { all.takeLast(it) == next.take(it) }
    return all + next.drop(k)
}
