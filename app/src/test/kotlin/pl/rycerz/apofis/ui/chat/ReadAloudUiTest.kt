package pl.rycerz.apofis.ui.chat

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.LocalChat
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.db.MessageEntity
import pl.rycerz.apofis.hostChat
import pl.rycerz.apofis.plansChat
import pl.rycerz.apofis.settings.Preferences
import pl.rycerz.apofis.speech.ReadAloud
import pl.rycerz.apofis.speech.ReadingPhase
import pl.rycerz.apofis.speech.SpeechWay

/** The speaker under a reply, with the real view model and reader; the sound is a stand-in that goes on until it is ended. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "en-w360dp-h760dp-xhdpi")
class ReadAloudUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val asked = mutableListOf<String>()
    private var failure: Exception? = null
    private val reader = ReadAloud(
        app, Preferences(app), CoroutineScope(Job() + Dispatchers.Main),
        speak = { text, sound: File ->
            asked += text
            failure?.let { throw it }
            sound.writeText(text.padEnd(60)) // longer than an empty sound
        },
        play = { awaitCancellation() },
    )

    @get:Rule(order = 0)
    val chat = LocalChat(readAloud = { reader })

    private val read = hasContentDescription("Read aloud")
    private val stop = hasContentDescription("Stop reading")

    private fun count(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().size
    private fun until(what: String, seen: () -> Boolean) = rule.waitUntil("$what, but $asked", 10_000, seen)

    private fun row(position: Int, role: String, text: String) =
        MessageEntity("apofis-a", position, position + 1L, role, null, text, null, null, null, null, position + 1.0, null)

    private fun open(): ChatViewModel {
        runBlocking {
            chat.db.sessionDao().upsert(plansChat("apofis-a"))
            chat.db.messageDao().insertAll(listOf(
                row(0, "user", "What fills my disk?"), row(1, "assistant", "Downloads takes **94 GB**."), row(2, "user", "How did you see that?"), row(3, "assistant", "👍\n\n```\ndu -sh\n```"),
            ))
        }
        val vm = chat.model(ChatViewModel::class) { ChatViewModel("apofis-a", chat.connected) }
        rule.hostChat(vm)
        until("the replies") { count(hasContentDescription("Copy")) == 4 }
        return vm
    }

    @Test
    fun theSpeakerReadsTheReplyUntilItIsStopped() {
        val vm = open()
        assertEquals("nobody can read", 0, count(read))
        rule.runOnIdle { reader.choose(SpeechWay.HERMES) }
        until("one speaker: the other reply has no words") { count(read) == 1 }
        val ends = listOf<() -> Unit>(
            { rule.onAllNodes(stop).onFirst().performClick() },
            { rule.onAllNodes(stop).onLast().performClick() },
            { rule.runOnIdle { vm.pickSpeechWay(SpeechWay.PHONE) } }, // the microphone
        )
        for (end in ends) {
            rule.onNode(read).performClick()
            until("the crossed speaker under the reply and at the top") { count(stop) == 2 && reader.now.value?.phase == ReadingPhase.SOUNDING }
            end()
            until("the speaker again") { count(read) == 1 && count(stop) == 0 }
            assertNull(reader.now.value)
        }
        assertEquals(ends.map { "Downloads takes 94 GB." }, asked)
        rule.onNode(read).performClick()
        until("another reading") { reader.now.value != null }
        rule.runOnIdle { chat.leave() }
        assertNull("the chat was left", reader.now.value)
    }

    @Test
    fun withoutAChoiceTheFirstTapAsksAndThenReads() {
        val vm = open()
        val reply = vm.state.value.items.filterIsInstance<AssistantReply>().first()
        rule.runOnIdle { vm.onRead(reply) }
        until("the question") { count(hasText("Your server has not answered yet")) == 1 }
        assertNull(reader.now.value)
        rule.runOnIdle { vm.pickVoiceWay(SpeechWay.HERMES, reply) }
        until("the reading") { asked == listOf("Downloads takes 94 GB.") && vm.state.value.sheet == null }
        assertEquals(SpeechWay.HERMES, Preferences(app).voiceWay.value)
    }

    @Test
    fun aFailureSaysWhyBelowTheButtons() {
        open()
        rule.runOnIdle { reader.choose(SpeechWay.HERMES) }
        failure = ApiError.NotFound
        until("the speaker") { count(read) == 1 }
        rule.onNode(read).performClick()
        until("the reason, and the speaker for another try") { count(hasText("Not available on your server")) == 1 && count(read) == 1 && count(stop) == 0 }
    }
}
