package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.api.PendingControl
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.PulseProbe

/** The streaming reply, the run-end announcement and the running indicators, on a manual clock in whole frames. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class StreamingUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val letters = "abcdefghij"

    @Before
    fun manualClock() {
        rule.mainClock.autoAdvance = false
        PulseProbe.frames = 0
    }

    private fun frame(n: Int = 1) = repeat(n) {
        Snapshot.sendApplyNotifications() // state written by the test reaches the composition in this frame
        rule.mainClock.advanceTimeByFrame()
    }

    @Composable
    private fun Themed(reduceMotion: Boolean = false, content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = reduceMotion, blur = false, content = content)

    @Composable
    private fun Messages(items: Pair<List<ChatItem>, AssistantReply?>, live: LiveReply?, state: LazyListState = rememberLazyListState()) {
        androidx.compose.foundation.layout.Box {
            MessageList(
                items.first, live, emptyMap(), answering = false, actions = object : ChatActions {}, onCancel = {}, onStep = {}, liveItem = items.second,
                listState = state, contentPadding = PaddingValues(), zone = ZoneOffset.UTC, today = FIXED_TODAY,
            )
            RunEndAnnouncer(live?.runId)
        }
    }

    private fun run(id: String, text: String, connection: Connection = Connection.LIVE) = LiveReply(id, "running", text, emptyList(), null, connection)

    /** The stored items and the live reply under them, as the screen gets them. */
    private fun liveItems(text: String, head: List<ChatItem> = emptyList(), key: String = "live") =
        head to AssistantReply(key, emptyList(), text, FIXED_NOW, live = true)

    private fun stored(vararg items: ChatItem): Pair<List<ChatItem>, AssistantReply?> = items.toList() to null

    private fun SemanticsNode.allText(): String =
        (config.getOrElseNullable(SemanticsProperties.Text) { null }?.joinToString("") { it.text } ?: "") + children.joinToString("") { it.allText() }

    /** The text the rows of reply [key] show, top to bottom (one paragraph of letters: chunks join with nothing). */
    private fun shown(key: String): String = rule.onAllNodes(
        SemanticsMatcher("rows of $key") { it.config.getOrElseNullable(SemanticsProperties.TestTag) { null }?.startsWith("reply:$key/") == true },
        useUnmergedTree = true,
    ).fetchSemanticsNodes().sortedBy { it.positionInRoot.y }.joinToString("") { it.allText() }

    private fun cards() = rule.onAllNodesWithTag("step:live").fetchSemanticsNodes().size

    @Test
    fun streamedTextFollowsTheCardInSlicesAndEndsWhole() {
        var items by mutableStateOf<Pair<List<ChatItem>, AssistantReply?>>(liveItems(""))
        var live by mutableStateOf<LiveReply?>(run("A", ""))
        rule.setContent { Themed { Messages(items, live) } }
        frame(2)
        val long = letters.repeat(80)
        items = liveItems(long)
        live = run("A", long)
        frame()
        assertEquals("", shown("live"))
        assertEquals(1, cards())
        frame(4)
        val first = shown("live")
        assertTrue("one slice: ${first.length}", first.isNotEmpty() && first.length < long.length && long.startsWith(first))
        assertEquals(0, cards())
        items = stored(AssistantReply("live", emptyList(), long, FIXED_NOW))
        live = null
        frame()
        assertEquals("a finished reply is whole on the next frame", long, shown("live"))
    }

    @Test
    fun reduceMotionShowsNewTextAtOnce() {
        var items by mutableStateOf<Pair<List<ChatItem>, AssistantReply?>>(liveItems("Hi"))
        var live by mutableStateOf<LiveReply?>(run("A", "Hi"))
        rule.setContent { Themed(reduceMotion = true) { Messages(items, live) } }
        frame()
        val long = "Hi" + letters.repeat(70)
        items = liveItems(long)
        live = run("A", long)
        frame()
        assertEquals(long, shown("live"))
    }

    @Test
    fun aRecreatedScreenNeverReplaysTheReply() {
        var generation by mutableStateOf(0) // a rotation composes the list anew
        var items by mutableStateOf<Pair<List<ChatItem>, AssistantReply?>>(liveItems("Start"))
        var live by mutableStateOf<LiveReply?>(run("A", "Start"))
        rule.setContent { Themed { key(generation) { Messages(items, live) } } }
        frame()
        val long = "Start" + letters.repeat(80)
        items = liveItems(long)
        live = run("A", long)
        frame(5)
        assertTrue(shown("live").length < long.length)
        generation++
        frame()
        assertEquals(long, shown("live"))
    }

    /** The state of the one polite live region outside every row; idle it has none. */
    private fun said() = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion), useUnmergedTree = true)
        .fetchSemanticsNodes().single().config.getOrNull(SemanticsProperties.StateDescription) ?: ""

    @Test
    fun theScreenReaderHearsOnceThatAReplyEnded() {
        val user = UserMessage("u1", "hi", false, FIXED_NOW)
        var items by mutableStateOf<Pair<List<ChatItem>, AssistantReply?>>(liveItems("", listOf(user)))
        var live by mutableStateOf<LiveReply?>(run("A", ""))
        rule.setContent { Themed { Messages(items, live) } }
        frame()
        items = liveItems(letters, listOf(user))
        live = run("A", letters)
        frame(3)
        assertEquals("streaming announces nothing", "", said())
        items = stored(user, AssistantReply("r1", emptyList(), letters, FIXED_NOW))
        live = null
        frame(3)
        assertEquals("Reply ended", said())
        rule.mainClock.advanceTimeBy(ANNOUNCE_MS, ignoreFrameDuration = true)
        frame()
        items = stored(user, AssistantReply("r1", emptyList(), "$letters edited", FIXED_NOW))
        frame(3)
        assertEquals("", said())
    }

    @Test
    fun indicatorsRunOnlyWhileShownActiveAndStarted() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.currentState = Lifecycle.State.RESUMED
        var scope: CoroutineScope? = null
        var state: LazyListState? = null
        var running by mutableStateOf(true)
        rule.setContent {
            Themed {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    scope = rememberCoroutineScope()
                    val list = rememberLazyListState().also { state = it }
                    LazyColumn(state = list) {
                        item { if (running) MiniDots() else Box(Modifier.height(3.dp)) }
                        items(60) { Box(Modifier.height(100.dp)) }
                    }
                }
            }
        }
        fun ticks(): Long {
            val before = PulseProbe.frames
            frame(10)
            return PulseProbe.frames - before
        }
        assertTrue("shown and started", ticks() in 8L..10L)
        owner.registry.currentState = Lifecycle.State.CREATED
        frame()
        assertEquals("in the background", 0L, ticks())
        owner.registry.currentState = Lifecycle.State.RESUMED
        frame()
        assertTrue("back", ticks() in 8L..10L)
        scope!!.launch { state!!.scrollToItem(30) }
        frame(2)
        assertNotEquals(0, state!!.firstVisibleItemIndex)
        assertEquals("scrolled off", 0L, ticks())
        scope!!.launch { state!!.scrollToItem(0) }
        frame(2)
        assertTrue("on screen again", ticks() in 8L..10L)
        running = false
        frame()
        assertEquals("the step finished", 0L, ticks())
    }

    @Test
    fun theDotsGoOneTwoThreeOnlyWhileHermesWorks() {
        var live by mutableStateOf<LiveReply?>(run("A", ""))
        rule.setContent { Themed { Messages(liveItems(""), live) } }
        frame(2)
        /** How many pixels of the card are not its plain fill, at [n] moments 500 ms apart. */
        fun ink(n: Int) = List(n) {
            val card = rule.onNodeWithTag("step:live").captureToImage().toPixelMap()
            val fill = card[card.width - 1, card.height / 2]
            rule.mainClock.advanceTimeBy(500)
            (0 until card.width).sumOf { x -> (0 until card.height).count { y -> card[x, y] != fill } }
        }
        val (one, two, three, again) = ink(4)
        assertTrue("$one, $two, $three", one < two && two < three)
        assertEquals(one, again)
        live = live!!.copy(pending = PendingControl("approval", "ctl_1", 1, "ls", null))
        frame(2)
        assertEquals("waiting, nothing moves", 1, ink(2).toSet().size)
    }

    @Test
    fun aStoredUnfinishedToolCallIsStill() {
        val stuck = AssistantReply("r1", listOf(ToolStep("c1", "terminal", "ls", null, false, false, running = true)), "partial", FIXED_NOW)
        var live by mutableStateOf<LiveReply?>(null)
        var items by mutableStateOf(stored(stuck))
        rule.setContent { Themed { Messages(items, live) } }
        frame()
        rule.onNodeWithTag("step:r1").performClick()
        frame(12)
        rule.onNodeWithTag("step:r1:0:terminal").assertExists()
        assertEquals("an idle chat animates nothing", 0L, PulseProbe.frames)
        // Another run going on (with text and no steps, so no card) does not wake the old call either.
        live = run("B", "working")
        items = liveItems("working", listOf(stuck))
        frame(12)
        assertEquals(0L, PulseProbe.frames)
    }
}
