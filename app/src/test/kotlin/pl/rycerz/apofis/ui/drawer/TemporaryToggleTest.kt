package pl.rycerz.apofis.ui.drawer

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.R
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.db.choice
import pl.rycerz.apofis.notify.Notice
import pl.rycerz.apofis.notify.Notifier
import pl.rycerz.apofis.notify.ensureChannels
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.sync.isBeingDeleted
import pl.rycerz.apofis.sync.isTemporaryKey
import pl.rycerz.apofis.ui.ChatRoute
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.Haptics
import pl.rycerz.apofis.ui.theme.LocalHaptics
import androidx.compose.runtime.CompositionLocalProvider

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class TemporaryToggleTest : TemporaryFixture() {
    @get:Rule
    val rule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private fun str(id: Int) = app.getString(id)
    private val composer get() = connected.composer

    /** A fresh drawer on an empty phone: its new, never-created ordinary chat is open. */
    private suspend fun fresh(): Pair<DrawerViewModel, String> {
        val vm = vm()
        return vm to vm.selected.await { it != null }!!
    }

    @Test
    fun toggleOnEmptyChat() = runBlocking<Unit> {
        val (vm, old) = fresh()
        vm.shown(NewChatState.TEMPORARY_OFF)
        val tmp = vm.toggle()!!
        assertTrue(tmp.startsWith("apofis-tmp-"))
        assertEquals(tmp, vm.selected.value)
        assertNull(db.sessionDao().get(old))
        assertFalse(db.sessionDao().get(tmp)!!.existsOnServer)
        vm.shown(NewChatState.TEMPORARY_ON)

        val back = vm.toggle()!! // and back to an ordinary chat
        assertFalse(isTemporaryKey(back))
        assertEquals(back, vm.selected.value)
        assertNull(db.sessionDao().get(tmp))
        assertEquals(listOf(back), db.sessionDao().all().map { it.key })
        assertTrue(requests.isEmpty())
    }

    @Test
    fun buttonStartsNewChatWhenNotEmpty() = runBlocking<Unit> {
        val (vm, old) = fresh()
        pending(old) // a message waits to be sent: no longer empty
        vm.newChat(vm.shown(NewChatState.NEW))
        val next = vm.selected.await { it != old }!!
        assertFalse(isTemporaryKey(next))
        assertNotNull(db.sessionDao().get(old))

        session(A) // on the server
        vm.onSelect(A)
        vm.selected.await { it == A }
        vm.newChat(vm.shown(NewChatState.NEW))
        assertFalse(isTemporaryKey(vm.selected.await { it != A }!!))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun draftImagesNoteAndModelMoveWithToggle() = runBlocking<Unit> {
        val (vm, old) = fresh()
        composer.edit(old, "lost words", composer.current(old).revision)
        composer.sendWithImages(old) { _, _ -> throw IllegalStateException("not stored") }!!.join() // an unsent entry
        composer.edit(old, "half", composer.current(old).revision)
        val ids = composer.addImages(old, 2)
        composer.setImage(ids[0], "d0")
        val note = ComposerNote(NoteKind.FAST_ON)
        composer.setNote(old, note)
        val choice = ChatModel("model-x", "provider-y", "high", true)
        connected.repo.changeChoice(old) { choice }

        val tmp = vm.toggle()!!
        composer.setImage(ids[1], "d1") // still processing at the toggle: lands on the new key
        val moved = composer.current(tmp)
        assertEquals("half", moved.draft)
        assertEquals(listOf("d0", "d1"), moved.images.map { it.digest })
        assertEquals(note, moved.note)
        assertEquals("lost words", moved.unsent?.text)
        assertEquals(choice, db.sessionDao().get(tmp)!!.choice())
        assertFalse(old in composer.keys)
    }

    @Test
    fun toggleRefusedWhileSendIsBeingStored() = runBlocking<Unit> {
        val (vm, old) = fresh()
        composer.edit(old, "hello", composer.current(old).revision)
        val shown = vm.shown(NewChatState.TEMPORARY_OFF)
        val stored = CompletableDeferred<Unit>()
        val send = composer.sendWithImages(old) { _, _ -> stored.await() }!!
        vm.shown(NewChatState.NEW)
        assertNull(vm.toggleTemporary(shown))
        assertEquals(old, vm.selected.value)
        assertEquals("hello", composer.current(old).draft)
        assertTrue(composer.current(old).sending)
        assertEquals(listOf(old), db.sessionDao().all().map { it.key })
        stored.complete(Unit)
        send.join()
    }

    @Test
    fun staleToggleIsDropped() = runBlocking<Unit> {
        session(T, onServer = false)
        deleted(T)
        val vm = vm(lastChat = T)
        val shown = vm.shown(NewChatState.TEMPORARY_ON) // the press begins on "Make this a normal chat"
        pending(T) // a send stored before the release
        db.sessionDao().upsert(db.sessionDao().get(T)!!.copy(createStarted = true))
        vm.shown(NewChatState.NEW)
        var toggled = 0
        vm.newChat(shown) { toggled++ } // the release
        // Waits for the selection lock behind the release: true only if no New chat (and no leave of T) ran first.
        assertTrue(vm.selectTapped(T) { true })
        settled()
        assertFalse(isBeingDeleted(T))
        assertEquals(T, vm.selected.value)
        assertNotNull(db.sessionDao().get(T))
        assertTrue(deletes().isEmpty())
        assertEquals(0, toggled)
    }

    // ---- the bar, the drawer row and the notification ----

    private fun themed(content: @androidx.compose.runtime.Composable () -> Unit) =
        rule.setContent { ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false, content = content) }

    @Test
    fun drawerRowShowsFixedTitle() {
        themed {
            androidx.compose.foundation.layout.Column {
                ChatRow(DrawerRow.Chat(T, "Secret plan", selected = false, running = false, needsInput = false), {}, {}, emptyList())
                ChatRow(DrawerRow.Chat(A, "Garden plans", selected = false, running = false, needsInput = false), {}, {}, emptyList())
            }
        }
        rule.onNodeWithText(str(R.string.chat_temporary_title)).assertExists()
        rule.onNodeWithText("Garden plans").assertExists()
        assertTrue(rule.onAllNodesWithText("Secret plan").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun notificationTitleIsFixed() = runBlocking<Unit> {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ensureChannels(app)
        session(T, title = "Secret plan")
        session(A, title = "Garden plans")
        val prefs = app.getSharedPreferences("temporary-notify-test", Context.MODE_PRIVATE)
        val notifier = Notifier(app, prefs, db, { 1L }, { false }, scope)
        notifier.notice(T, "run_t", 1, Notice.FINISHED, "run:run_t", 1L, replay = false)
        notifier.notice(A, "run_a", 1, Notice.FINISHED, "run:run_a", 1L, replay = false)
        notifier.idle()
        val shown = app.getSystemService(NotificationManager::class.java).activeNotifications
        fun extras(key: String) = shown.single { it.tag == key }.notification.extras
        val tmp = extras(T)
        assertEquals(str(R.string.chat_temporary_title), tmp.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(str(R.string.notif_reply_finished), tmp.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(tmp.keySet().none { tmp.get(it)?.toString()?.contains("Secret") == true })
        assertEquals("Garden plans", extras(A).getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    private var haptics = 0
    private var routeShown by mutableStateOf(true)
    private var routeContainer: AppContainer? = null
    private lateinit var inputMode: androidx.compose.ui.input.InputModeManager

    /**
     * Ends a route test: the route leaves the composition (its chat view models are cleared), the container's own
     * collectors stop and Room's queue drains, all before the fixture closes the database (the rule disposes later).
     */
    private fun finishRoute() {
        routeShown = false
        rule.waitForIdle()
        owner.viewModelStore.clear()
        routeContainer?.scope?.cancel()
        runBlocking { settled() }
    }

    /** The app's chat route over this fixture's database, connected to its server, opening [lastChat]. */
    private fun route(lastChat: String, seed: suspend () -> Unit) {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val container = AppContainer(app, CredentialStore(app) { key }) { db }.also { routeContainer = it }
        runBlocking {
            container.connect(Credentials(server.url("/").toString(), "key-1"))
            seed()
        }
        container.preferences.lastChat = lastChat
        val conn = container.connected()!!
        conn.fresh = false // that chat was opened
        val counting = object : Haptics {
            override fun light() = Unit
            override fun selection() {
                haptics++
            }
        }
        themed {
            inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
            if (routeShown) CompositionLocalProvider(LocalHaptics provides counting) { ChatRoute(container, conn, owner, 0, onSettings = {}, onConnection = {}) }
        }
    }

    /** [route], then [body]; the route is always taken down before teardown, also when an assertion fails. */
    private fun inRoute(lastChat: String, seed: suspend () -> Unit, body: () -> Unit) {
        route(lastChat, seed)
        try {
            body()
        } finally {
            finishRoute()
        }
    }

    private fun drawer() = ViewModelProvider.create(owner.viewModelStore)[DrawerViewModel::class]

    private fun waitForLabel(id: Int) =
        rule.waitUntil(10_000) { rule.onAllNodesWithContentDescription(str(id)).fetchSemanticsNodes().isNotEmpty() }

    /** Through the real bar slot: the toggle changes the key with one haptic; in state New chat it opens a new chat. */
    @Test
    fun barTogglesThroughTheRoute() = inRoute("apofis-o", { session("apofis-o", onServer = false) }) {
        waitForLabel(R.string.chat_temporary_on)
        rule.onNodeWithContentDescription(str(R.string.chat_temporary_on)).performClick()
        waitForLabel(R.string.chat_temporary_off)
        val tmp = drawer().selected.value!!
        assertTrue(isTemporaryKey(tmp))
        assertEquals(1, haptics)

        runBlocking { pending(tmp) } // no longer empty: the plain New chat
        waitForLabel(R.string.drawer_new_chat)
        rule.onNodeWithContentDescription(str(R.string.drawer_new_chat)).performClick()
        rule.waitUntil(10_000) { drawer().selected.value.let { it != tmp && it != null && !isTemporaryKey(it) } }
        assertEquals(1, haptics) // none for a New chat
    }

    /** Makes the open never-created temporary chat T busy (a stored send whose create started): the bar shows New chat. */
    private fun makeTBusy() {
        runBlocking {
            pending(T)
            db.sessionDao().upsert(db.sessionDao().get(T)!!.copy(createStarted = true))
        }
        waitForLabel(R.string.drawer_new_chat) // recomposed for the same T
    }

    /** Nothing happened to T: still open, its row there, no DELETE, no haptic. Waits behind the selection lock first. */
    private fun assertTUntouched() {
        assertTrue(runBlocking { drawer().selectTapped(T) { true } }) // true only if no New chat (and leave of T) ran first
        assertEquals(T, drawer().selected.value)
        assertNotNull(runBlocking { db.sessionDao().get(T) })
        assertTrue(deletes().isEmpty())
        assertEquals(0, haptics)
    }

    /** A pointer press that began on "Make this a normal chat" ends without a click once the button shows New chat. */
    @Test
    fun pressAcrossTheButtonsStatesDoesNothing() = inRoute(T, { session(T, onServer = false) }) {
        deleted(T)
        waitForLabel(R.string.chat_temporary_off)
        val at = rule.onNodeWithContentDescription(str(R.string.chat_temporary_off)).fetchSemanticsNode().boundsInRoot.center
        rule.onRoot().performTouchInput { down(at) }
        makeTBusy()
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
        assertTUntouched()
    }
}
