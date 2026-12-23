package pl.rycerz.apofis.ui.chat

import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.api.buildRunBody
import org.junit.Assert.assertFalse
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.db.choice

private const val KEY = "apofis-a"
private const val OPTIONS = "/api/model/options"

/** The model and reasoning sheets on the hosted chat screen, with a real view model over a local server. */
@OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ModelSheetTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule(order = 0)
    val chat = LocalChat()
    private val routes = chat.routes
    private val requests = chat.requests
    private val db get() = chat.db
    private val connected get() = chat.connected

    private fun json(body: String, code: Int = 200) =
        { _: RecordedRequest -> MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build() }

    private val minimal =
        """{"providers":[{"slug":"alpha","name":"Alpha Inc","models":["alpha-large","alpha-small"],"usage":{"used":1},""" +
            """"capabilities":{"alpha-large":{"can_disable_reasoning":false},"alpha-small":{"reasoning":false}}},{"slug":"beta","models":["beta-1"]}],""" +
            """"model":"alpha-large","provider":"alpha"}"""

    private fun addSession(choice: ChatModel = ChatModel(), key: String = KEY, active: Double? = null, onServer: Boolean = false) = runBlocking {
        db.sessionDao().upsert(
            plansChat(key, onServer).copy(
                lastActiveAt = active, model = choice.model, provider = choice.provider, reasoning = choice.reasoning, fast = choice.fast,
            ),
        )
    }

    private fun stored() = runBlocking { db.sessionDao().get(KEY)!!.choice() }

    private fun vm(): ChatViewModel = chat.model(ChatViewModel::class) { ChatViewModel(KEY, connected) }

    /** The chat screen with the model sheet open and the server's [list] read. */
    private fun modelSheet(list: String = minimal, shown: String = "Alpha Large"): ChatViewModel {
        routes[OPTIONS] = json(list)
        val vm = vm()
        rule.hostChat(vm)
        vm.openModelSheet()
        waitFor(hasText(shown))
        return vm
    }

    private fun exists(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(m: SemanticsMatcher) = rule.waitUntil(10_000) { exists(m) }
    private fun waitGone(m: SemanticsMatcher) = rule.waitUntil(10_000) { !exists(m) }

    /** A page's rows and headings from top to bottom. */
    private fun listed(page: String = "model.menu") = rule.onNode(hasTestTag(page)).onChildren().fetchSemanticsNodes()
        .filter { SemanticsProperties.Text in it.config }.sortedBy { it.boundsInRoot.top }.map { it.config[SemanticsProperties.Text].joinToString() }

    private fun selected() = rule.onAllNodes(isSelected()).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].joinToString() }

    /** The coroutines [action] launched in the view model (the request or the write it started). */
    private fun ChatViewModel.launchedBy(action: () -> Unit): List<Job> {
        val before = viewModelScope.coroutineContext.job.children.toSet()
        action()
        return viewModelScope.coroutineContext.job.children.filter { it !in before }.toList()
    }

    private fun ChatViewModel.andWait(action: () -> Unit) = runBlocking { withTimeout(10_000) { launchedBy(action).joinAll() } }

    @Test
    fun theMenuStartsWithTheDefaultAndChecksTheChoice() {
        addSession(ChatModel("beta-1", "beta"))
        addSession(ChatModel("gone-1", "signed-out"), key = "apofis-b") // used by another chat; its provider is gone
        modelSheet()
        assertEquals(listOf("Model", "Alpha Large, Server default", "Beta 1, beta", "Alpha Small, Alpha Inc", "Thinking, Server default", "More models"), listed())
        assertEquals(listOf("Beta 1, beta"), selected())
        rule.onNodeWithText("More models").performClick()
        assertEquals("the default's provider first", listOf("Alpha Inc, 2", "Alpha Large", "Alpha Small", "beta, 1", "Beta 1"), listed("model.list"))
    }

    @Test
    fun usedModelsComeByTheLatestActivityEachOnce() {
        addSession(ChatModel("m", "a"), key = "apofis-1", active = 5.0)
        addSession(ChatModel("m", "b"), key = "apofis-2", active = 9.0)
        addSession(ChatModel("m", "a"), key = "apofis-3", active = 20.0)
        addSession(ChatModel("new", "a"), key = "apofis-4") // never active: by its start
        addSession(ChatModel(reasoning = "high"), key = "apofis-5", active = 30.0) // the server's default
        assertEquals(listOf("a m", "b m", "a new"), runBlocking { db.sessionDao().usedModels() }.map { "${it.provider} ${it.model}" })
    }

    @Test
    fun aPickedModelIsStoredAndSentWithTheNextMessage() {
        addSession(ChatModel(reasoning = "high", fast = true), onServer = true)
        routes["/api/sessions/$KEY/messages"] = json("""{"session_id":"$KEY","data":[]}""")
        val vm = modelSheet()
        rule.onNodeWithText("More models").performClick()
        vm.andWait { rule.onNodeWithText("Beta 1").performClick() }
        waitGone(hasText("Beta 1")) // the sheet closes on a pick
        val picked = ChatModel("beta-1", "beta", "high", true)
        assertEquals(picked, stored())
        assertEquals("the pick makes no request", emptyList<String>(), requests.map { it.target.substringBefore('?') }.filter { it != OPTIONS && !it.endsWith("/messages") })
        routes["/v1/runs"] = json(fixture("run_start.json"), 202)
        runBlocking { connected.repo.send(KEY, "hi") }
        assertEquals(buildRunBody(KEY, "hi", choice = picked), requests.single { it.target == "/v1/runs" }.body!!.utf8())
    }

    @Test
    fun theSearchFindsByNameIdAndProvider() {
        addSession()
        modelSheet()
        rule.onNodeWithText("More models").performClick()
        val search = rule.onNode(hasContentDescription("Search models"))
        for ((query, found) in listOf(
            "SMALL" to listOf("Alpha Inc, 1", "Alpha Small"), "beta-1" to listOf("beta, 1", "Beta 1"), "inc large" to listOf("Alpha Inc, 1", "Alpha Large"), "gamma" to listOf("No model with this name"),
        )) {
            search.performTextReplacement(query)
            rule.waitForIdle()
            assertEquals(query, found, listed("model.list"))
        }
        // Back leads to the menu, not out of the sheet.
        rule.runOnUiThread { (org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.activity.ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertTrue(exists(hasTestTag("model.menu")))
    }

    @Test
    fun theThinkingLevelsFitTheModel() {
        addSession()
        val vm = modelSheet()
        rule.onNodeWithText("Thinking").performClick()
        assertEquals("alpha-large cannot stop thinking", listOf("Thinking", "Server default", "Low", "Medium", "High", "Extra high", "Max"), listed("thinking.list"))
        vm.andWait { rule.onNodeWithText("Extra high").performClick() }
        rule.waitUntil(10_000) { vm.state.value.choice.reasoning == "xhigh" }
        rule.waitForIdle()
        assertTrue("back in the menu: ${listed()}", "Thinking, Extra high" in listed())
        vm.andWait { rule.onNodeWithText("Alpha Small").performClick() } // cannot think: the level stays stored, not offered
        rule.waitUntil(10_000) { vm.state.value.choice.model == "alpha-small" }
        vm.openModelSheet()
        waitFor(hasText("Not available"))
        rule.onNodeWithText("Thinking").assertIsNotEnabled()
        assertEquals(ChatModel("alpha-small", "alpha", "xhigh"), stored())
    }

    @Test
    fun reasoningPick() {
        addSession(ChatModel("alpha-large", "alpha"))
        val vm = vm()
        rule.hostChat(vm)
        vm.onDraftChange("", "/reasoning")
        vm.onSendClick(null, null)
        waitFor(hasText("Medium"))
        assertEquals(listOf("Server default"), selected())
        rule.onNodeWithText("High").performClick()
        waitGone(hasText("Medium"))
        rule.waitUntil(10_000) { stored() == ChatModel("alpha-large", "alpha", "high") }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun failureShowsRetryAndDefaultStaysSelectable() {
        addSession(ChatModel("alpha-small", "alpha"))
        val calls = AtomicInteger()
        routes[OPTIONS] = { if (calls.getAndIncrement() < 2) MockResponse.Builder().code(500).build() else json(minimal)(it) }
        val vm = vm()
        rule.hostChat(vm)
        vm.openModelSheet()
        waitFor(hasText("Could not load models"))
        assertEquals("the default and the chat's own model", listOf("Server default", "Alpha Small, alpha"), listed().slice(1..2))
        vm.andWait { rule.onAllNodes(hasText("Server default"))[0].performClick() }
        assertEquals(ChatModel(), stored())
        vm.openModelSheet()
        waitFor(hasText("Could not load models"))
        rule.onNodeWithText("Try again").performClick()
        waitFor(hasText("Alpha Large"))
        assertFalse(exists(hasText("Could not load models")))
    }

    @Test
    fun typingNamesTheDefaultWithOneRequest() {
        addSession()
        routes[OPTIONS] = json(minimal)
        val vm = vm()
        rule.hostChat(vm)
        assertFalse(exists(hasTestTag(MODEL_TAG)))
        rule.onNode(hasTestTag(FIELD_TAG)).performClick()
        waitFor(hasTestTag(MODEL_TAG) and hasText("Alpha Large"))
        vm.andWait { vm.loadModels() }
        assertEquals(1, requests.size)
        rule.onNode(hasTestTag(MODEL_TAG)).performClick()
        waitFor(hasTestTag("model.menu"))
    }

    /** A server or key switch while the list is read: the old connection's answer shows nowhere and a pick stores nothing. */
    @Test
    fun lateOptionsAfterSwitchDropped() {
        addSession()
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        routes[OPTIONS] = {
            arrived.countDown()
            release.await(10, TimeUnit.SECONDS)
            json(minimal)(it)
        }
        val vm = vm()
        val fetch = vm.launchedBy { vm.openModelSheet() }.single()
        assertTrue(arrived.await(10, TimeUnit.SECONDS))
        chat.open.set(false)
        release.countDown()
        runBlocking { withTimeout(10_000) { fetch.join() } }
        assertNull((vm.state.value.sheet as ChoiceSheet.Model?)?.options)
        assertNull(connected.models.value)
        vm.andWait { vm.pickModel("alpha", "alpha-large") }
        assertEquals(ChatModel(), stored())
    }

    @Test
    fun modelsWithOneNameShowTheirIds() {
        addSession()
        modelSheet("""{"providers":[{"slug":"local","models":["one/qwen3-8b","two/qwen3-8b","one/other"]}],"model":"one/other","provider":"local"}""", "Other")
        assertEquals(listOf("Other, Server default", "Qwen 3 8B, one/qwen3-8b", "Qwen 3 8B, two/qwen3-8b"), listed().slice(1..3))
    }

    @Test
    fun aRepeatedModelShowsOnce() {
        addSession()
        val vm = modelSheet("""{"providers":[{"slug":"alpha","models":["shared"]},{"slug":"beta","models":["shared","shared","n"]},{"slug":"beta","models":["shared"]}]}""", "More models")
        rule.waitUntil(10_000) { vm.state.value.models != null }
        rule.onNodeWithText("More models").performClick()
        waitFor(hasText("N"))
        assertEquals(listOf("alpha, 1", "Shared", "beta, 2", "Shared", "N"), listed("model.list"))
    }
}
