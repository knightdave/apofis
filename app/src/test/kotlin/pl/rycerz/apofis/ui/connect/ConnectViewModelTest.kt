package pl.rycerz.apofis.ui.connect

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.HoldingQueue
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.settings.Credentials

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ConnectViewModelTest {
    private lateinit var server: MockWebServer
    private val holding = HoldingQueue()
    private val saved = mutableListOf<Credentials>()
    private var clearsCache = false

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server = MockWebServer()
        server.dispatcher = holding
        server.start()
    }

    @After
    fun tearDown() {
        try {
            holding.closeAndVerify(server)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun vm(current: Credentials? = null) =
        ConnectViewModel(current, willClearCache = { clearsCache }, save = { saved += it })

    private fun ConnectViewModel.submit(url: String, key: String) = runTest {
        onUrlChange(url)
        apiKey.setTextAndPlaceCursorAtEnd(key)
        connect()?.join()
    }

    @Test
    fun privateAddressAsksFirstAndTriesEvenWhenRefused() {
        var probes = 0
        val vm = ConnectViewModel(
            null, willClearCache = { false }, save = { saved += it }, localNetworkGranted = { false },
            check = { probes++; awaitCancellation() }, // cancelled where it runs: no probe still unwinds on another thread
        )
        vm.submit("http://10.0.2.2:18642", "k")
        assertEquals(ConnectState.NeedsLocalNetwork, vm.state)
        assertEquals(0, probes) // asking first: nothing tried yet
        val job = vm.onLocalNetworkResult() // refused: a VPN route may still work, so the check starts anyway
        assertEquals(ConnectState.Testing, vm.state)
        assertEquals(1, probes) // the probe was entered (the unconfined test Main runs it up to its first suspension)
        vm.cancel()
        assertTrue(job!!.isCompleted) // nothing still runs on another thread when the test resets Main
        assertTrue(saved.isEmpty())
    }

    @Test
    fun networkErrorWithoutTheGrantOffersItAndRetries() {
        var granted = false
        val vm = ConnectViewModel(null, willClearCache = { false }, save = { saved += it }, localNetworkGranted = { granted })
        val down = server.url("/").toString()
        server.close() // nothing listens there now: a network error
        vm.submit(down, "k") // 127.0.0.1 is tried without asking
        assertEquals(ConnectState.Failed(Field.URL, Reason.UNREACHABLE_WITHOUT_LOCAL_NETWORK), vm.state)
        vm.retryWithLocalNetwork()
        assertEquals(ConnectState.NeedsLocalNetwork, vm.state)
        granted = true
        runTest { vm.onLocalNetworkResult()?.join() }
        assertEquals(ConnectState.Failed(Field.URL, Reason.UNREACHABLE), vm.state) // granted: the ordinary error
    }

    @Test
    fun inputThatCannotWorkIsRefusedWithoutARequest() {
        val url = server.url("/").toString()
        for ((input, expected) in listOf(
            ("hermes.example:8642" to "k") to ConnectState.Failed(Field.URL, Reason.MISSING_SCHEME),
            ("https://bad host/" to "k") to ConnectState.Failed(Field.URL, Reason.MALFORMED_URL),
            ("https://user:token@hermes.example/" to "k") to ConnectState.Failed(Field.URL, Reason.URL_EXTRA_PARTS),
            ("https://hermes.example/?key=sk-1" to "k") to ConnectState.Failed(Field.URL, Reason.URL_EXTRA_PARTS),
            (url to "sk-1\nX-Evil: 1") to ConnectState.Failed(Field.KEY, Reason.KEY_INVALID),
        )) {
            val vm = vm()
            vm.submit(input.first, input.second)
            assertEquals(input.first, expected, vm.state)
        }
        assertTrue(saved.isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aFailedCheckSaysWhatIsWrong() {
        server.enqueue(MockResponse.Builder().code(401).body(fixture("error_401.json")).build())
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "text/html").body("<html><body>Hello</body></html>").build())
        val url = server.url("/").toString()
        val vm = vm()
        vm.submit(url, "wrong")
        assertEquals(ConnectState.Failed(Field.KEY, Reason.KEY_REJECTED), vm.state)
        vm.apiKey.setTextAndPlaceCursorAtEnd("k")
        vm.onKeyEdited() // what the field calls on an edit
        assertEquals("editing clears the error", ConnectState.Idle, vm.state)
        vm.submit(url, "k")
        assertEquals(ConnectState.Failed(Field.URL, Reason.NOT_HERMES), vm.state)
        server.close()
        vm.submit(url, "k")
        assertEquals(ConnectState.Failed(Field.URL, Reason.UNREACHABLE), vm.state)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun successSavesCredentials() {
        server.enqueue(MockResponse.Builder().code(200).body(fixture("capabilities.json")).build())
        val url = server.url("/").toString()
        val vm = vm()
        vm.submit("  $url  ", "sk-123")
        assertEquals(ConnectState.Connected, vm.state)
        assertEquals(listOf(Credentials(url, "sk-123")), saved)
        assertEquals("/v1/capabilities", server.takeRequest().url.encodedPath)
    }

    @Test
    fun httpUrlShowsWarning() {
        val vm = vm()
        vm.onUrlChange("https://hermes.example/")
        assertFalse(vm.httpWarning)
        vm.onUrlChange(" HTTP://[200:1234::1]:8642/")
        assertTrue(vm.httpWarning)
    }

    @Test
    fun emptyKeyKeepsCurrentKeyOnlyForTheSameServer() {
        server.enqueue(MockResponse.Builder().code(200).body(fixture("capabilities.json")).build())
        val url = server.url("/").toString()
        val vm = vm(current = Credentials(url, "sk-old"))
        assertEquals(url, vm.url)
        vm.submit(url, "")
        assertEquals(listOf(Credentials(url, "sk-old")), saved)
        assertEquals("Bearer sk-old", server.takeRequest().headers["Authorization"])

        // The stored key is never sent to a different server.
        val other = vm(current = Credentials("https://other.example/", "sk-old"))
        other.submit(url, "")
        assertEquals(ConnectState.Failed(Field.KEY, Reason.KEY_REQUIRED), other.state)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun serverChangeAsksBeforeClearingCache() {
        server.enqueue(MockResponse.Builder().code(200).body(fixture("capabilities.json")).build())
        clearsCache = true
        val vm = vm()
        vm.submit(server.url("/").toString(), "k")
        assertEquals(ConnectState.ConfirmServerChange, vm.state)
        assertTrue(saved.isEmpty())
        runTest { vm.confirmServerChange()?.join() }
        assertEquals(ConnectState.Connected, vm.state)
        assertEquals(1, saved.size)
    }

    @Test
    fun aFailedSaveShowsAnErrorAlsoAfterARestart() {
        server.enqueue(MockResponse.Builder().code(200).body(fixture("capabilities.json")).build())
        val failing = ConnectViewModel(null, willClearCache = { false }, save = { throw java.io.IOException("disk full") })
        failing.submit(server.url("/").toString(), "k")
        assertEquals(ConnectState.Failed(Field.KEY, Reason.SAVE_FAILED), failing.state)

        val restarted = ConnectViewModel(null, willClearCache = { false }, save = {}, failedBefore = true) // a switch cut short
        assertEquals(ConnectState.Failed(Field.KEY, Reason.SAVE_FAILED), restarted.state)
    }

    @Test
    fun leavingTheScreenCancelsTheProbeAndForgetsTheKey() = runTest {
        val response = holding.hold(MockResponse.Builder().code(200).body(fixture("capabilities.json")).build())
        val store = ViewModelStore()
        val vm = ViewModelProvider.create(store, viewModelFactory { initializer { vm() } })[ConnectViewModel::class]
        vm.onUrlChange(server.url("/").toString())
        vm.apiKey.setTextAndPlaceCursorAtEnd("sk-secret")
        val probe = vm.connect()!!
        assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }) // the probe is in flight
        store.clear()
        probe.join()
        response.countDown()
        withContext(Dispatchers.IO) { Thread.sleep(800) } // past the moment the response arrives

        assertTrue(saved.isEmpty())
        assertEquals("", vm.apiKey.text.toString())
    }

    @Test
    fun backIsIgnoredWhileSaving() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body(fixture("capabilities.json")).build())
        val release = CompletableDeferred<Unit>()
        val vm = ConnectViewModel(null, willClearCache = { false }, save = {
            release.await()
            saved += it
        })
        vm.onUrlChange(server.url("/").toString())
        vm.apiKey.setTextAndPlaceCursorAtEnd("sk-1")
        val job = vm.connect()!!
        withContext(Dispatchers.IO) { while (vm.state != ConnectState.Saving) Thread.sleep(10) }

        assertFalse(vm.cancel())
        release.complete(Unit)
        job.join()
        assertEquals(ConnectState.Connected, vm.state)
        assertEquals(1, saved.size)
    }
}
