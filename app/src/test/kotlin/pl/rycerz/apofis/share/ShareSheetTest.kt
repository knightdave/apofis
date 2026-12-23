package pl.rycerz.apofis.share

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import pl.rycerz.apofis.OPEN_CHAT
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.notify.chatUri
import pl.rycerz.apofis.ui.DrawerButton
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.NewChatButton
import pl.rycerz.apofis.ui.chat.ChatActions
import pl.rycerz.apofis.ui.chat.ChatScreen
import pl.rycerz.apofis.ui.chat.ChatUiState
import pl.rycerz.apofis.ui.chat.ComposerMode
import pl.rycerz.apofis.ui.chat.StatusLine
import pl.rycerz.apofis.ui.drawer.NewChatState
import pl.rycerz.apofis.ui.image.LocalImageStore
import pl.rycerz.apofis.ui.image.LocalThumbCache
import pl.rycerz.apofis.ui.windowShot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import pl.rycerz.apofis.db.SessionEntity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import androidx.lifecycle.viewModelScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.R
import pl.rycerz.apofis.ShareToken
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.ComposerState
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.sync.isTemporaryKey
import pl.rycerz.apofis.ui.AppNav
import pl.rycerz.apofis.ui.ChatRoute
import pl.rycerz.apofis.ui.drawer.DrawerViewModel
import pl.rycerz.apofis.ui.drawer.TemporaryFixture
import pl.rycerz.apofis.ui.theme.ApofisTheme

internal const val SHARED_T = "apofis-tmp-shared"
internal const val SHARED_A = "apofis-a"

/**
 * The app's chat route over [TemporaryFixture]'s database and server, through a real container connected to it: as
 * AppNav does, one route and one view model owner per connection, so a switch shows the new connection's chat.
 */
abstract class ShareFixture : TemporaryFixture() {
    @get:Rule
    val rule = queuedRule()

    protected val app: Application = ApplicationProvider.getApplicationContext()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    protected lateinit var container: AppContainer
    private val owners = HashMap<Long, ViewModelStoreOwner>()
    private var shown by mutableStateOf(true)
    protected val url: String get() = server.url("/").toString()

    protected fun str(id: Int, vararg args: Any): String = app.getString(id, *args)

    protected fun newContainer(): AppContainer {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        return AppContainer(app, CredentialStore(app) { key }) { db }.also { container = it }
    }

    /** Connects to the fixture's server, then [seed]s (a new server's cache is cleared by the switch), then stores [lastChat]. */
    /** [block] on this thread, failing the test after 60 s instead of hanging it. */
    protected fun <T> bounded(block: suspend CoroutineScope.() -> T): T = runBlocking { withTimeout(60_000, block) }

    protected fun connect(lastChat: String?, seed: suspend () -> Unit = {}) = bounded {
        container.connect(Credentials(url, "key-1"))
        seed()
        lastChat?.let {
            container.preferences.lastChat = it
            container.connected()!!.fresh = false // that chat was opened
        }
    }

    private fun ownerOf(conn: Connected) = owners.getOrPut(conn.generation) {
        object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
    }

    protected fun show(content: @Composable () -> Unit) = rule.setContent {
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) { if (shown) content() }
    }

    /**
     * The chat route of the container's current connection, with the image store and thumbnails MainActivity provides.
     * [before] is composed into the same composition, ahead of the route.
     */
    protected fun compose(before: @Composable () -> Unit = {}) = show {
        val conn = container.connection.collectAsState().value
        if (conn != null) {
            key(conn) {
                CompositionLocalProvider(LocalImageStore provides container.imageStore, LocalThumbCache provides conn.thumbs) {
                    before()
                    ChatRoute(container, conn, ownerOf(conn), 0, onSettings = {}, onConnection = {})
                }
            }
        }
    }

    /**
     * Takes everything down before the fixture closes the database (also when an assertion failed): the route leaves the
     * composition, then every drawer this fixture's owners hold and the container's own work (its connections and
     * composer included) are cancelled and have ended, or the test fails after 60 s.
     */
    protected fun finish() {
        shown = false
        rule.waitForIdle()
        val drawers = owners.values.map { ViewModelProvider.create(it.viewModelStore)[DrawerViewModel::class].viewModelScope.coroutineContext.job }
        owners.values.forEach { it.viewModelStore.clear() }
        bounded {
            (drawers + container.scope.coroutineContext.job).forEach { it.cancelAndJoin() }
            settled()
        }
    }

    protected fun inRoute(lastChat: String?, seed: suspend () -> Unit = {}, body: () -> Unit) {
        newContainer()
        try {
            connect(lastChat, seed)
            compose()
            body()
        } finally {
            finish()
        }
    }

    /** The drawer of the route composed for the current connection. */
    protected fun drawer(): DrawerViewModel =
        ViewModelProvider.create(owners.getValue(container.connection.value!!.generation).viewModelStore)[DrawerViewModel::class]

    protected fun waitSelected(condition: (String?) -> Boolean): String {
        rule.waitUntil(10_000) { runCatching { condition(drawer().selected.value) }.getOrDefault(false) }
        return drawer().selected.value!!
    }

    /**
     * The fresh chat an Accept from [old] opened, once its draft is [done]. The route's scope goes on only as the
     * rule's clock advances, and the fill's Room work runs between its steps: neither the selection nor a first write
     * shows that the whole fill has run, so [done] names the complete expected state (see [filled]).
     */
    protected fun acceptedFrom(old: String, done: (ComposerState) -> Boolean): String {
        val k = waitSelected { it != null && it != old }
        try {
            rule.waitUntil(10_000) { done(composerOf(k)) }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("the fill did not end as expected: ${composerOf(k)}", e)
        }
        return k
    }

    /** The whole fill: the text, every image ready in order, and the one note (written last). */
    protected fun filled(text: String, digests: List<String> = emptyList(), note: ComposerNote? = null): (ComposerState) -> Boolean = { s ->
        s.draft == text && s.images.map { it.digest } == digests && s.images.none { it.processing || it.failed } && s.note == note
    }

    protected fun visible(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    protected fun waitVisible(text: String) = rule.waitUntil(10_000) { visible(text) }
    protected fun waitGone(text: String) = rule.waitUntil(10_000) { !visible(text) }

    /** Offers a share whose reading gives [text], [images] and [notes]; returns it once it is in the slot. */
    protected fun offer(text: String = "Shared words", images: List<ByteArray> = emptyList(), notes: Set<NoteKind> = emptySet()): Share = bounded {
        container.readSharedItems = { Share(text, images, notes) }
        container.offerShare(ShareIntent.Text("read by the hook"))
        container.pendingShare.await { it != null }!!
    }

    protected fun photo(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    protected fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Every row of every table of the cache. */
    protected fun tables(): List<String> = db.query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name", null).use { names ->
        generateSequence { if (names.moveToNext()) names.getString(0) else null }.toList()
    }.filter { it != "room_master_table" && it != "android_metadata" }.flatMap { t ->
        db.query("SELECT * FROM `$t`", null).use { c ->
            generateSequence { if (c.moveToNext()) t + (0 until c.columnCount).map { c.getString(it) } else null }.toList()
        }
    }

    protected fun sessionKeys(): Set<String> = db.query("SELECT `key` FROM SessionEntity", null).use { c ->
        generateSequence { if (c.moveToNext()) c.getString(0) else null }.toSet()
    }

    /** Requests that change something on the server (a plain start only reads). */
    protected fun writes() = lines().filterNot { it.startsWith("GET ") }

    protected fun imageFiles(): List<String> = File(app.filesDir, "images").list().orEmpty().sorted()

    protected fun composerOf(key: String): ComposerState = container.composer.current(key)

    /** Another write holds the database (a fresh row waits for it) until [release]. */
    protected inner class HeldDatabase {
        private val locked = CompletableDeferred<Unit>()
        private val released = CompletableDeferred<Unit>()
        private val job = side.launch(Dispatchers.IO) { db.withTransaction { locked.complete(Unit); released.await() } }
        init { bounded { locked.await() } }
        fun release() = bounded {
            released.complete(Unit)
            job.join()
        }
    }
}

// A share published off the main thread must reach the composition only as the rule's clock steps, on the test thread.
private fun queuedRule(): ComposeContentTestRule =
    createComposeRule(ComposeUiTestConfig(StandardTestDispatcher(TestCoroutineScheduler()), testTimeout = Duration.INFINITE))

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class ShareSheetTest : ShareFixture() {
    private val accept get() = str(R.string.share_accept)
    private val cancel get() = str(R.string.share_cancel)
    private val title get() = str(R.string.share_title)

    private fun seedA() = suspend {
        session(SHARED_A, onServer = true)
        message(SHARED_A)
    }

    /** What Cancel and a lost Accept must leave as it was. */
    private fun everything(vararg keys: String) =
        listOf(drawer().selected.value, tables(), writes(), container.preferences.lastChat, imageFiles()) + keys.map { composerOf(it) }

    @Test
    fun cancelLeavesEverythingAsItWas() = inRoute(SHARED_T, {
        session(SHARED_T, onServer = true)
        message(SHARED_T)
        session(SHARED_A)
        pending(SHARED_A)
    }) {
        waitSelected { it == SHARED_T }
        container.composer.edit(SHARED_T, "", "my draft")
        container.composer.edit(SHARED_A, "", "other draft")
        rule.waitForIdle()
        val before = everything(SHARED_T, SHARED_A)

        offer(images = listOf(photo(Color.RED)))
        waitVisible(title)
        assertTrue(visible(str(R.string.share_deletes_temporary)))
        rule.onNodeWithText(cancel).performClick()
        waitGone(title)
        assertNull(container.pendingShare.value)
        assertEquals(before, everything(SHARED_T, SHARED_A))
        assertEquals(emptyList<String>(), writes())
    }

    @Test
    fun acceptOpensNewChatWithDraft() = inRoute(SHARED_A, seedA()) {
        waitSelected { it == SHARED_A }
        container.composer.edit(SHARED_A, "", "mine")
        val before = composerOf(SHARED_A)
        val photos = listOf(photo(Color.RED), photo(Color.BLUE))
        offer("Look at these", photos, setOf(NoteKind.SHARE_TEXT_CUT, NoteKind.SHARE_IMAGES_FAILED))
        waitVisible(str(R.string.share_images_failed))
        rule.onNodeWithText(accept).performClick()
        val k = acceptedFrom(SHARED_A, filled("Look at these", photos.map(::sha), ComposerNote(NoteKind.SHARE_IMAGES_FAILED)))
        waitGone(title)
        waitVisible("Look at these") // the composer shows the draft
        assertEquals(before, composerOf(SHARED_A)) // the old chat's draft is untouched
        assertFalse(isTemporaryKey(k))
        composerOf(k).images.forEach { assertNotNull(container.imageStore.read(it.digest!!)) }
        assertNull(container.pendingShare.value)
        assertEquals(emptyList<String>(), writes()) // nothing is sent
    }

    @Test
    fun acceptFromTemporaryLeavesIt() = inRoute(SHARED_T, {
        session(SHARED_T, onServer = true)
        message(SHARED_T)
    }) {
        routes["DELETE /api/sessions/$SHARED_T"] = { json(500, "{}") }
        waitSelected { it == SHARED_T }
        offer()
        waitVisible(str(R.string.share_deletes_temporary))
        rule.onNodeWithText(accept).performClick()
        val k = acceptedFrom(SHARED_T) { it.draft == "Shared words" }
        bounded { drawer().leavesEnded() }

        assertEquals(listOf("DELETE /api/sessions/$SHARED_T"), deletes())
        rule.waitUntil(10_000) { SHARED_T in drawer().rows.value.chats() } // not deleted: listed again
        assertEquals(ComposerNote(NoteKind.TEMPORARY_NOT_DELETED), composerOf(k).note)
        waitVisible(str(R.string.chat_temporary_not_deleted))
    }

    /** Accepts [share] directly, as the sheet would for [selected], with [open] standing in for the drawer's step. */
    private fun acceptAs(share: Share, selected: String, open: suspend (String, () -> Boolean, (String) -> Unit) -> String?): Boolean =
        bounded { container.acceptShare(ShareToken(share, container.connection.value!!.generation, selected), open) }

    @Test
    fun switchAfterPutReshows() = inRoute(SHARED_A, seedA()) {
        waitSelected { it == SHARED_A }
        val a = offer("first share", listOf(photo(Color.RED)))
        waitVisible("first share")
        val old = drawer()
        val ok = acceptAs(a, SHARED_A) { sel, claim, fill ->
            container.connect(Credentials(server.url("/other/").toString(), "key-1")) // another server: a new cache
            old.openFreshChatIf(sel, claim, fill)
        }
        assertFalse(ok)
        assertEquals(a, container.pendingShare.value)
        val fresh = waitSelected { it != null } // the new server's own new chat
        waitVisible("first share") // shown again over the new connection
        assertEquals(setOf(fresh), sessionKeys())
        assertEquals("", composerOf(fresh).draft)
        assertEquals(emptySet<String>(), runBlocking { container.composer.protectedKeys.first() })
        assertEquals(emptyList<String>(), imageFiles()) // the stored photo went with the old cache
    }

    @Test
    fun doubleAcceptConsumesOnce() = inRoute(SHARED_A, seedA()) {
        waitSelected { it == SHARED_A }
        val shot = photo(Color.RED)
        offer("only once", listOf(shot))
        waitVisible(title)
        val keys = sessionKeys()
        val held = HeldDatabase() // the first Accept waits for its fresh row while the second is pressed
        try {
            rule.onNodeWithText(accept).performClick()
            rule.onNodeWithText(accept).performClick()
            rule.waitForIdle()
        } finally {
            held.release()
        }
        val k = acceptedFrom(SHARED_A, filled("only once", listOf(sha(shot))))
        waitGone(title)
        rule.waitForIdle()
        assertEquals(keys + k, sessionKeys())
    }

    @Test
    fun sharedCommandTextRunsNothingOnAccept() = inRoute(SHARED_A, {
        seedA()()
        run(SHARED_A, "run-1")
    }) {
        waitSelected { it == SHARED_A }
        val keys = sessionKeys()
        offer("/stop")
        waitVisible(title)
        rule.onNodeWithText(accept).performClick()
        val k = acceptedFrom(SHARED_A, filled("/stop"))
        rule.waitForIdle()
        bounded { container.composer.settle() }
        assertEquals("/stop", composerOf(k).draft) // nothing parsed it
        assertEquals(emptyList<String>(), writes())
        assertEquals(1, bounded { db.activeRunDao().allForSession(SHARED_A) }.size)
    }

    @Test
    fun sheetWaitsForConnection() {
        newContainer()
        try {
            show { AppNav(container) }
            offer("waiting")
            rule.waitUntil(10_000) { visible(str(R.string.connect_title)) }
            assertFalse(visible(title))

            connect(null)
            waitVisible(title)
            assertTrue(visible("waiting"))
        } finally {
            finish()
        }
    }

    @Test
    fun emptyShareOffersOnlyCancel() {
        show { ShareSheet(Share("", emptyList(), setOf(NoteKind.SHARE_IMAGES_FAILED)), temporary = false, onAccept = {}, onCancel = {}) }
        waitVisible(title)
        assertTrue(visible(str(R.string.share_images_failed)))
        assertTrue(visible(cancel))
        assertFalse(visible(accept))
    }

    private val question = UserMessage("u1", "Which plants can share a raised bed with tomatoes?", steered = false, timestamp = FIXED_NOW)
    private val answer = AssistantReply("r1", emptyList(), "Basil, marigolds and lettuce grow well beside tomatoes.", FIXED_NOW)

    /** The sheet over a chat screen with its composer; the chat is drawn from a fixed state, so nothing loads during the capture. */
    private fun sheetShot(name: String, key: String, share: Share, temporary: Boolean) = rule.windowShot(name, hasText(str(R.string.share_title))) {
        ChatScreen(
            ChatUiState(key, "Which plants can share a raised bed", StatusLine.IDLE, listOf(question, answer), ComposerMode.SEND_DISABLED, "", "hermes.example"),
            object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY,
            navigationIcon = { DrawerButton {} }, appBarActions = { NewChatButton(NewChatState.NEW) {} },
        )
        ShareSheet(share, temporary, onAccept = {}, onCancel = {})
    }

    @Test
    @Config(qualifiers = "w360dp-h760dp-xhdpi")
    fun share_sheet() = sheetShot(
        "share_sheet", "apofis-1",
        Share("Tomato bed, June: basil along the south edge, marigolds at the corners, lettuce in the shade of the stakes.", List(3) { ByteArray(1) }, setOf(NoteKind.SHARE_IMAGES_FAILED)),
        temporary = false,
    )

    @Test
    @Config(qualifiers = "w360dp-h760dp-xhdpi")
    fun share_sheet_temporary() = sheetShot("share_sheet_temporary", "apofis-tmp-1", Share("Basil, marigolds and lettuce", emptyList(), emptySet()), temporary = true)

    private fun shown(text: String) = runCatching { rule.onNodeWithText(text).assertIsDisplayed() }.isSuccess

    /** Accept over the archive with the drawer open shows the new chat: the archive and the drawer close, as for a tap. */
    @Test
    fun acceptClosesArchiveAndDrawer() = inRoute(SHARED_A, {
        seedA()()
        db.sessionDao().upsert(
            SessionEntity(
                key = "apofis-old", currentId = "apofis-old", lineageIds = "", title = "Old chat", pinned = false, archived = true,
                startedAt = 1.0, lastActiveAt = 1.0, messageCount = 1, preview = null, stale = false, existsOnServer = true,
            ),
        )
    }) {
        waitSelected { it == SHARED_A }
        rule.onNodeWithContentDescription(str(R.string.drawer_open)).performClick()
        rule.waitUntil(10_000) { shown(str(R.string.settings_title)) }
        rule.onNodeWithText(str(R.string.drawer_archived)).performClick()
        waitVisible(str(R.string.archived_title))
        offer("from the archive")
        waitVisible(title)
        rule.onNodeWithText(accept).performClick()
        acceptedFrom(SHARED_A, filled("from the archive"))
        rule.waitUntil(10_000) { !visible(str(R.string.archived_title)) && !shown(str(R.string.settings_title)) }
        waitVisible("from the archive") // the new chat's composer
    }

    /** A tapped notification while the chat list is open: its chat is shown and the list closes. */
    @Test
    fun aTappedNotificationClosesTheChatListAndShowsItsChat() {
        newContainer()
        try {
            connect(SHARED_A) {
                seedA()()
                session("apofis-b")
                message("apofis-b", "from the other chat")
            }
            show { AppNav(container) }
            rule.waitUntil(10_000) { shown("hello") }
            rule.onNodeWithContentDescription(str(R.string.drawer_open)).performClick()
            rule.waitUntil(10_000) { shown(str(R.string.settings_title)) }

            val tap = Intent(Intent.ACTION_VIEW, chatUri(container.epoch(), "apofis-b")).setClassName(app, OPEN_CHAT)
            assertTrue(bounded { container.openChat(tap) })

            rule.waitUntil(10_000) { shown("from the other chat") && !shown(str(R.string.settings_title)) }
        } finally {
            finish()
        }
    }
}
