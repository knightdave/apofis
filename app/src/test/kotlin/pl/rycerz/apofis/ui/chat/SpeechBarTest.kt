package pl.rycerz.apofis.ui.chat

import android.Manifest
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import pl.rycerz.apofis.LocalChat
import pl.rycerz.apofis.chat.Answer
import pl.rycerz.apofis.chat.Question
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.hostChat
import pl.rycerz.apofis.media.ServerSpeech
import pl.rycerz.apofis.plansChat
import pl.rycerz.apofis.settings.Preferences
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.speech.Speech
import pl.rycerz.apofis.speech.SpeechPhase
import pl.rycerz.apofis.speech.SpeechProblem
import pl.rycerz.apofis.speech.SpeechState
import pl.rycerz.apofis.speech.SpeechWay
import pl.rycerz.apofis.speech.SpeechWays
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The microphone and what stands in the field's place while the user speaks. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "en-w360dp-h760dp-xhdpi")
class SpeechBarTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule(order = 0)
    val chat = LocalChat(speech = { composer ->
        val app = ApplicationProvider.getApplicationContext<Application>()
        Preferences(app).setSpeechWay(SpeechWay.HERMES) // the server is not asked here, so it is taken for there
        Speech(app, composer, Preferences(app), CoroutineScope(Job() + Dispatchers.Main), transcribe = { "Clean the disk." }, send = { _, _ -> })
    })

    private val did = mutableListOf<String>()
    private val actions = object : ChatActions {
        override fun onSpeak() = did.plusAssign("speak")
        override fun onSpeakDenied() = did.plusAssign("denied")
        override fun onSpeechDrop() = did.plusAssign("drop")
        override fun onSpeechRetry() = did.plusAssign("retry")
        override fun onSpeechDone(send: Boolean, steerRun: String?) = did.plusAssign(if (send) "send" else "check")
    }
    private var ui by mutableStateOf(ChatUiState("k", "Chat", StatusLine.IDLE, emptyList(), ComposerMode.SEND_DISABLED, "", ways = SpeechWays("Dictation", ServerSpeech.READY)))

    private fun show() {
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                CompositionLocalProvider(LocalAnswerClock provides { time }) {
                    ChatScreen(ui, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
                }
            }
        }
        rule.waitForIdle()
    }

    private var time = 0L // moves with each new state, so that no tap is the second of a double tap

    private fun put(state: ChatUiState) {
        ui = state
        rule.waitForIdle()
        time += 1_000
    }

    private fun there(m: SemanticsMatcher) = rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun bounds(m: SemanticsMatcher): Rect = rule.onNode(m, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun allow() = shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.RECORD_AUDIO)

    private val mic = hasTestTag(SPEAK_TAG)
    private val drop = hasContentDescription("Throw the recording away")
    private val check = hasContentDescription("Put the words into the field")
    private val send = hasTestTag(SEND_TAG)

    @Test
    fun theBarsControlsKeepThePlacesOfTheComposers() {
        show()
        val places = listOf(bounds(hasContentDescription("Add photos")), bounds(mic), bounds(send))
        assertTrue("$places", places[1].right <= places[2].left && places[1].center.y == places[2].center.y)
        put(ui.copy(speech = SpeechState(1, SpeechWay.HERMES)))
        assertEquals(places, listOf(bounds(drop), bounds(check), bounds(send)))
        assertFalse(there(hasTestTag(FIELD_TAG)))
        time -= 900
        listOf(check, send).forEach { rule.onNode(it).performClick() }
        assertEquals("the second tap of a double tap", emptyList<String>(), did)
        time += 900
        listOf(drop, check, send).forEach { rule.onNode(it).performClick() }
        assertEquals(listOf("drop", "check", "send"), did)
        put(ui.copy(speech = SpeechState(1, SpeechWay.HERMES, SpeechPhase.WORKING)))
        assertTrue(there(hasText("Transcribing")) && there(drop) && !there(check) && !there(send))
        put(ui.copy(speech = SpeechState(1, SpeechWay.HERMES, SpeechPhase.FAILED, problem = SpeechProblem.NO_CONNECTION)))
        rule.onNodeWithText("No connection").assertExists()
        rule.onNodeWithText("Try again").performClick()
        assertEquals("retry", did.last())
        put(ui.copy(speech = null, sending = true, answer = Answer(Question("run_1", "q", 1), "")))
        assertFalse("thrown away while an answer is on its way", there(drop))
    }

    @Test
    fun theMicrophoneIsThereWhereItHasRoomAndSomeoneListens() {
        show()
        for (mode in ComposerMode.entries) {
            put(ui.copy(composer = mode, draft = if (mode == ComposerMode.STOP) "" else "text"))
            val two = mode == ComposerMode.STEER || mode == ComposerMode.SEND_AFTER || mode == ComposerMode.ANSWER // Stop and Send
            assertEquals("$mode", !two, there(mic))
        }
        put(ui.copy(composer = ComposerMode.SEND, ways = SpeechWays()))
        assertFalse(there(mic))
    }

    @Test
    fun theTapAsksForThePermissionFirst() {
        show()
        time += 1_000
        rule.onNode(mic).performClick()
        assertEquals(emptyList<String>(), did)
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), shadowOf(rule.activity).lastRequestedPermission.requestedPermissions.toList())
        allow()
        rule.onNode(mic).performClick()
        assertEquals(listOf("speak"), did)
    }

    /** The real holder and view model: spoken words are corrected in the field, and more spoken ones are sent with them. */
    @Test
    fun aSpokenMessageIsSentLikeATypedOne() {
        allow()
        runBlocking { chat.db.sessionDao().upsert(plansChat("apofis-a")) }
        val vm = chat.model(ChatViewModel::class) { ChatViewModel("apofis-a", chat.connected) }
        rule.hostChat(vm)
        fun tap(m: SemanticsMatcher) {
            rule.waitUntil(10_000) { there(m) }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1)) // not the second tap of a double tap
            rule.onNode(m).performClick()
        }
        rule.waitUntil(10_000) { vm.state.value.composer == ComposerMode.SEND_DISABLED }
        tap(mic)
        tap(check)
        rule.waitUntil(10_000) { there(hasTestTag(FIELD_TAG)) }
        rule.waitForIdle()
        rule.onNodeWithTag(FIELD_TAG).assertTextEquals("Clean the disk.").assertIsFocused()
        tap(mic)
        rule.waitUntil(10_000) { there(check) }
        val store = chat.holdStore()
        tap(send)
        rule.waitUntil(10_000) { vm.state.value.sending }
        rule.waitForIdle()
        assertTrue("the words do not flash up in the field", there(hasText("Transcribing")) && !there(hasTestTag(FIELD_TAG)))
        store.complete(Unit)
        rule.waitUntil(10_000) { there(hasTestTag(FIELD_TAG)) }
        rule.waitUntil(10_000) { vm.state.value.items.any { it is UserMessage } }
        assertEquals("Clean the disk. Clean the disk.", vm.state.value.items.filterIsInstance<UserMessage>().single().text)
        rule.waitUntil(10_000) { vm.state.value.draft.isEmpty() }
    }
}
