package xyz.rycerz.apofis.ui.drawer

import android.content.ClipboardManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.Connected
import xyz.rycerz.apofis.R
import xyz.rycerz.apofis.db.MessageEntity
import xyz.rycerz.apofis.db.SessionEntity
import xyz.rycerz.apofis.sync.OtherRef
import xyz.rycerz.apofis.sync.envelope
import xyz.rycerz.apofis.sync.jsonResponse
import xyz.rycerz.apofis.sync.listRow
import xyz.rycerz.apofis.sync.otherKey
import xyz.rycerz.apofis.sync.page
import xyz.rycerz.apofis.ui.chat.ReaderNav

/**
 * The open switch through the real route: the production drawer lists other clients' chats beside the own ones and a tap
 * opens the read-only page, while the own refresh, rename and history keep their exact requests. The drawer is the route
 * fixture's production factory with its fixed clock; no host is attached by the fixture.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class OthersFlipTest : ReaderRouteFixture() {
    override val substituteHost = false

    private var zone: TimeZone? = null

    @Before
    fun inUtc() {
        zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun restoreZone() {
        zone?.let { TimeZone.setDefault(it) }
    }

    // ---- the server, the seed and what the drawer must show

    private val firstList = "GET /api/sessions?limit=200&offset=0"
    private val nextList = "GET /api/sessions?limit=200&offset=200"
    private val archivedLookup = "GET /api/sessions/apofis-arch"
    private val readerHistory = "GET /api/sessions/tip-f/messages?limit=500&offset=0&order=oldest&include_compacted=true"
    private val ownHistory = "GET /api/sessions/apofis-a/messages?limit=500&offset=0&order=oldest&include_compacted=true"
    private val ownRename = "PATCH /api/sessions/apofis-a"

    /** Row 4 of the reader's page as a whole, and its last paragraph. */
    private val replyText = "- first\n- second\n\nSee https://example.com/notes for more."
    private val paragraphText = "See https://example.com/notes for more."

    /**
     * Two list pages, the same three pins appended to both, the own archived chat's exact read, the reader's history of tip-f,
     * the own rename and, when [ownRows] are given, the own chat's history. The fixture answers every other request 500.
     */
    private fun serve(ownRows: List<String>?) {
        val T = clock / 1000.0
        val day = 86_400.0
        val pins = listOf(
            listRow("pin_1", title = "Pinned notes", pinned = true, lastActive = T - 20 * day),
            listRow("pa_1", title = "Old router notes", pinned = true, archived = true, lastActive = T - 40 * day),
            listRow("apofis-pa", source = "api_server", title = "Pinned archive", pinned = true, archived = true, lastActive = T - 50 * day),
        )
        val window = listOf(
            listRow("apofis-a", source = "api_server", title = "Garden plans", messages = 2, lastActive = T - 7_200, startedAt = T - 7_200),
            listRow("apofis-n", source = "api_server", title = "Fresh own row", lastActive = T - 600),
            listRow("tip-9", source = "api_server", root = "apofis-r", title = "Router own", messages = 0, lastActive = T - 2 * day, startedAt = T - 2 * day),
        ) + (0..196).map { listRow("cli_$it", title = "Filler $it", lastActive = T - 10 * day - it) }
        val first = page(window + pins, hasMore = true)
        val next = page(
            listOf(
                listRow("tip-f", title = "Backup notes", lastActive = T - 60),
                listRow("stub_1", messages = 0, title = null, preview = null),
                listRow("h_1", hidden = true),
                listRow("apofis-push-9"),
            ) + pins,
        )
        val archivedOwn = envelope(
            listRow("apofis-arch", source = "api_server", title = "Archived plans", messages = 0, archived = true, lastActive = T - 30 * day, startedAt = T - 30 * day),
        )
        val renamed = envelope(listRow("apofis-a", source = "api_server", title = "Garden plans 2", messages = 2, lastActive = T - 7_200, startedAt = T - 7_200))
        routes[firstList] = { jsonResponse(first) }
        routes[nextList] = { jsonResponse(next) }
        routes[archivedLookup] = { jsonResponse(archivedOwn) }
        routes[readerHistory] = { jsonResponse(fixturePage()) }
        routes[ownRename] = { jsonResponse(renamed) }
        if (ownRows != null) routes[ownHistory] = { jsonResponse("""{"session_id":"apofis-a","data":[${ownRows.joinToString(",")}]}""") }
    }

    /** The own rows as the fixture seeds a chat: apofis-a, with [reply] cached when given, archived apofis-arch and apofis-r. */
    private suspend fun seedOwn(reply: String?) {
        val T = clock / 1000.0
        val day = 86_400.0
        val sessions = db.sessionDao()
        sessions.upsert(ownRow("apofis-a", "Garden plans", T - 7_200, messages = 2))
        if (reply != null) db.messageDao().insertAll(listOf(MessageEntity("apofis-a", 0, 1, "assistant", null, reply, null, null, null, null, T - 7_200, null)))
        sessions.upsert(ownRow("apofis-arch", "Archived plans", T - 30 * day, archived = true))
        sessions.upsert(ownRow("apofis-r", "Router own", T - 2 * day))
    }

    /** An own server row with key and current id [key], no alias, and its start at its last activity. */
    private fun ownRow(key: String, title: String, active: Double, messages: Int = 0, archived: Boolean = false) = SessionEntity(
        key = key, currentId = key, lineageIds = "", title = title, pinned = false, archived = archived, startedAt = active,
        lastActiveAt = active, messageCount = messages, preview = "p", stale = false, existsOnServer = true,
    )

    /** Each row as ("header", label), ("chat", key, title) or ("other", presentation key, title), in order. */
    private fun projection(rows: List<DrawerRow>): List<List<Any>> = rows.map { row ->
        when (row) {
            is DrawerRow.Header -> listOf("header", row.label)
            is DrawerRow.Chat -> listOf("chat", row.key, row.title)
            is DrawerRow.Other -> listOf("other", row.ref.key, row.title)
        }
    }

    /** The groups as this server and seed define them: four headers, three own chats and 199 current Others. */
    private fun expectedRows(): List<List<Any>> = listOf(
        listOf("header", GroupLabel.Pinned),
        listOf("other", otherKey("pin_1"), "Pinned notes"),
        listOf("header", GroupLabel.Today),
        listOf("other", otherKey("tip-f"), "Backup notes"),
        listOf("chat", "apofis-n", "Fresh own row"),
        listOf("chat", "apofis-a", "Garden plans"),
        listOf("header", GroupLabel.LastWeek),
        listOf("chat", "apofis-r", "Router own"),
        listOf("header", GroupLabel.Older),
    ) + (0..196).map { listOf("other", otherKey("cli_$it"), "Filler $it") }

    /** Archived as this server and seed define it: two own archived chats and the archived Other between them. */
    private fun expectedArchived(): List<List<Any>> = listOf(
        listOf("chat", "apofis-arch", "Archived plans"),
        listOf("other", otherKey("pa_1"), "Old router notes"),
        listOf("chat", "apofis-pa", "Pinned archive"),
    )

    // ---- the route

    /** The route served, connected, seeded and composed with apofis-a remembered, until the drawer restores it; the request index before composing. */
    private fun begin(reply: String?, ownRows: List<String>? = null): Int {
        serve(ownRows)
        connect(lastChat = "apofis-a") { seedOwn(reply) }
        assertTrue("setup: the fixture attached a host of its own", hostJobs.isEmpty())
        val start = sent.toList().size
        compose()
        waitFor("setup: the own chat was not restored") { runCatching { drawer().selected.value == "apofis-a" }.getOrDefault(false) }
        return start
    }

    /** Exactly one node matches [matcher] and it is displayed; false when none does. */
    private fun shownOnce(matcher: SemanticsMatcher, unmerged: Boolean = false) = count(matcher, unmerged) == 1 && displayed(matcher, unmerged)

    private fun ownChatShows(reply: String) = shownOnce(hasTestTag("chat.key:apofis-a")) && shownOnce(hasText(reply, substring = true))

    private fun assertOnline() = assertTrue("setup: the test device reports a network", bounded { container.online.first() })

    /** The refresh's own witnesses, rows the seed does not hold: apofis-n in the groups and apofis-pa in Archived. */
    private fun ownWitnesses() =
        drawer().rows.value.any { it is DrawerRow.Chat && it.key == "apofis-n" } to drawer().archivedRows.value.any { it is DrawerRow.Chat && it.key == "apofis-pa" }

    /** The one own refresh: started on Main, its job captured, pumped until complete, joined, successful, both own witnesses shown. */
    private fun refreshOwn(): Job {
        val d = drawer()
        val previous = d.refreshJob
        rule.runOnUiThread { d.onOpen() }
        val job = d.refreshJob
        if (job == null || job === previous) throw AssertionError("setup: the own refresh did not start")
        waitFor("setup: the own refresh did not finish") { job.isCompleted }
        bounded { job.join() }
        assertTrue("setup: the own refresh failed", !job.isCancelled && !d.refreshFailed.value)
        waitFor("setup: the own refresh did not publish") { ownWitnesses() == (true to true) }
        rule.waitForIdle()
        return job
    }

    /** The same drawer still holds [job] as its last refresh, completed and successful: no further refresh started. */
    private fun refreshed(job: Job) = drawer().refreshJob === job && job.isCompleted && !job.isCancelled && !drawer().refreshFailed.value

    private fun openPanel() {
        rule.onNode(hasContentDescription(string(R.string.drawer_open)) and hasClickAction()).performClick()
        waitFor("setup: the drawer panel did not open") { count(hasTestTag("drawer.panel") and SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)) == 1 }
    }

    /** One named real-time quiet observation of 300 ms, Android's main looper pumped throughout, then the route UI drained. */
    private fun quiet(phase: String) {
        val quiet = System.nanoTime()
        try {
            waitRoute { System.nanoTime() - quiet >= 300_000_000L }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("setup: the quiet observation $phase did not end", e)
        }
        rule.waitForIdle()
    }

    private fun line(request: RecordedRequest) = "${request.method} ${request.target}"

    private fun header(title: String) = isHeading() and hasText("Read only", substring = true) and hasText(title, substring = true)

    /** Whether [handle] is in the current publication of [conn]'s authority: the first value read, never a wait for presence. */
    private fun published(conn: Connected, handle: OtherRef) = bounded { conn.others.admission.watch(handle).first() }?.ref === handle

    /** WorkManager's work in every state as sorted (tags, state) pairs, its query bounded at 10 s. */
    private fun work(): List<Pair<List<String>, WorkInfo.State>> =
        WorkManager.getInstance(app).getWorkInfos(WorkQuery.fromStates(*WorkInfo.State.values())).get(10, TimeUnit.SECONDS)
            .map { it.tags.sorted() to it.state }.sortedBy { it.toString() }

    /** The own pending state of a dump: sends, outcomes, image bindings and active runs. */
    private fun pendingOf(tables: Map<String, List<String>>) =
        tables.filterKeys { it in listOf("PendingSendEntity", "ReplyOutcomeEntity", "ImageBindingEntity", "ActiveRunEntity") }

    // ---- the reader page's paragraph, its glyphs, the copy key and the clipboard

    /** The unmerged text node of row 4's last paragraph. */
    private fun paragraph(): SemanticsNodeInteraction = rule.onNode(
        SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasText(paragraphText, substring = true) and
            hasAnyAncestor(hasTestTag("reply:r4/b1/c0")),
        useUnmergedTree = true,
    )

    /** The centre of the first glyph of [label] in the paragraph, in the paragraph node's own coordinates. */
    private fun glyph(label: String): Offset {
        val layout = ArrayList<TextLayoutResult>().also { paragraph().fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
        return layout.getBoundingBox(layout.layoutInput.text.text.indexOf(label)).center
    }

    private fun copyKey() {
        paragraph().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
        rule.waitForIdle()
    }

    /** The platform clipboard's text, read on the application context: the route fixture has no host view. */
    private fun clipboardText(): String? = app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()

    private val selectionHandle = SemanticsMatcher("a native selection handle") { node -> node.config.any { it.key.name == "SelectionHandleInfo" } }

    private fun handles() = count(selectionHandle, unmerged = true)

    /** Row 4's footer Copy: under no user row and at or below the bottom of row 4's last text row, which only its footer follows. */
    private fun footerCopy(): SemanticsNodeInteraction {
        val bottom = rule.onNode(hasTestTag("reply:r4/b1/c0"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.bottom
        val userRow = SemanticsMatcher("a user row") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("user:") == true }
        val candidates = rule.onAllNodes(hasContentDescription(string(R.string.chat_copy)) and !hasAnyAncestor(userRow))
            .fetchSemanticsNodes().filter { it.boundsInRoot.top >= bottom }
        assertEquals("fixture: row 4's footer Copy is not unique", 1, candidates.size)
        val id = candidates.single().id
        return rule.onNode(SemanticsMatcher("semantics node $id") { it.id == id })
    }

    /**
     * From the settled own chat: the one own refresh with its exact rows, then the newer Other opened through the real drawer,
     * its reply copied whole and in part, Back to the open panel, and the receipt of every request from [start].
     */
    private fun readThroughTheDrawer(start: Int, p0: Int, receipt: List<String>) {
        assertTrue("setup: the own witnesses are there before the refresh", ownWitnesses() == (false to false))
        assertOnline()
        assertEquals("setup: the own chat is not selected", "apofis-a", drawer().selected.value)
        assertEquals("setup: the own chat is not remembered", "apofis-a", container.preferences.lastChat)
        val before = dump(db)
        val beforeWork = work()

        // refresh: the one own refresh, joined, then the rows as they are
        refreshOwn()
        assertTrue("the newer Other is listed", drawer().rows.value.any { it is DrawerRow.Other && it.title == "Backup notes" })
        assertEquals("the drawer is not own rows plus the index, in place", expectedRows(), projection(drawer().rows.value))
        assertEquals("Archived is not own archived rows plus the archived index", expectedArchived(), projection(drawer().archivedRows.value))
        assertEquals("the refresh changed the selection", "apofis-a", drawer().selected.value)
        val listed = sent.toList()
        assertEquals("the own refresh made another request sequence", listOf(firstList, nextList, archivedLookup), listed.drop(p0).map(::line))
        val p1 = listed.size
        val afterRefresh = dump(db)
        assertEquals(
            "a foreign row reached the own table",
            listOf("apofis-a", "apofis-arch", "apofis-n", "apofis-pa", "apofis-r"),
            bounded { db.sessionDao().all() }.map { it.key }.sorted(),
        )
        assertEquals("the own alias was not followed", "tip-9", bounded { db.sessionDao().get("apofis-r") }?.currentId)

        // open: the panel, then the confirming tap on the newer Other
        openPanel()
        rule.onNode(hasText("Backup notes")).performClick()
        waitFor("the reader did not show the fourth reply") { shownOnce(hasTestTag("reply:r4/b1/c0"), unmerged = true) }
        assertEquals("the reader's header is not shown with its title and mark", 1, count(header("Backup notes")))
        assertEquals("the reader's entry made another request", listOf(readerHistory), sent.toList().drop(p1).map(::line))

        // selection: row 4 copied whole, then an excerpt held, copied by key and dismissed in place
        assertEquals("fixture: the reader page has more than one keyed list", 1, count(hasScrollToKeyAction()))
        rule.onNode(hasScrollToKeyAction()).performScrollToKey("r4/end")
        rule.waitForIdle()
        footerCopy().performClick()
        rule.waitForIdle()
        assertEquals("the whole Copy wrote another text", replyText, clipboardText())
        rule.onNode(hasScrollToKeyAction()).performScrollToKey("r4/b1/c0")
        rule.waitForIdle()
        val f = glyph("for more")
        paragraph().performTouchInput { longClick(f) }
        rule.waitForIdle()
        assertTrue("the selection left the reader", handles() == 2 && count(isDialog()) == 0 && count(marked) == 1)
        copyKey()
        assertEquals("the excerpt Copy wrote another text", "for", clipboardText())
        val s = glyph("See")
        paragraph().performTouchInput {
            advanceEventTime(viewConfiguration.doubleTapTimeoutMillis + 1)
            click(s)
        }
        rule.waitForIdle()
        assertTrue("dismissing the selection left the reader", handles() == 0 && count(marked) == 1)
        assertEquals("the interaction read again", listOf(readerHistory), sent.toList().drop(p1).map(::line))

        // back: to the open panel, which closes by its own dismiss action onto the own chat
        back().performClick()
        waitFor("Back did not return to the open panel") { shownOnce(hasText("Backup notes") and hasClickAction()) && drawer().selected.value == "apofis-a" }
        rule.onNode(hasTestTag("drawer.panel") and SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)).performSemanticsAction(SemanticsActions.Dismiss)
        waitFor("the own chat is not shown after the panel closed") { shownOnce(hasTestTag("chat.key:apofis-a")) }
        quiet("after Back and the panel's dismissal")

        // receipt: every request from the start, in order, and the own state as it was
        val list = sent.toList().drop(start).map(::line)
        assertEquals("the receipt: $list", receipt, list)
        val after = dump(db)
        assertEquals("the reader interaction changed Room", afterRefresh, after)
        assertEquals("the reader interaction changed the own pending state", pendingOf(before), pendingOf(after))
        assertEquals("notification work changed", beforeWork, work())
        assertEquals("the reader interaction changed the remembered chat", "apofis-a", container.preferences.lastChat)
        assertEquals("the reader interaction changed the drawer's selection", "apofis-a", drawer().selected.value)
    }

    // ---- the tests

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theNewerOtherOpensThroughTheRealDrawer() {
        // setup: apofis-a restored with its cached reply; it reads nothing
        val start = begin(reply = "Garden reply")
        waitFor("setup: the own chat is not shown with its reply") { ownChatShows("Garden reply") }
        quiet("before the own chat's request check")
        val settled = sent.toList()
        assertTrue("setup: the own chat read something", settled.drop(start).isEmpty())
        readThroughTheDrawer(start, settled.size, listOf(firstList, nextList, archivedLookup, readerHistory))
    }

    @Test
    fun anOwnRenameStillWorks() {
        // setup: the own chat shown, the device online, the own refresh joined
        begin(reply = "Garden reply")
        waitFor("setup: the own chat is not shown with its reply") { ownChatShows("Garden reply") }
        assertOnline()
        refreshOwn()
        val start = sent.toList().size

        rule.runOnUiThread { drawer().onRenameRequest("apofis-a") }
        val prompt = drawer().prompt.value
        assertTrue("setup: the own rename prompt is missing", prompt != null && prompt.kind == PromptKind.RENAME && prompt.key == "apofis-a")
        rule.runOnUiThread { drawer().confirmRename(prompt!!.token, "Garden plans 2") }
        waitFor("the rename did not finish") { drawer().busyActions() == 0 }
        val phase = sent.toList().drop(start)
        assertEquals("the rename made another request sequence", listOf(ownRename), phase.map(::line))
        val expected = """{"title":"Garden plans 2"}"""
        val body = phase.single().body
        assertTrue(
            "the rename sent another body",
            body != null && body.size > 0 && body.size.toLong() == phase.single().bodySize &&
                body.toByteArray().contentEquals(expected.toByteArray(Charsets.UTF_8)),
        )
        assertEquals("the rename sent another body", expected, body?.utf8())
        assertEquals("the rename did not reach Room", "Garden plans 2", bounded { db.sessionDao().get("apofis-a") }?.title)
    }

    @Test
    fun theArchivedOtherOpensFromArchived() {
        // setup: the own chat shown, the device online, the own refresh joined
        begin(reply = "Garden reply")
        waitFor("setup: the own chat is not shown with its reply") { ownChatShows("Garden reply") }
        assertOnline()
        refreshOwn()

        // open: the panel scrolled to its Archived entry, then Archived
        openPanel()
        val list = hasScrollToKeyAction() and hasAnyAncestor(hasTestTag("drawer.panel"))
        assertEquals("setup: the drawer panel has no single keyed list", 1, count(list))
        rule.onNode(list).performScrollToKey("archived")
        rule.waitForIdle()
        rule.onNode(hasText(string(R.string.drawer_archived)) and hasClickAction()).performClick()
        waitFor("setup: Archived did not open") { shownOnce(hasText(string(R.string.archived_title))) && shownOnce(hasText("Archived plans")) }
        assertTrue("the archived Other is listed in Archived", rule.onAllNodesWithText("Old router notes").fetchSemanticsNodes().isNotEmpty())
        rule.onNode(hasText("Old router notes") and hasClickAction()).performClick()
        waitFor("the archived Other's reader is not shown") { count(header("Old router notes")) == 1 }

        // back: to Archived
        back().performClick()
        waitFor("Back did not return to Archived") { shownOnce(hasText(string(R.string.archived_title))) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anOwnHistoryReadIsAttributedToTheOwnChat() {
        // setup: apofis-a holds no cached row, so its open reads its own history once
        val start = begin(reply = null, ownRows = listOf(msg(1, "user", "own one"), msg(2, "assistant", "own two")))
        waitFor("setup: the own history was not shown") { ownChatShows("own two") }
        rule.waitForIdle()
        val settled = sent.toList()
        assertEquals("the own reopen read something else", listOf(ownHistory), settled.drop(start).map(::line))
        readThroughTheDrawer(start, settled.size, listOf(ownHistory, firstList, nextList, archivedLookup, readerHistory))
    }

    @Test
    fun aStaleTapOpensNothing() {
        // setup: the own chat shown, the device online, the own refresh joined, the panel open
        begin(reply = "Garden reply")
        waitFor("setup: the own chat is not shown with its reply") { ownChatShows("Garden reply") }
        assertOnline()
        val job = refreshOwn()
        openPanel()
        rule.waitForIdle()
        val row = hasText("Backup notes") and hasClickAction() and hasAnyAncestor(hasTestTag("drawer.panel"))
        fun rowShown() = rule.onAllNodes(row).fetchSemanticsNodes().size == 1 && rule.onNode(row).isDisplayed()
        assertTrue("setup: the newer Other is listed", rowShown())

        // setup: the tapped offer and an untapped control offer of the same graph, from the same current rows
        val others = drawer().rows.value.filterIsInstance<DrawerRow.Other>()
        val targets = others.filter { it.ref.key == otherKey("tip-f") }
        assertTrue("setup: the displayed offer is not live", targets.size == 1 && !targets.single().ref.lease.retired)
        val ref = targets.single().ref
        val conn = current()
        val controls = others.filter { it.ref.key == otherKey("pin_1") }
        assertTrue("setup: the control offer is missing", controls.size == 1)
        val control = controls.single().ref
        fun listedBoth() = drawer().rows.value.let { rows -> rows.any { it is DrawerRow.Other && it.ref === ref } && rows.any { it is DrawerRow.Other && it.ref === control } }
        assertTrue(
            "setup: the control offer is missing",
            control !== ref && control.lease !== ref.lease && !control.lease.retired && !ref.lease.retired && published(conn, ref) &&
                published(conn, control) && container.connection.value === conn && conn.isOpen && nav().reading == null && refreshed(job),
        )

        // setup: one committed own row claims both offers' ids, its notification parked
        db.openHelper.writableDatabase.execSQL("INSERT INTO SessionEntity ([key], currentId, lineageIds, title, pinned, archived, startedAt, lastActiveAt, messageCount, preview, stale, existsOnServer, hidden, createStarted) VALUES ('apofis-c', 'pin_1', 'tip-f', NULL, 0, 0, 1.0, NULL, 0, NULL, 0, 0, 0, 0)")
        fun claimsStored() = bounded { db.sessionDao().get("apofis-c") }.let { it != null && it.currentId == "pin_1" && it.lineageIds == "tip-f" }
        assertTrue("setup: the own claims were not stored", claimsStored())
        quiet("before the stale tap")
        assertTrue(
            "setup: the notification was parked",
            rowShown() && published(conn, ref) && published(conn, control) && listedBoth() && !ref.lease.retired && !control.lease.retired && nav().reading == null,
        )
        val onClick = rule.onNode(row).fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.action
        assertNotNull("setup: the stale row did not accept the click", onClick)

        // the stale tap: one click in one UI turn, the page observed on its return
        var cut = -1
        var pageOnReturn: ReaderNav.Page? = null
        rule.runOnUiThread {
            assertTrue(
                "setup: the notification was parked",
                container.connection.value === conn && conn.isOpen && refreshed(job) && listedBoth() && !ref.lease.retired && !control.lease.retired &&
                    nav().reading == null,
            )
            cut = sent.toList().size
            val clicked = onClick!!()
            pageOnReturn = nav().reading
            assertTrue("setup: the stale row did not accept the click", clicked)
            pageOnReturn?.let { page -> assertTrue("setup: the notification was parked", page.ref === ref && !ref.lease.retired && !control.lease.retired) }
        }
        println("page present on click return: " + (pageOnReturn != null))
        val page = pageOnReturn
        rule.waitForIdle()
        waitFor("setup: the stale tap did not resolve") { ref.lease.retired || nav().reading != null }
        quiet("after the stale tap")
        if (page != null) assertTrue("setup: the opened page disappeared", nav().reading === page && page.life.isOpen)

        assertTrue("a stale tap opened the reader", rule.onAllNodes(isHeading() and hasText("Read only", substring = true)).fetchSemanticsNodes().isEmpty())
        assertNull("a stale tap left a page open", nav().reading)
        assertTrue("a stale tap read", sent.toList().drop(cut).isEmpty())

        // the decision withdrew the claimed offer alone
        assertTrue("setup: the graph or its refresh changed after the tap", container.connection.value === conn && conn.isOpen && refreshed(job))
        assertTrue("setup: the own claims were not stored", claimsStored())
        assertTrue("the tap did not withdraw only the claimed offer", ref.lease.retired)
        assertTrue("the tap did not withdraw only the claimed offer", bounded { conn.others.admission.watch(ref).first() } == null)
        assertTrue("the tap did not withdraw only the claimed offer", bounded { conn.others.admission.watch(control).first() }?.ref === control)
        assertTrue("the tap did not withdraw only the claimed offer", !control.lease.retired)
    }
}
