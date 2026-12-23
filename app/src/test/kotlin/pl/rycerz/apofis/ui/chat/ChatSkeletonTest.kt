package pl.rycerz.apofis.ui.chat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.LocalChat
import pl.rycerz.apofis.hostChat
import pl.rycerz.apofis.plansChat
import pl.rycerz.apofis.R
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.drawnPixels
import pl.rycerz.apofis.ui.theme.ApofisTheme

private const val KEY = "apofis-a"
private const val HISTORY = "/api/sessions/$KEY/messages"

/** The loading skeleton: a real [ChatViewModel] over a local server whose history answer is held. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ChatSkeletonTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule(order = 0)
    val chat = LocalChat()
    private val routes = chat.routes
    private val requests = chat.requests
    private val db get() = chat.db
    private val connected get() = chat.connected
    private val expired = AtomicBoolean(false)
    private val loading = hasContentDescription(ApplicationProvider.getApplicationContext<Context>().getString(R.string.chat_loading))

    @After
    fun everyHeldAnswerWasReleased() = assertFalse("a held answer was never released by its test", expired.get())

    private val now = System.currentTimeMillis() / 1000.0
    private val serverRows =
        """{"session_id":"$KEY","data":[{"id":10,"role":"user","content":"hello","timestamp":$now},""" +
            """{"id":11,"role":"assistant","content":"Hello","timestamp":$now}]}"""

    private fun json(body: String, code: Int = 200) =
        { _: RecordedRequest -> MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build() }

    /** Counts down [arrived] once the request reached its responder, then answers with [answer] once [release] opens. */
    private fun held(release: CountDownLatch, arrived: CountDownLatch, answer: (RecordedRequest) -> MockResponse = json(serverRows)): (RecordedRequest) -> MockResponse = {
        arrived.countDown()
        if (release.await(10, TimeUnit.SECONDS)) {
            answer(it)
        } else {
            expired.set(true)
            MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        }
    }

    private fun CountDownLatch.reached() = assertTrue("the history request never arrived", await(10, TimeUnit.SECONDS))

    private fun addSession(onServer: Boolean, stale: Boolean = false) = runBlocking { db.sessionDao().upsert(plansChat(KEY, onServer, stale)) }

    private fun vm(): ChatViewModel = chat.model(ChatViewModel::class) { ChatViewModel(KEY, connected) }

    private fun history() = requests.count { it.target.startsWith(HISTORY) }

    private fun exists(m: SemanticsMatcher) = rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(m: SemanticsMatcher) = rule.waitUntil(10_000) { exists(m) }

    private fun waitGone(m: SemanticsMatcher) = rule.waitUntil(10_000) { !exists(m) }

    private fun ChatViewModel.waitState(condition: (ChatUiState) -> Boolean) = rule.waitUntil(10_000) { condition(state.value) }

    @Test
    fun firstFetchShowsSkeleton() {
        addSession(onServer = true) // on the server, nothing stored on this phone
        val release = chat.latch()
        val arrived = chat.latch()
        routes[HISTORY] = held(release, arrived)
        val vm = vm()
        rule.hostChat(vm)
        arrived.reached()
        waitFor(loading)
        assertTrue(vm.state.value.firstLoad)
        assertTrue(vm.state.value.items.isEmpty())
        release.countDown()
        vm.waitState { it.items.isNotEmpty() }
        vm.waitState { !it.firstLoad }
        waitGone(loading)
        assertEquals(1, history())
    }

    /** A stale chat with stored rows is fetched again without the skeleton. */
    @Test
    fun cachedChatNeverShows() {
        addSession(onServer = true)
        routes[HISTORY] = json(serverRows)
        val vm = vm()
        rule.hostChat(vm)
        vm.waitState { it.items.isNotEmpty() && !it.firstLoad } // stored now
        val release = chat.latch()
        val arrived = chat.latch()
        routes[HISTORY] = held(release, arrived)
        runBlocking { db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(stale = true)) } // a refresh saw it change
        arrived.reached()
        rule.waitForIdle()
        assertFalse(vm.state.value.firstLoad)
        assertFalse(exists(loading))
    }

    @Test
    fun failureReplacesWithLoadFailed() {
        // An open chat's failed fetch is not StatusLine.LOAD_FAILED (that is AppNav's drawer load): firstLoad clears, the
        // skeleton goes, the status line shows the failure and the body is the empty list.
        addSession(onServer = true)
        val release = chat.latch()
        val arrived = chat.latch()
        routes[HISTORY] = held(release, arrived, json("""{"error":{"code":"boom"}}""", 500))
        val vm = vm()
        rule.hostChat(vm)
        arrived.reached()
        waitFor(loading)
        release.countDown()
        vm.waitState { it.status == StatusLine.SERVER_ERROR }
        assertFalse(vm.state.value.firstLoad)
        assertTrue(vm.state.value.items.isEmpty())
        waitGone(loading)
        val serverError = ApplicationProvider.getApplicationContext<Context>().getString(R.string.chat_status_server_error)
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("status.line") and hasText(serverError)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun staticUnderReduceMotion() {
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                val chat = ChatUiState(KEY, "Plans", StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, "", "hermes.example", firstLoad = true)
                ChatScreen(chat, object : ChatActions {}, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
            }
        }
        rule.waitForIdle()
        fun bar() = rule.onNode(loading, useUnmergedTree = true).drawnPixels().let { it[it.width / 10, 44].toArgb() }
        rule.mainClock.autoAdvance = false
        val before = bar()
        rule.mainClock.advanceTimeBy(700) // half a pulse, where it would be brightest
        assertEquals(before, bar())
    }
}
